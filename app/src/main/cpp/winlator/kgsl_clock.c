// Ported from DroidDeck (github.com/Droid-Deck/DroidDeck, PRs #1969 and #1981) via Bannerlator.
// No-root live GPU clock reader for Adreno (KGSL) devices whose /sys/class/kgsl/kgsl-3d0/gpuclk
// and devfreq sysfs nodes are blocked by SELinux (e.g. XREAL Aura, Retroid Pocket, modern Android).
//
// How it works without root:
// KGSL allows any graphics app to open /dev/kgsl-3d0 and reserve an RBBM performance counter
// (IOCTL_KGSL_PERFCOUNTER_GET). A tiny self-contained GPU command buffer copies CP_ALWAYS_ON_COUNTER
// (19.2 MHz XO crystal) and the RBBM ALWAYS_COUNT GPU cycle counter to GPU memory, runs a brief
// burst of CP_NOP packets, and copies both counters again.
//   GPU clock (MHz) = (delta_cycles / delta_xo) * 19.2
// Both reads live in one IB so samples preempted mid-buffer fail the sanity range check and are
// safely discarded. All GPU buffers, draw context, perf counter, and fd are cleanly released on close.

#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

#ifndef __user
#define __user
#endif
#include "../adrenotools/src/hook/kgsl.h"
#include "kgsl_layout.h"

#define KGSL_CLK_TAG "KgslClock"
#define KGSL_CLK_LOGI(...) __android_log_print(ANDROID_LOG_INFO, KGSL_CLK_TAG, __VA_ARGS__)
#define KGSL_CLK_LOGW(...) __android_log_print(ANDROID_LOG_WARN, KGSL_CLK_TAG, __VA_ARGS__)

#define WN_CP_TYPE7_PKT  0x70000000u
#define WN_CP_NOP        0x10u
#define WN_CP_REG_TO_MEM 0x3eu
#define WN_XO_HZ         19200000.0
#define WN_NOP_DWORDS    0x3fffu
#define WN_NOP_BLOCKS    4

struct wn_kgsl_clock_sampler {
    int fd;
    const struct wn_kgsl_layout *layout;
    unsigned context;
    unsigned counter_reg;
    struct kgsl_gpumem_alloc_id ib;
    struct kgsl_gpumem_alloc_id out;
    uint32_t *ib_map;
    volatile uint64_t *out_map;
    size_t ib_bytes;
};

static int kgsl_ioctl_retry(int fd, unsigned long req, void *arg) {
    int ret;
    do {
        ret = ioctl(fd, req, arg);
    } while (ret == -1 && (errno == EINTR || errno == EAGAIN));
    return ret;
}

static unsigned wn_odd_parity(unsigned v) {
    v ^= v >> 16;
    v ^= v >> 8;
    v ^= v >> 4;
    v &= 0xfu;
    return (~0x6996u >> v) & 1u;
}

static uint32_t wn_pkt7(unsigned op, unsigned count) {
    return WN_CP_TYPE7_PKT |
           count |
           (wn_odd_parity(count) << 15) |
           ((op & 0x7fu) << 16) |
           (wn_odd_parity(op) << 23);
}

static void wn_sampler_close(struct wn_kgsl_clock_sampler *s) {
    if (!s) return;
    if (s->fd >= 0) {
        if (s->ib_map && s->ib_map != MAP_FAILED) {
            munmap(s->ib_map, s->ib.mmapsize);
        }
        if (s->out_map && s->out_map != MAP_FAILED) {
            munmap((void *)s->out_map, s->out.mmapsize);
        }
        if (s->ib.id) {
            struct kgsl_gpumem_free_id f = {.id = s->ib.id};
            kgsl_ioctl_retry(s->fd, IOCTL_KGSL_GPUMEM_FREE_ID, &f);
        }
        if (s->out.id) {
            struct kgsl_gpumem_free_id f = {.id = s->out.id};
            kgsl_ioctl_retry(s->fd, IOCTL_KGSL_GPUMEM_FREE_ID, &f);
        }
        if (s->context) {
            struct kgsl_drawctxt_destroy d = {.drawctxt_id = s->context};
            kgsl_ioctl_retry(s->fd, IOCTL_KGSL_DRAWCTXT_DESTROY, &d);
        }
        if (s->counter_reg && s->layout) {
            struct kgsl_perfcounter_put p = {
                .groupid = KGSL_PERFCOUNTER_GROUP_RBBM,
                .countable = s->layout->cycles,
            };
            kgsl_ioctl_retry(s->fd, IOCTL_KGSL_PERFCOUNTER_PUT, &p);
        }
        close(s->fd);
    }
    free(s);
}

