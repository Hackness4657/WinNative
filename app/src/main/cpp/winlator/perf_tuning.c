#define _GNU_SOURCE

#include <android/log.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#define PERF_TAG "PerfTuning"
#define PERF_LOGI(...) __android_log_print(ANDROID_LOG_INFO, PERF_TAG, __VA_ARGS__)
#define PERF_LOGW(...) __android_log_print(ANDROID_LOG_WARN, PERF_TAG, __VA_ARGS__)

// Exact Qualcomm KGSL UAPI definitions (verified against qualcomm-linux/kgsl msm_kgsl.h)
#define WN_KGSL_IOC_TYPE                 0x09
#define WN_KGSL_CONTEXT_SAVE_GMEM        0x00000001U
#define WN_KGSL_CONTEXT_NO_GMEM_ALLOC    0x00000002U
#define WN_KGSL_CONTEXT_PREAMBLE         0x00000010U
#define WN_KGSL_CONTEXT_PWR_CONSTRAINT   0x00000800U

#define WN_KGSL_CMDBATCH_SUBMIT_IB_LIST  0x00000004U
#define WN_KGSL_CMDBATCH_PWR_CONSTRAINT  0x00000800U
#define WN_KGSL_CMDLIST_IB               0x00000001U

#define WN_KGSL_PROP_PWRCTRL             0x0EU
#define WN_KGSL_PROP_PWR_CONSTRAINT      0x12U

#define WN_KGSL_CONSTRAINT_NONE          0U
#define WN_KGSL_CONSTRAINT_PWRLEVEL      1U
#define WN_KGSL_CONSTRAINT_PWR_MAX       1U

// Universal Adreno Type-7 PM4 CP_NOP (opcode 0x10, count 1, odd parity verified across A5xx/A6xx/A7xx/A8xx)
#define WN_PM4_CP_NOP_CNT1               0x70100001U

struct wn_kgsl_device_getproperty {
    unsigned int type;
    void *value;
    size_t sizebytes;
};

struct wn_kgsl_device_waittimestamp_ctxtid {
    unsigned int context_id;
    unsigned int timestamp;
    unsigned int timeout;
};

struct wn_kgsl_drawctxt_create {
    unsigned int flags;
    unsigned int drawctxt_id;
};

struct wn_kgsl_drawctxt_destroy {
    unsigned int drawctxt_id;
};

struct wn_kgsl_device_constraint {
    unsigned int type;
    unsigned int context_id;
    void *data;
    size_t size;
};

struct wn_kgsl_device_constraint_pwrlevel {
    unsigned int level;
};

struct wn_kgsl_gpumem_alloc_id {
    unsigned int id;
    unsigned int flags;
    size_t size;
    size_t mmapsize;
    unsigned long gpuaddr;
    unsigned long __pad[2];
};

struct wn_kgsl_gpumem_free_id {
    unsigned int id;
    unsigned int __pad;
};

struct wn_kgsl_command_object {
    uint64_t offset;
    uint64_t gpuaddr;
    uint64_t size;
    unsigned int flags;
    unsigned int id;
};

struct wn_kgsl_gpu_command {
    uint64_t flags;
    uint64_t cmdlist;
    unsigned int cmdsize;
    unsigned int numcmds;
    uint64_t objlist;
    unsigned int objsize;
    unsigned int numobjs;
    uint64_t synclist;
    unsigned int syncsize;
    unsigned int numsyncs;
    unsigned int context_id;
    unsigned int timestamp;
};

#define WN_IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID \
    _IOW(WN_KGSL_IOC_TYPE, 0x07, struct wn_kgsl_device_waittimestamp_ctxtid)
#define WN_IOCTL_KGSL_DRAWCTXT_CREATE \
    _IOWR(WN_KGSL_IOC_TYPE, 0x13, struct wn_kgsl_drawctxt_create)
#define WN_IOCTL_KGSL_DRAWCTXT_DESTROY \
    _IOW(WN_KGSL_IOC_TYPE, 0x14, struct wn_kgsl_drawctxt_destroy)
#define WN_IOCTL_KGSL_SETPROPERTY \
    _IOW(WN_KGSL_IOC_TYPE, 0x32, struct wn_kgsl_device_getproperty)
#define WN_IOCTL_KGSL_GPUMEM_ALLOC_ID \
    _IOWR(WN_KGSL_IOC_TYPE, 0x34, struct wn_kgsl_gpumem_alloc_id)
#define WN_IOCTL_KGSL_GPUMEM_FREE_ID \
    _IOWR(WN_KGSL_IOC_TYPE, 0x35, struct wn_kgsl_gpumem_free_id)
#define WN_IOCTL_KGSL_GPU_COMMAND \
    _IOWR(WN_KGSL_IOC_TYPE, 0x4A, struct wn_kgsl_gpu_command)

static pthread_mutex_t g_kgsl_mutex = PTHREAD_MUTEX_INITIALIZER;
static int g_kgsl_fd = -1;
static unsigned int g_kgsl_ctxt_id = 0;
static bool g_kgsl_has_ctxt = false;
static bool g_kgsl_turbo_active = false;
static struct wn_kgsl_gpumem_alloc_id g_kgsl_nop_ib;
static bool g_kgsl_has_nop_ib = false;
static bool g_kgsl_nop_failed = false;
static unsigned int g_kgsl_last_ts = 0;
static bool g_kgsl_has_last_ts = false;

static int safe_ioctl(int fd, unsigned long req, void *arg) {
    int ret;
    do {
        ret = ioctl(fd, req, arg);
    } while (ret == -1 && (errno == EINTR || errno == EAGAIN));
    return ret;
}

static bool apply_pwr_constraint_locked(bool enable) {
    if (g_kgsl_fd < 0 || !g_kgsl_has_ctxt) return false;

    struct wn_kgsl_device_constraint_pwrlevel pwrlevel;
    pwrlevel.level = WN_KGSL_CONSTRAINT_PWR_MAX;

    struct wn_kgsl_device_constraint constraint;
    memset(&constraint, 0, sizeof(constraint));
    constraint.type = enable ? WN_KGSL_CONSTRAINT_PWRLEVEL : WN_KGSL_CONSTRAINT_NONE;
    constraint.context_id = g_kgsl_ctxt_id;
    constraint.data = enable ? &pwrlevel : NULL;
    constraint.size = enable ? sizeof(pwrlevel) : 0;

    struct wn_kgsl_device_getproperty prop;
    memset(&prop, 0, sizeof(prop));
    prop.type = WN_KGSL_PROP_PWR_CONSTRAINT;
    prop.value = &constraint;
    prop.sizebytes = sizeof(constraint);

    return safe_ioctl(g_kgsl_fd, WN_IOCTL_KGSL_SETPROPERTY, &prop) == 0;
}

static bool ensure_pwrctrl_enabled_locked(int fd) {
    if (fd < 0) return false;
    // Keep DCVS enabled (1). Never write 0 (disables DCVS and freezes modern Adreno 7xx/8xx
    // kernels such as Adreno 830 at default_pwrlevel = 222 MHz).
    unsigned int enable_pwrctrl = 1U;
    struct wn_kgsl_device_getproperty prop;
    memset(&prop, 0, sizeof(prop));
    prop.type = WN_KGSL_PROP_PWRCTRL;
    prop.value = &enable_pwrctrl;
    prop.sizebytes = sizeof(enable_pwrctrl);
    return safe_ioctl(fd, WN_IOCTL_KGSL_SETPROPERTY, &prop) == 0;
}