static void wn_emit_reads(struct wn_kgsl_clock_sampler *s, size_t *n, unsigned pass) {
    const unsigned regs[2] = {s->layout->always_on, s->counter_reg};
    for (unsigned k = 0; k < 2; k++) {
        uint64_t dst = (uint64_t)s->out.gpuaddr + (uint64_t)(pass * 2 + k) * sizeof(uint64_t);
        s->ib_map[(*n)++] = wn_pkt7(WN_CP_REG_TO_MEM, 3);
        s->ib_map[(*n)++] = regs[k] | (2u << 18) | (1u << 30); // two dwords, 64-bit read
        s->ib_map[(*n)++] = (uint32_t)dst;
        s->ib_map[(*n)++] = (uint32_t)(dst >> 32);
    }
}

// Returns 0 on success (populating *out) or negative errno.
static int wn_sampler_open(struct wn_kgsl_clock_sampler **out) {
    struct wn_kgsl_clock_sampler *s = calloc(1, sizeof(*s));
    if (!s) return -ENOMEM;
    s->fd = -1;

    s->fd = open("/dev/kgsl-3d0", O_RDWR | O_CLOEXEC);
    if (s->fd < 0) {
        int e = -errno;
        wn_sampler_close(s);
        return e;
    }

    struct kgsl_devinfo info;
    memset(&info, 0, sizeof(info));
    struct kgsl_device_getproperty prop = {
        .type = KGSL_PROP_DEVICE_INFO,
        .value = &info,
        .sizebytes = sizeof(info),
    };
    if (kgsl_ioctl_retry(s->fd, IOCTL_KGSL_DEVICE_GETPROPERTY, &prop) != 0) {
        int e = -errno;
        wn_sampler_close(s);
        return e;
    }

    s->layout = wn_kgsl_layout_for(info.chip_id);
    if (!s->layout) {
        KGSL_CLK_LOGW("Unsupported Adreno chip_id=0x%08x for KGSL clock sampler", info.chip_id);
        wn_sampler_close(s);
        return -ENOTSUP;
    }

    struct kgsl_perfcounter_get get;
    memset(&get, 0, sizeof(get));
    get.groupid = KGSL_PERFCOUNTER_GROUP_RBBM;
    get.countable = s->layout->cycles;
    if (kgsl_ioctl_retry(s->fd, IOCTL_KGSL_PERFCOUNTER_GET, &get) != 0) {
        int e = -errno;
        wn_sampler_close(s);
        return e;
    }
    s->counter_reg = get.offset;
    if (!get.offset || get.offset > s->layout->readable_last) {
        wn_sampler_close(s);
        return -ERANGE;
    }

    struct kgsl_drawctxt_create ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.flags = KGSL_CONTEXT_NO_GMEM_ALLOC | KGSL_CONTEXT_PREAMBLE;
    if (kgsl_ioctl_retry(s->fd, IOCTL_KGSL_DRAWCTXT_CREATE, &ctx) != 0) {
        int e = -errno;
        wn_sampler_close(s);
        return e;
    }
    s->context = ctx.drawctxt_id;

    s->ib_bytes = (16 + WN_NOP_BLOCKS * (WN_NOP_DWORDS + 1)) * sizeof(uint32_t);
    s->ib.size = (s->ib_bytes + 4095) & ~(size_t)4095;
    s->out.size = 4096;

    if (kgsl_ioctl_retry(s->fd, IOCTL_KGSL_GPUMEM_ALLOC_ID, &s->ib) != 0) {
        int e = -errno;
        s->ib.id = 0;
        wn_sampler_close(s);
        return e;
    }
    if (kgsl_ioctl_retry(s->fd, IOCTL_KGSL_GPUMEM_ALLOC_ID, &s->out) != 0) {
        int e = -errno;
        s->out.id = 0;
        wn_sampler_close(s);
        return e;
    }

    s->ib_map = mmap(NULL, s->ib.mmapsize, PROT_READ | PROT_WRITE, MAP_SHARED, s->fd, (off_t)s->ib.id << 12);
    s->out_map = mmap(NULL, s->out.mmapsize, PROT_READ | PROT_WRITE, MAP_SHARED, s->fd, (off_t)s->out.id << 12);
    if (s->ib_map == MAP_FAILED || s->out_map == MAP_FAILED) {
        int e = -errno;
        wn_sampler_close(s);
        return e;
    }

    size_t n = 0;
    wn_emit_reads(s, &n, 0);
    for (unsigned b = 0; b < WN_NOP_BLOCKS; b++) {
        s->ib_map[n++] = wn_pkt7(WN_CP_NOP, WN_NOP_DWORDS);
        memset(&s->ib_map[n], 0, WN_NOP_DWORDS * sizeof(uint32_t));
        n += WN_NOP_DWORDS;
    }
    wn_emit_reads(s, &n, 1);
    s->ib_bytes = n * sizeof(uint32_t);

    KGSL_CLK_LOGI("Opened no-root KGSL GPU clock sampler (chip_id=0x%08x, reg=0x%x)",
                  info.chip_id, s->counter_reg);
    *out = s;
    return 0;
}