static bool ensure_nop_ib_locked(void) {
    if (g_kgsl_has_nop_ib) return true;
    if (g_kgsl_fd < 0 || g_kgsl_nop_failed) return false;

    long page_size = sysconf(_SC_PAGESIZE);
    if (page_size <= 0) page_size = 4096;

    memset(&g_kgsl_nop_ib, 0, sizeof(g_kgsl_nop_ib));
    g_kgsl_nop_ib.size = (size_t)page_size;
    if (safe_ioctl(g_kgsl_fd, WN_IOCTL_KGSL_GPUMEM_ALLOC_ID, &g_kgsl_nop_ib) != 0 ||
        g_kgsl_nop_ib.id == 0 || g_kgsl_nop_ib.gpuaddr == 0 || g_kgsl_nop_ib.mmapsize == 0) {
        PERF_LOGW("KGSL GPUMEM_ALLOC_ID for CP_NOP IB failed: %s", strerror(errno));
        memset(&g_kgsl_nop_ib, 0, sizeof(g_kgsl_nop_ib));
        g_kgsl_nop_failed = true;
        return false;
    }

    uint32_t *map = (uint32_t *)mmap(NULL, g_kgsl_nop_ib.mmapsize, PROT_READ | PROT_WRITE,
                                     MAP_SHARED, g_kgsl_fd,
                                     (off_t)g_kgsl_nop_ib.id * (off_t)page_size);
    if (map == MAP_FAILED) {
        PERF_LOGW("KGSL mmap for CP_NOP IB failed: %s", strerror(errno));
        struct wn_kgsl_gpumem_free_id free_req;
        memset(&free_req, 0, sizeof(free_req));
        free_req.id = g_kgsl_nop_ib.id;
        safe_ioctl(g_kgsl_fd, WN_IOCTL_KGSL_GPUMEM_FREE_ID, &free_req);
        memset(&g_kgsl_nop_ib, 0, sizeof(g_kgsl_nop_ib));
        g_kgsl_nop_failed = true;
        return false;
    }

    map[0] = WN_PM4_CP_NOP_CNT1;
    map[1] = 0U;
    __sync_synchronize();
    munmap(map, g_kgsl_nop_ib.mmapsize);

    g_kgsl_has_nop_ib = true;
    return true;
}

static bool submit_nop_keepalive_locked(void) {
    if (g_kgsl_fd < 0 || !g_kgsl_has_ctxt || g_kgsl_nop_failed) return false;
    if (!ensure_nop_ib_locked()) return false;

    // Backpressure guard: if the previous CP_NOP hasn't retired within 8ms (e.g. GPU busy
    // or suspended), skip this tick rather than queuing redundant submissions.
    if (g_kgsl_has_last_ts) {
        struct wn_kgsl_device_waittimestamp_ctxtid wait_req;
        memset(&wait_req, 0, sizeof(wait_req));
        wait_req.context_id = g_kgsl_ctxt_id;
        wait_req.timestamp = g_kgsl_last_ts;
        wait_req.timeout = 0;
        if (safe_ioctl(g_kgsl_fd, WN_IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID, &wait_req) != 0) {
            if (errno == ETIMEDOUT) {
                return true;
            }
            if (errno == EPROTO || errno == EDEADLK || errno == EINVAL || errno == ENODEV) {
                PERF_LOGW("KGSL wait for CP_NOP failed fatally (%s); disabling keepalive", strerror(errno));
                g_kgsl_nop_failed = true;
                return false;
            }
        }
        g_kgsl_has_last_ts = false;
    }

    struct wn_kgsl_command_object cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.offset = 0;
    cmd.gpuaddr = (uint64_t)g_kgsl_nop_ib.gpuaddr;
    cmd.size = 2U * sizeof(uint32_t);
    cmd.flags = WN_KGSL_CMDLIST_IB;
    cmd.id = g_kgsl_nop_ib.id;

    struct wn_kgsl_gpu_command submit;
    memset(&submit, 0, sizeof(submit));
    submit.flags = WN_KGSL_CMDBATCH_SUBMIT_IB_LIST | WN_KGSL_CMDBATCH_PWR_CONSTRAINT;
    submit.cmdlist = (uint64_t)(uintptr_t)&cmd;
    submit.cmdsize = sizeof(cmd);
    submit.numcmds = 1;
    submit.context_id = g_kgsl_ctxt_id;

    if (safe_ioctl(g_kgsl_fd, WN_IOCTL_KGSL_GPU_COMMAND, &submit) != 0) {
        PERF_LOGW("KGSL CP_NOP keepalive submission failed (%s); disabling keepalive", strerror(errno));
        g_kgsl_nop_failed = true;
        return false;
    }

    g_kgsl_last_ts = submit.timestamp;
    g_kgsl_has_last_ts = true;
    return true;
}

static void release_kgsl_locked(void) {
    if (g_kgsl_fd >= 0) {
        if (g_kgsl_has_ctxt) {
            if (g_kgsl_has_last_ts) {
                // Ensure the last CP_NOP IB retired before freeing GPU memory.
                struct wn_kgsl_device_waittimestamp_ctxtid wait_req;
                memset(&wait_req, 0, sizeof(wait_req));
                wait_req.context_id = g_kgsl_ctxt_id;
                wait_req.timestamp = g_kgsl_last_ts;
                wait_req.timeout = 80;
                safe_ioctl(g_kgsl_fd, WN_IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID, &wait_req);
                g_kgsl_has_last_ts = false;
                g_kgsl_last_ts = 0;
            }
            apply_pwr_constraint_locked(false);
            struct wn_kgsl_drawctxt_destroy destroy_req;
            destroy_req.drawctxt_id = g_kgsl_ctxt_id;
            safe_ioctl(g_kgsl_fd, WN_IOCTL_KGSL_DRAWCTXT_DESTROY, &destroy_req);
            g_kgsl_has_ctxt = false;
            g_kgsl_ctxt_id = 0;
        }
        if (g_kgsl_has_nop_ib) {
            struct wn_kgsl_gpumem_free_id free_req;
            memset(&free_req, 0, sizeof(free_req));
            free_req.id = g_kgsl_nop_ib.id;
            safe_ioctl(g_kgsl_fd, WN_IOCTL_KGSL_GPUMEM_FREE_ID, &free_req);
            memset(&g_kgsl_nop_ib, 0, sizeof(g_kgsl_nop_ib));
            g_kgsl_has_nop_ib = false;
        }
        close(g_kgsl_fd);
        g_kgsl_fd = -1;
    }
    g_kgsl_nop_failed = false;
    g_kgsl_turbo_active = false;
}

static bool is_numeric_name(const char *name) {
    if (!name || !name[0]) return false;
    for (const char *p = name; *p; p++) {
        if (*p < '0' || *p > '9') return false;
    }
    return true;
}

static bool read_long_file(const char *path, long *out) {
    FILE *f = fopen(path, "r");
    if (!f) return false;
    long val = 0;
    bool ok = fscanf(f, "%ld", &val) == 1;
    fclose(f);
    if (ok) *out = val;
    return ok;
}

static bool read_first_line(const char *path, char *buf, size_t cap) {
    FILE *f = fopen(path, "r");
    if (!f) return false;
    size_t n = fread(buf, 1, cap - 1, f);
    fclose(f);
    buf[n] = '\0';
    for (size_t i = 0; i < n; i++) {
        if (buf[i] == '\n' || buf[i] == '\r') {
            buf[i] = '\0';
            break;
        }
    }
    return n > 0;
}

static bool is_input_ime_thread(const char *comm) {
    if (!comm || !comm[0]) return false;
    if (strcmp(comm, "XServerUnicodeInput") == 0) return true;
    if (strcmp(comm, "WaylandTextPaste") == 0) return true;
    return false;
}

static bool is_session_perf_thread(const char *comm) {
    if (!comm || !comm[0]) return false;
    if (strcmp(comm, "GpuNopKeepalive") == 0) return true;
    if (strcmp(comm, "SessionPerfGov") == 0) return true;
    if (strcmp(comm, "SessionPerfTuning") == 0) return true;
    return false;
}

static bool is_hot_own_thread(const char *comm) {
    if (!comm || !comm[0]) return false;
    if (is_input_ime_thread(comm) || is_session_perf_thread(comm)) return false;
    if (strncmp(comm, "VkRenderer", 10) == 0) return true;
    if (strncmp(comm, "XServer", 7) == 0) return true;
    if (strncmp(comm, "XConnector", 10) == 0) return true;
    if (strncmp(comm, "RenderThread", 12) == 0) return true;
    if (strncmp(comm, "GLThread", 8) == 0) return true;
    if (strstr(comm, "wayland") != NULL || strstr(comm, "Wayland") != NULL) return true;
    if (strstr(comm, "FrameGen") != NULL || strstr(comm, "lsfg") != NULL) return true;
    return false;
}