// Returns GPU clock in MHz (> 0), or negative (-errno or -1000 when sample fails sanity checks).
static int wn_sampler_mhz(struct wn_kgsl_clock_sampler *s) {
    if (!s || s->fd < 0) return -EBADF;
    for (int i = 0; i < 4; i++) {
        s->out_map[i] = 0;
    }

    struct kgsl_command_object cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.gpuaddr = (uint64_t)s->ib.gpuaddr;
    cmd.size = (uint64_t)s->ib_bytes;
    cmd.flags = KGSL_CMDLIST_IB;

    struct kgsl_gpu_command submit;
    memset(&submit, 0, sizeof(submit));
    submit.cmdlist = (uint64_t)(uintptr_t)&cmd;
    submit.cmdsize = sizeof(cmd);
    submit.numcmds = 1;
    submit.context_id = s->context;

    if (kgsl_ioctl_retry(s->fd, IOCTL_KGSL_GPU_COMMAND, &submit) != 0) {
        return -errno;
    }

    struct kgsl_device_waittimestamp_ctxtid wait;
    memset(&wait, 0, sizeof(wait));
    wait.context_id = s->context;
    wait.timestamp = submit.timestamp;
    wait.timeout = 250;

    if (kgsl_ioctl_retry(s->fd, IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID, &wait) != 0) {
        return -errno;
    }

    uint64_t xo0 = s->out_map[0];
    uint64_t cyc0 = s->out_map[1];
    uint64_t xo1 = s->out_map[2];
    uint64_t cyc1 = s->out_map[3];

    if (xo1 <= xo0 || cyc1 <= cyc0) return -1000;
    uint64_t xo = xo1 - xo0;
    uint64_t cycles = cyc1 - cyc0;
    // Expect 5 us .. 50 ms of 19.2 MHz XO time and GPU clock in [50, 2200] MHz.
    if (xo < 96 || xo > 960000) return -1000;
    double mhz = ((double)cycles / (double)xo) * WN_XO_HZ / 1e6;
    if (mhz < 50.0 || mhz > 2200.0) return -1000;
    return (int)(mhz + 0.5);
}

#define KGSL_CLK_JNI(name) \
    Java_com_winlator_cmod_runtime_system_NativePerfTuning_##name

JNIEXPORT jlong JNICALL KGSL_CLK_JNI(nativeOpenGpuClockSampler)(JNIEnv *env, jclass clazz,
                                                                jintArray errorOut) {
    (void)clazz;
    struct wn_kgsl_clock_sampler *s = NULL;
    int r = wn_sampler_open(&s);
    if (r != 0 && errorOut && (*env)->GetArrayLength(env, errorOut) > 0) {
        jint e = r;
        (*env)->SetIntArrayRegion(env, errorOut, 0, 1, &e);
    }
    return r == 0 ? (jlong)(intptr_t)s : 0L;
}

JNIEXPORT jint JNICALL KGSL_CLK_JNI(nativeSampleGpuClockMhz)(JNIEnv *env, jclass clazz,
                                                             jlong handle) {
    (void)env;
    (void)clazz;
    return handle ? wn_sampler_mhz((struct wn_kgsl_clock_sampler *)(intptr_t)handle) : -EBADF;
}

JNIEXPORT void JNICALL KGSL_CLK_JNI(nativeCloseGpuClockSampler)(JNIEnv *env, jclass clazz,
                                                                jlong handle) {
    (void)env;
    (void)clazz;
    if (handle) {
        wn_sampler_close((struct wn_kgsl_clock_sampler *)(intptr_t)handle);
    }
}