#define WN_SAVED_THREAD_CAP 4096
struct wn_saved_thread {
    pid_t tid;
    int nice;
    cpu_set_t affinity;
    int used;
};
static struct wn_saved_thread g_saved_threads[WN_SAVED_THREAD_CAP];
static pthread_mutex_t g_saved_mutex = PTHREAD_MUTEX_INITIALIZER;

static struct wn_saved_thread *find_saved_locked(pid_t tid) {
    for (int i = 0; i < WN_SAVED_THREAD_CAP; i++) {
        if (g_saved_threads[i].used && g_saved_threads[i].tid == tid) return &g_saved_threads[i];
    }
    return NULL;
}

static void remember_thread_locked(pid_t tid) {
    if (find_saved_locked(tid) != NULL) return;
    for (int i = 0; i < WN_SAVED_THREAD_CAP; i++) {
        if (g_saved_threads[i].used) continue;
        g_saved_threads[i].tid = tid;
        errno = 0;
        int nice = getpriority(PRIO_PROCESS, (id_t)tid);
        if (nice == -1 && errno != 0) nice = 0;
        g_saved_threads[i].nice = nice;
        CPU_ZERO(&g_saved_threads[i].affinity);
        if (sched_getaffinity(tid, sizeof(cpu_set_t), &g_saved_threads[i].affinity) != 0) {
            CPU_ZERO(&g_saved_threads[i].affinity);
        }
        g_saved_threads[i].used = 1;
        return;
    }
}

static bool should_skip_guest_process(pid_t pid) {
    char path[64];
    char cmdline[256];
    snprintf(path, sizeof(path), "/proc/%d/cmdline", (int)pid);
    FILE *f = fopen(path, "r");
    if (!f) return true;
    size_t n = fread(cmdline, 1, sizeof(cmdline) - 1, f);
    fclose(f);
    if (n == 0) return true;
    cmdline[n] = '\0';
    // Replace embedded NULs with spaces for substring checks.
    for (size_t i = 0; i < n; i++) {
        if (cmdline[i] == '\0') cmdline[i] = ' ';
    }
    if (strstr(cmdline, "libpulseaudio") != NULL || strstr(cmdline, "pactl") != NULL) {
        return true;
    }
    return false;
}

static bool apply_nice_to_tid(pid_t tid, int target_nice) {
    if (setpriority(PRIO_PROCESS, (id_t)tid, target_nice) == 0) return true;
    if (target_nice < 0) {
        // Non-root fallback when RLIMIT_NICE caps how negative nice can go.
        static const int fallbacks[] = {-6, -4, -2, -1};
        for (size_t i = 0; i < sizeof(fallbacks) / sizeof(fallbacks[0]); i++) {
            if (fallbacks[i] > target_nice &&
                setpriority(PRIO_PROCESS, (id_t)tid, fallbacks[i]) == 0) {
                return true;
            }
        }
    }
    return false;
}

static void apply_to_tid(pid_t tid, bool apply_priority, int target_nice,
                         bool apply_affinity, const cpu_set_t *mask) {
    pthread_mutex_lock(&g_saved_mutex);
    remember_thread_locked(tid);
    pthread_mutex_unlock(&g_saved_mutex);
    if (apply_priority) {
        apply_nice_to_tid(tid, target_nice);
    }
    if (apply_affinity && mask != NULL) {
        cpu_set_t current;
        CPU_ZERO(&current);
        if (sched_getaffinity(tid, sizeof(cpu_set_t), &current) == 0) {
            cpu_set_t intersect;
            CPU_AND(&intersect, &current, mask);
            if (CPU_COUNT(&intersect) > 0) {
                sched_setaffinity(tid, sizeof(cpu_set_t), &intersect);
            }
        } else {
            sched_setaffinity(tid, sizeof(cpu_set_t), mask);
        }
    }
}

#define PERF_JNI(name) \
    Java_com_winlator_cmod_runtime_system_NativePerfTuning_##name

JNIEXPORT jboolean JNICALL PERF_JNI(nativeIsAdrenoAvailable)(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return access("/dev/kgsl-3d0", R_OK | W_OK) == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL PERF_JNI(nativeSetGpuMaxClock)(JNIEnv *env, jclass clazz,
                                                          jboolean enable) {
    (void)env;
    (void)clazz;
    const bool want = (enable == JNI_TRUE);

    pthread_mutex_lock(&g_kgsl_mutex);
    if (!want) {
        release_kgsl_locked();
        pthread_mutex_unlock(&g_kgsl_mutex);
        PERF_LOGI("GPU max clock lock released");
        return JNI_TRUE;
    }

    // Use pure non-root KGSL_PROP_PWR_CONSTRAINT = KGSL_CONSTRAINT_PWR_MAX while keeping
    // KGSL DCVS enabled. Do NOT call adrenotools_set_turbo(true) / KGSL_PROP_PWRCTRL=0,
    // which disables DCVS and drops Adreno 830 / modern Snapdragon GPUs to default_pwrlevel (222 MHz).
    if (g_kgsl_fd < 0) {
        g_kgsl_fd = open("/dev/kgsl-3d0", O_RDWR | O_CLOEXEC);
    }
    if (g_kgsl_fd < 0) {
        PERF_LOGW("Failed to open /dev/kgsl-3d0: %s", strerror(errno));
        pthread_mutex_unlock(&g_kgsl_mutex);
        return JNI_FALSE;
    }

    ensure_pwrctrl_enabled_locked(g_kgsl_fd);

    if (!g_kgsl_has_ctxt) {
        struct wn_kgsl_drawctxt_create req;
        memset(&req, 0, sizeof(req));
        req.flags = WN_KGSL_CONTEXT_SAVE_GMEM | WN_KGSL_CONTEXT_NO_GMEM_ALLOC |
                    WN_KGSL_CONTEXT_PREAMBLE | WN_KGSL_CONTEXT_PWR_CONSTRAINT;
        if (safe_ioctl(g_kgsl_fd, WN_IOCTL_KGSL_DRAWCTXT_CREATE, &req) != 0) {
            memset(&req, 0, sizeof(req));
            req.flags = WN_KGSL_CONTEXT_SAVE_GMEM | WN_KGSL_CONTEXT_NO_GMEM_ALLOC |
                        WN_KGSL_CONTEXT_PREAMBLE;
            if (safe_ioctl(g_kgsl_fd, WN_IOCTL_KGSL_DRAWCTXT_CREATE, &req) == 0) {
                g_kgsl_ctxt_id = req.drawctxt_id;
                g_kgsl_has_ctxt = true;
            }
        } else {
            g_kgsl_ctxt_id = req.drawctxt_id;
            g_kgsl_has_ctxt = true;
        }
    }

    bool constraint_ok = apply_pwr_constraint_locked(true);
    bool nop_ok = submit_nop_keepalive_locked();
    g_kgsl_turbo_active = true;
    PERF_LOGI("GPU max clock enabled via PWR_CONSTRAINT + CP_NOP (constraint=%d, nop=%d, ctxt=%u)",
              (int)constraint_ok, (int)nop_ok, g_kgsl_ctxt_id);
    pthread_mutex_unlock(&g_kgsl_mutex);
    return (constraint_ok || nop_ok || g_kgsl_has_ctxt) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL PERF_JNI(nativeRefreshGpuMaxClock)(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    pthread_mutex_lock(&g_kgsl_mutex);
    if (g_kgsl_turbo_active && g_kgsl_fd >= 0 && g_kgsl_has_ctxt) {
        // Submit 8-byte CP_NOP with KGSL_CMDBATCH_PWR_CONSTRAINT every 40ms (< 80ms KGSL
        // interval_timeout). Do NOT re-call SETPROPERTY(KGSL_PROP_PWR_CONSTRAINT) here because
        // adreno.c cancels any active constraint owned by context->id on SETPROPERTY.
        submit_nop_keepalive_locked();
    }
    pthread_mutex_unlock(&g_kgsl_mutex);
}

JNIEXPORT jint JNICALL PERF_JNI(nativeReadGpuClockMhz)(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    static const char *paths[] = {
        "/sys/class/kgsl/kgsl-3d0/gpuclk",
        "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq",
        "/sys/class/kgsl/kgsl-3d0/clock_mhz",
    };
    for (size_t i = 0; i < sizeof(paths) / sizeof(paths[0]); i++) {
        long v = 0;
        if (read_long_file(paths[i], &v) && v > 0) {
            if (v > 100000L) return (jint)(v / 1000000L); // Hz -> MHz
            if (v > 10000L) return (jint)(v / 1000L);     // kHz -> MHz
            return (jint)v;
        }
    }
    return 0;
}

JNIEXPORT jlong JNICALL PERF_JNI(nativeDetectAllCoreMask)(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    long ncpu = sysconf(_SC_NPROCESSORS_CONF);
    if (ncpu <= 0) ncpu = 8;
    if (ncpu > 63) ncpu = 63;
    uint64_t mask = 0;
    for (long i = 0; i < ncpu; i++) {
        mask |= (1ULL << i);
    }
    return (jlong)mask;
}

JNIEXPORT jlong JNICALL PERF_JNI(nativeDetectBigCoreMask)(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    long ncpu = sysconf(_SC_NPROCESSORS_CONF);
    if (ncpu <= 0) ncpu = 8;
    if (ncpu > 63) ncpu = 63;

    long max_freqs[64];
    long min_freq = 0;
    long top_freq = 0;
    int readable = 0;

    for (long i = 0; i < ncpu; i++) {
        max_freqs[i] = 0;
        char path[96];
        snprintf(path, sizeof(path),
                 "/sys/devices/system/cpu/cpu%ld/cpufreq/cpuinfo_max_freq", i);
        long freq = 0;
        if (read_long_file(path, &freq) && freq > 0) {
            max_freqs[i] = freq;
            if (readable == 0 || freq < min_freq) min_freq = freq;
            if (freq > top_freq) top_freq = freq;
            readable++;
        }
    }

    uint64_t mask = 0;
    int selected = 0;
    if (readable >= 2 && top_freq > min_freq) {
        // Select all non-LITTLE clusters (big + prime cores strictly above the min cluster).
        for (long i = 0; i < ncpu; i++) {
            if (max_freqs[i] > min_freq) {
                mask |= (1ULL << i);
                selected++;
            }
        }
        // Classify by each core's cpuinfo_max_freq relative to the SoC max, not a fixed
        // 2.8 GHz threshold. On all-big parts (Snapdragon 8 Elite: 6 perf + 2 prime) every
        // core sits well above 75% of the peak, so the whole cluster stays eligible.
        if (ncpu >= 6 && selected < 3 && top_freq > 0) {
            mask = 0;
            selected = 0;
            for (long i = 0; i < ncpu; i++) {
                if (max_freqs[i] > 0 && max_freqs[i] * 4 >= top_freq * 3) {
                    mask |= (1ULL << i);
                    selected++;
                }
            }
            if (selected < 3) {
                mask = 0;
                long start = ncpu / 2;
                for (long i = start; i < ncpu; i++) mask |= (1ULL << i);
            }
        }
    }

    if (mask == 0) {
        // Fallback when cpufreq sysfs is unreadable: top half of cores (typical big+prime).
        long start = ncpu >= 4 ? (ncpu / 2) : 0;
        for (long i = start; i < ncpu; i++) {
            mask |= (1ULL << i);
        }
    }
    return (jlong)mask;
}

JNIEXPORT jint JNICALL PERF_JNI(nativeApplySessionCpuTuning)(JNIEnv *env, jclass clazz,
                                                             jboolean applyPriority,
                                                             jint targetNice,
                                                             jboolean applyAffinity,
                                                             jlong cpuAffinityMask) {
    (void)env;
    (void)clazz;
    const bool do_prio = (applyPriority == JNI_TRUE);
    const bool do_aff = (applyAffinity == JNI_TRUE) && (cpuAffinityMask != 0);
    if (!do_prio && !do_aff) return 0;

    cpu_set_t mask;
    CPU_ZERO(&mask);
    if (do_aff) {
        uint64_t bits = (uint64_t)cpuAffinityMask;
        for (int cpu = 0; cpu < 63 && cpu < CPU_SETSIZE; cpu++) {
            if (bits & (1ULL << cpu)) {
                CPU_SET(cpu, &mask);
            }
        }
    }

    const uid_t my_uid = getuid();
    const pid_t my_pid = getpid();
    int touched = 0;

    DIR *proc_dir = opendir("/proc");
    if (!proc_dir) return 0;

    struct dirent *ent;
    while ((ent = readdir(proc_dir)) != NULL) {
        if (!is_numeric_name(ent->d_name)) continue;
        pid_t pid = (pid_t)atoi(ent->d_name);
        if (pid <= 1) continue;

        char proc_path[64];
        snprintf(proc_path, sizeof(proc_path), "/proc/%d", (int)pid);
        struct stat st;
        if (stat(proc_path, &st) != 0 || st.st_uid != my_uid) continue;

        const bool is_self = (pid == my_pid);
        if (!is_self && should_skip_guest_process(pid)) continue;

        char task_path[80];
        snprintf(task_path, sizeof(task_path), "/proc/%d/task", (int)pid);
        DIR *task_dir = opendir(task_path);
        if (!task_dir) continue;

        struct dirent *tent;
        while ((tent = readdir(task_dir)) != NULL) {
            if (!is_numeric_name(tent->d_name)) continue;
            pid_t tid = (pid_t)atoi(tent->d_name);
            if (tid <= 1) continue;

            char comm_path[96];
            char comm[64];
            snprintf(comm_path, sizeof(comm_path), "/proc/%d/task/%d/comm", (int)pid, (int)tid);
            if (read_first_line(comm_path, comm, sizeof(comm))) {
                if (is_input_ime_thread(comm) || is_session_perf_thread(comm)) continue;
                if (is_self && !is_hot_own_thread(comm)) continue;
            } else if (is_self) {
                continue;
            }

            apply_to_tid(tid, do_prio, (int)targetNice, do_aff, &mask);
            touched++;
        }
        closedir(task_dir);
    }

    closedir(proc_dir);
    return touched;
}

JNIEXPORT jint JNICALL PERF_JNI(nativeRevertSessionCpuTuning)(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    int restored = 0;
    pthread_mutex_lock(&g_saved_mutex);
    for (int i = 0; i < WN_SAVED_THREAD_CAP; i++) {
        if (!g_saved_threads[i].used) continue;
        pid_t tid = g_saved_threads[i].tid;
        char comm_path[96];
        char comm[64];
        snprintf(comm_path, sizeof(comm_path), "/proc/%d/comm", (int)tid);
        if (read_first_line(comm_path, comm, sizeof(comm)) &&
            (is_input_ime_thread(comm) || is_session_perf_thread(comm))) {
            g_saved_threads[i].used = 0;
            continue;
        }
        setpriority(PRIO_PROCESS, (id_t)tid, g_saved_threads[i].nice);
        if (CPU_COUNT(&g_saved_threads[i].affinity) > 0) {
            sched_setaffinity(tid, sizeof(cpu_set_t), &g_saved_threads[i].affinity);
        }
        g_saved_threads[i].used = 0;
        restored++;
    }
    pthread_mutex_unlock(&g_saved_mutex);
    return restored;
}

JNIEXPORT void JNICALL PERF_JNI(nativeSetPacerInputs)(JNIEnv *env, jclass clazz,
                                                     jint gpuGuardFps,
                                                     jlong gpuGuardTimestampNs,
                                                     jint thermalCeilingFps,
                                                     jlong thermalTimestampNs) {
    (void)env;
    (void)clazz;
    extern void lsfg_pacer_set_inputs(int gpu_guard_fps, long long gpu_guard_timestamp_ns,
                                     int thermal_ceiling_fps, long long thermal_timestamp_ns);
    lsfg_pacer_set_inputs((int)gpuGuardFps, (long long)gpuGuardTimestampNs,
                          (int)thermalCeilingFps, (long long)thermalTimestampNs);
}
