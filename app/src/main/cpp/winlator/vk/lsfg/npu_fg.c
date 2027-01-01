#include "npu_fg.h"

#include "lsfg_npu_local.h"
#include "lsfg_npu_pipe.h"

#include <math.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#ifdef __ANDROID__
#include <android/log.h>
#define NPU_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "NpuFg", __VA_ARGS__)
#define NPU_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "NpuFg", __VA_ARGS__)
#else
#define NPU_LOGI(...) ((void)0)
#define NPU_LOGW(...) ((void)0)
#endif

enum {
    NPU_FG_XR_VTCM_BYTES = 4 << 20, /* Leave 4 MB of VTCM free on 8 MB XR CDSPs for hand/spatial QNN */
    NPU_FG_XR_THREADS = 4,          /* Leave 2 of 6 HVX units free for XR system tasks */
    NPU_FG_CONNECT_MAX_POLLS = 240,
};

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_cv = PTHREAD_COND_INITIALIZER;

static bool g_enabled;
static bool g_xr_mode;
static bool g_active;
static bool g_output_ready;
static bool g_probed_ok;
static bool g_probe_failed;
static bool g_pipe_busy;
static bool g_close_pending;
static bool g_reprobe_pending;
static uint64_t g_session_gen;
static uint32_t g_flow_w;
static uint32_t g_flow_h;
static uint32_t g_connect_polls;
static char g_status[192] = "off";
static float g_npu_ms;
static float g_gpu_ms;
static bool g_gpu_measured;
static struct timespec g_gpu_span_start;
static bool g_gpu_span_open;
static bool g_npu_ran_in_span;
static float g_npu_span_ms;
static lsfg_npu_local_config g_cfg;
static char g_cfg_skel[512];
static char g_cfg_params[512];
static char g_cfg_dll[512];
static lsfg_npu_pipe* g_pipe;
static char g_skel[512];
static char g_params[512];
static char g_dll[512];

static void set_status_locked(const char* text) {
    snprintf(g_status, sizeof(g_status), "%s", text ? text : "");
}

static void reset_session_fields_locked(bool clear_probe) {
    g_active = false;
    g_output_ready = false;
    if (clear_probe) g_probed_ok = false;
    g_flow_w = 0;
    g_flow_h = 0;
    g_connect_polls = 0;
    g_npu_ms = 0.f;
    g_gpu_ms = 0.f;
    g_gpu_measured = false;
    g_gpu_span_open = false;
    g_npu_ran_in_span = false;
    g_npu_span_ms = 0.f;
}

/* Caller MUST hold g_mu and own g_pipe_busy == true. */
static void drain_close_while_busy_locked(void) {
    while (g_close_pending) {
        lsfg_npu_pipe* pipe = g_pipe;
        const bool clear_probe = g_reprobe_pending;
        g_close_pending = false;
        g_reprobe_pending = false;
        reset_session_fields_locked(clear_probe);
        if (pipe) {
            pthread_mutex_unlock(&g_mu);
            lsfg_npu_pipe_close(pipe);
            pthread_mutex_lock(&g_mu);
            reset_session_fields_locked(clear_probe);
        }
    }
}

/* Caller MUST hold g_mu and NOT own g_pipe_busy. */
static void request_close_locked(bool clear_probe, bool wait_if_busy) {
    g_session_gen++;
    reset_session_fields_locked(clear_probe);
    if (!g_pipe) return;
    g_close_pending = true;
    if (clear_probe) g_reprobe_pending = true;
    if (g_pipe_busy) {
        if (!wait_if_busy) return;
        while (g_pipe_busy) {
            pthread_cond_wait(&g_cv, &g_mu);
        }
        if (!g_close_pending) return;
    }
    g_pipe_busy = true;
    drain_close_while_busy_locked();
    g_pipe_busy = false;
    pthread_cond_broadcast(&g_cv);
}

/* Caller MUST hold g_mu and own g_pipe_busy == true. */
static void fail_while_busy_locked(const char* reason) {
    g_session_gen++;
    g_probe_failed = true;
    set_status_locked(reason);
    g_close_pending = true;
    g_reprobe_pending = true;
    drain_close_while_busy_locked();
}

/* Caller MUST hold g_mu and NOT own g_pipe_busy. */
static void fail_and_release_locked(const char* reason) {
    g_probe_failed = true;
    set_status_locked(reason);
    request_close_locked(true, false);
}

void npu_fg_motion_extent(uint32_t flow_w, uint32_t flow_h, uint32_t* out_ow, uint32_t* out_oh) {
    const uint32_t ow = flow_w ? (((flow_w + 1u) / 2u + 1u) / 2u) : 0u;
    const uint32_t oh = flow_h ? (((flow_h + 1u) / 2u + 1u) / 2u) : 0u;
    if (out_ow) *out_ow = ow;
    if (out_oh) *out_oh = oh;
}

void npu_fg_dsp_limits(bool is_xr, int* out_vtcm_bytes, int* out_threads, int* out_allow_sleep) {
    if (out_vtcm_bytes) *out_vtcm_bytes = is_xr ? NPU_FG_XR_VTCM_BYTES : 0;
    if (out_threads) *out_threads = is_xr ? NPU_FG_XR_THREADS : 0;
    if (out_allow_sleep) *out_allow_sleep = is_xr ? 1 : 0;
}

void npu_fg_set_xr_mode(bool is_xr) {
    pthread_mutex_lock(&g_mu);
    if (g_xr_mode != is_xr) {
        g_xr_mode = is_xr;
        if (g_pipe) {
            request_close_locked(true, false);
            g_probe_failed = false;
            if (g_enabled) set_status_locked("starting");
        }
    }
    pthread_mutex_unlock(&g_mu);
}

bool npu_fg_xr_mode(void) {
    pthread_mutex_lock(&g_mu);
    const bool v = g_xr_mode;
    pthread_mutex_unlock(&g_mu);
    return v;
}

void npu_fg_set_enabled(bool enabled) {
    pthread_mutex_lock(&g_mu);
    if (!enabled) {
        g_enabled = false;
        g_probe_failed = false;
        set_status_locked("off");
        request_close_locked(true, false);
        pthread_mutex_unlock(&g_mu);
        return;
    }
    const bool was_enabled = g_enabled;
    g_enabled = true;
    if (!was_enabled || g_probe_failed) {
        g_probe_failed = false;
        g_connect_polls = 0;
        if (!g_active) set_status_locked("starting");
    }
    pthread_mutex_unlock(&g_mu);
}

bool npu_fg_enabled(void) {
    pthread_mutex_lock(&g_mu);
    const bool v = g_enabled;
    pthread_mutex_unlock(&g_mu);
    return v;
}

bool npu_fg_can_run(void) {
    pthread_mutex_lock(&g_mu);
    const bool v = g_enabled && !g_probe_failed && !g_xr_mode;
    pthread_mutex_unlock(&g_mu);
    return v;
}

bool npu_fg_active(void) {
    pthread_mutex_lock(&g_mu);
    const bool v = g_enabled && g_active;
    pthread_mutex_unlock(&g_mu);
    return v;
}

bool npu_fg_output_ready(void) {
    pthread_mutex_lock(&g_mu);
    const bool v = g_enabled && g_active && g_output_ready;
    pthread_mutex_unlock(&g_mu);
    return v;
}

void npu_fg_set_output_ready(bool ready) {
    pthread_mutex_lock(&g_mu);
    g_output_ready = ready;
    if (ready && g_enabled && g_active) {
        set_status_locked("active");
        const uint32_t fw = g_flow_w;
        const uint32_t fh = g_flow_h;
        const int xr = g_xr_mode ? 1 : 0;
        pthread_mutex_unlock(&g_mu);
        (void)fw;
        (void)fh;
        (void)xr;
        NPU_LOGI("NPU frame generation active (%ux%u, xr=%d)", fw, fh, xr);
        return;
    }
    pthread_mutex_unlock(&g_mu);
}

const char* npu_fg_status(void) {
    return g_status;
}

size_t npu_fg_status_copy(char* out, size_t cap) {
    if (!out || cap == 0) return 0;
    pthread_mutex_lock(&g_mu);
    const int n = snprintf(out, cap, "%s", g_status);
    pthread_mutex_unlock(&g_mu);
    if (n < 0) {
        out[0] = '\0';
        return 0;
    }
    return (size_t)n >= cap ? cap - 1u : (size_t)n;
}

float npu_fg_last_npu_ms(void) {
    pthread_mutex_lock(&g_mu);
    const float v = g_npu_ms;
    pthread_mutex_unlock(&g_mu);
    return v;
}

float npu_fg_last_gpu_ms(void) {
    pthread_mutex_lock(&g_mu);
    const float v = g_gpu_ms;
    pthread_mutex_unlock(&g_mu);
    return v;
}

bool npu_fg_gpu_ms_measured(void) {
    pthread_mutex_lock(&g_mu);
    const bool v = g_gpu_measured;
    pthread_mutex_unlock(&g_mu);
    return v;
}

void npu_fg_gpu_span_begin(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    pthread_mutex_lock(&g_mu);
    if (g_enabled) {
        g_gpu_span_start = now;
        g_gpu_span_open = true;
        g_npu_ran_in_span = false;
        g_npu_span_ms = 0.f;
    }
    pthread_mutex_unlock(&g_mu);
}

void npu_fg_gpu_span_end(void) {
    struct timespec end;
    clock_gettime(CLOCK_MONOTONIC, &end);
    pthread_mutex_lock(&g_mu);
    if (!g_gpu_span_open) {
        pthread_mutex_unlock(&g_mu);
        return;
    }
    g_gpu_span_open = false;
    float ms = (float)((end.tv_sec - g_gpu_span_start.tv_sec) * 1000.0 +
                       (end.tv_nsec - g_gpu_span_start.tv_nsec) / 1.0e6);
    if (g_npu_ran_in_span && g_npu_span_ms > 0.f) {
        ms = ms > g_npu_span_ms ? (ms - g_npu_span_ms) : 0.f;
    }
    g_npu_ran_in_span = false;
    g_npu_span_ms = 0.f;
    if (ms <= 0.f) {
        g_gpu_measured = false;
        g_gpu_ms = 0.f;
    } else {
        g_gpu_ms = ms;
        g_gpu_measured = true;
    }
    pthread_mutex_unlock(&g_mu);
}

void npu_fg_note_gpu_ms(float ms) {
    pthread_mutex_lock(&g_mu);
    if (ms <= 0.f) {
        g_gpu_measured = false;
        g_gpu_ms = 0.f;
    } else {
        g_gpu_ms = ms;
        g_gpu_measured = true;
    }
    pthread_mutex_unlock(&g_mu);
}

bool npu_fg_configure(const char* skel_dir, const char* params_dir, const char* dll_path) {
    const char* s = skel_dir ? skel_dir : "";
    const char* p = params_dir ? params_dir : "";
    const char* d = dll_path ? dll_path : "";
    pthread_mutex_lock(&g_mu);
    const bool changed = strcmp(g_skel, s) != 0 || strcmp(g_params, p) != 0 || strcmp(g_dll, d) != 0;
    snprintf(g_skel, sizeof(g_skel), "%s", s);
    snprintf(g_params, sizeof(g_params), "%s", p);
    snprintf(g_dll, sizeof(g_dll), "%s", d);
    if (changed) {
        g_probed_ok = false;
        g_probe_failed = false;
        if (g_pipe) request_close_locked(true, false);
    }
    const bool ok = g_skel[0] != '\0' && g_params[0] != '\0';
    pthread_mutex_unlock(&g_mu);
    return ok;
}

static void npu_log(void* ctx, const char* line) {
    (void)ctx;
    (void)line;
    NPU_LOGI("%s", line ? line : "");
}

bool npu_fg_try_start(uint32_t flow_w, uint32_t flow_h) {
    pthread_mutex_lock(&g_mu);
    if (g_pipe_busy) {
        pthread_mutex_unlock(&g_mu);
        return false;
    }
    if (g_close_pending) {
        g_pipe_busy = true;
        drain_close_while_busy_locked();
        g_pipe_busy = false;
        pthread_cond_broadcast(&g_cv);
    }
    if (!g_enabled) {
        set_status_locked("off");
        pthread_mutex_unlock(&g_mu);
        return false;
    }
    if (g_xr_mode) {
        fail_and_release_locked("disabled on Android XR");
        pthread_mutex_unlock(&g_mu);
        return false;
    }
    if (g_active && g_pipe && flow_w == g_flow_w && flow_h == g_flow_h) {
        pthread_mutex_unlock(&g_mu);
        return true;
    }
    if (g_probe_failed) {
        pthread_mutex_unlock(&g_mu);
        return false;
    }
    if (!g_skel[0] || !g_dll[0]) {
        fail_and_release_locked("fallback: Lossless.dll or NPU library missing");
        pthread_mutex_unlock(&g_mu);
        return false;
    }
    if (flow_w < 256u || flow_h < 256u || flow_w > 4096u || flow_h > 4096u) {
        fail_and_release_locked("fallback: unsupported flow size");
        pthread_mutex_unlock(&g_mu);
        return false;
    }

    if (g_active && (flow_w != g_flow_w || flow_h != g_flow_h)) {
        g_active = false;
        g_output_ready = false;
        g_connect_polls = 0;
    }

    g_pipe_busy = true;
    const uint64_t gen = g_session_gen;
    const bool need_probe = !g_probed_ok;
    const bool xr_mode = g_xr_mode;

    if (need_probe) {
        snprintf(g_cfg_skel, sizeof(g_cfg_skel), "%s", g_skel);
        snprintf(g_cfg_params, sizeof(g_cfg_params), "%s", g_params);
        snprintf(g_cfg_dll, sizeof(g_cfg_dll), "%s", g_dll);

        lsfg_npu_local_config_init(&g_cfg);
        g_cfg.dsp_dir = g_cfg_skel;
        g_cfg.params_dir = g_cfg_params;
        g_cfg.dll_path = g_cfg_dll;
        g_cfg.log = npu_log;
        npu_fg_dsp_limits(xr_mode, &g_cfg.vtcm_bytes, &g_cfg.threads, &g_cfg.allow_sleep);
        pthread_mutex_unlock(&g_mu);

        lsfg_npu_local_status probe;
        memset(&probe, 0, sizeof(probe));
        const int state = lsfg_npu_local_probe(&g_cfg, &probe);
        NPU_LOGI("probe state=%d rc=%d xr=%d vtcm=%d threads=%d sleep=%d reason=%s",
                 state, probe.rc, xr_mode ? 1 : 0, g_cfg.vtcm_bytes, g_cfg.threads,
                 g_cfg.allow_sleep, probe.reason);

        char why[192];
        why[0] = 0;
        const int dll_ok = (state == LSFG_NPU_LOCAL_OK)
            ? lsfg_npu_local_check_dll(&g_cfg, why, sizeof(why))
            : 0;

        pthread_mutex_lock(&g_mu);
        if (g_close_pending || gen != g_session_gen || !g_enabled) {
            drain_close_while_busy_locked();
            g_pipe_busy = false;
            pthread_cond_broadcast(&g_cv);
            pthread_mutex_unlock(&g_mu);
            return false;
        }
        if (state != LSFG_NPU_LOCAL_OK) {
            char msg[192];
            snprintf(msg, sizeof(msg), "fallback: %.180s",
                     probe.reason[0] ? probe.reason : "NPU probe failed");
            fail_while_busy_locked(msg);
            g_pipe_busy = false;
            pthread_cond_broadcast(&g_cv);
            pthread_mutex_unlock(&g_mu);
            return false;
        }
        if (!dll_ok) {
            char msg[192];
            snprintf(msg, sizeof(msg), "fallback: %.180s",
                     why[0] ? why : "Lossless.dll rejected");
            fail_while_busy_locked(msg);
            g_pipe_busy = false;
            pthread_cond_broadcast(&g_cv);
            pthread_mutex_unlock(&g_mu);
            return false;
        }
        g_probed_ok = true;
    }

    if (!g_pipe) {
        pthread_mutex_unlock(&g_mu);
        lsfg_npu_host host;
        memset(&host, 0, sizeof(host));
        host.log = npu_log;
        lsfg_npu_pipe* created = lsfg_npu_pipe_new(&host);
        if (created && !lsfg_npu_pipe_start(created)) {
            created = NULL;
        }
        pthread_mutex_lock(&g_mu);
        if (!created) {
            fail_while_busy_locked("fallback: NPU worker failed");
            g_pipe_busy = false;
            pthread_cond_broadcast(&g_cv);
            pthread_mutex_unlock(&g_mu);
            return false;
        }
        g_pipe = created;
        g_connect_polls = 0;
        if (g_close_pending || gen != g_session_gen || !g_enabled) {
            drain_close_while_busy_locked();
            g_pipe_busy = false;
            pthread_cond_broadcast(&g_cv);
            pthread_mutex_unlock(&g_mu);
            return false;
        }
    }

    lsfg_npu_pipe* pipe = g_pipe;
    pthread_mutex_unlock(&g_mu);

    lsfg_npu_pipe_set_connect(pipe, lsfg_npu_local_open, &g_cfg);

    lsfg_npu_xfer xfer;
    memset(&xfer, 0, sizeof(xfer));
    for (int i = 0; i < NPU_FG_LEVELS; i++) {
        const uint32_t mw = flow_w >> i;
        const uint32_t mh = flow_h >> i;
        xfer.w[i] = mw ? mw : 1u;
        xfer.h[i] = mh ? mh : 1u;
    }
    npu_fg_motion_extent(flow_w, flow_h, &xfer.ow, &xfer.oh);

    uint32_t offer_w = 0, offer_h = 0;
    const int serviced = lsfg_npu_pipe_service(pipe, &xfer, 0, &offer_w, &offer_h);
    const int motion_ok = serviced ? lsfg_npu_pipe_motion_ok(pipe) : 0;

    pthread_mutex_lock(&g_mu);
    if (g_close_pending || gen != g_session_gen || !g_enabled) {
        g_close_pending = true;
        drain_close_while_busy_locked();
        g_pipe_busy = false;
        pthread_cond_broadcast(&g_cv);
        pthread_mutex_unlock(&g_mu);
        return false;
    }
    if (!serviced) {
        g_connect_polls++;
        if (g_connect_polls > NPU_FG_CONNECT_MAX_POLLS) {
            fail_while_busy_locked("fallback: NPU session timed out");
            g_pipe_busy = false;
            pthread_cond_broadcast(&g_cv);
            pthread_mutex_unlock(&g_mu);
            return false;
        }
        set_status_locked("starting (preparing NPU)");
        g_pipe_busy = false;
        pthread_cond_broadcast(&g_cv);
        pthread_mutex_unlock(&g_mu);
        return false;
    }
    if (!motion_ok) {
        fail_while_busy_locked("fallback: NPU motion layout mismatch");
        g_pipe_busy = false;
        pthread_cond_broadcast(&g_cv);
        pthread_mutex_unlock(&g_mu);
        return false;
    }

    g_active = true;
    g_output_ready = false;
    g_flow_w = flow_w;
    g_flow_h = flow_h;
    g_connect_polls = 0;
    set_status_locked("warming up");
    const int xr_log = g_xr_mode ? 1 : 0;
    g_pipe_busy = false;
    pthread_cond_broadcast(&g_cv);
    pthread_mutex_unlock(&g_mu);

    (void)xr_log;
    NPU_LOGI("NPU session connected at flow %ux%u (motion %ux%u, xr=%d)",
             flow_w, flow_h, xfer.ow, xfer.oh, xr_log);
    return true;
}

NpuFgEstimateResult npu_fg_estimate(const NpuFgFlow* flow, NpuFgMotion* motion,
                                    uint32_t frame, int generations) {
    if (!flow || !motion) return NPU_FG_EST_FAIL;
    motion->sets = 0;

    pthread_mutex_lock(&g_mu);
    if (g_pipe_busy) {
        pthread_mutex_unlock(&g_mu);
        return NPU_FG_EST_FAIL;
    }
    if (g_close_pending) {
        g_pipe_busy = true;
        drain_close_while_busy_locked();
        g_pipe_busy = false;
        pthread_cond_broadcast(&g_cv);
        pthread_mutex_unlock(&g_mu);
        return NPU_FG_EST_FAIL;
    }
    if (!g_enabled || !g_active || !g_pipe) {
        pthread_mutex_unlock(&g_mu);
        return NPU_FG_EST_FAIL;
    }
    const uint64_t gen = g_session_gen;
    lsfg_npu_pipe* pipe = g_pipe;
    g_pipe_busy = true;
    pthread_mutex_unlock(&g_mu);

    lsfg_npu_xfer xfer;
    memset(&xfer, 0, sizeof(xfer));
    for (int i = 0; i < NPU_FG_LEVELS; i++) {
        xfer.w[i] = flow->w[i];
        xfer.h[i] = flow->h[i];
        xfer.mip[i] = flow->mip[i];
    }
    xfer.ow = motion->ow;
    xfer.oh = motion->oh;
    const int ng = generations < 1 ? 1 : (generations > NPU_FG_MAX_GENS ? NPU_FG_MAX_GENS : generations);
    for (int g = 0; g < ng; g++) {
        for (int image = 0; image < 3; image++) {
            xfer.mot[g][image] = motion->image[g][image];
        }
    }

    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    lsfg_npu_pipe_post(pipe, frame, frame, &xfer, 50, 250, 0, ng);
    lsfg_npu_answer answer;
    memset(&answer, 0, sizeof(answer));
    const int ok = lsfg_npu_pipe_join(pipe, &answer);
    lsfg_npu_pipe_mot_release(pipe, frame);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    const float elapsed_ms = (float)((t1.tv_sec - t0.tv_sec) * 1000.0 + (t1.tv_nsec - t0.tv_nsec) / 1.0e6);

    pthread_mutex_lock(&g_mu);
    if (g_close_pending || gen != g_session_gen || !g_enabled) {
        g_close_pending = true;
        drain_close_while_busy_locked();
        g_pipe_busy = false;
        pthread_cond_broadcast(&g_cv);
        pthread_mutex_unlock(&g_mu);
        return NPU_FG_EST_FAIL;
    }

    g_npu_ms = elapsed_ms;
    if (g_gpu_span_open) {
        g_npu_ran_in_span = true;
        g_npu_span_ms += elapsed_ms;
    }

    if (!ok) {
        NPU_LOGW("NPU estimate IPC/DSP failed (history=%u); GPU path resumes", answer.done.history);
        fail_while_busy_locked("fallback: NPU frame failed");
        g_pipe_busy = false;
        pthread_cond_broadcast(&g_cv);
        pthread_mutex_unlock(&g_mu);
        return NPU_FG_EST_FAIL;
    }

    if (answer.sets <= 0) {
        if (answer.done.history < 3u) {
            if (!g_output_ready) set_status_locked("warming up");
            g_pipe_busy = false;
            pthread_cond_broadcast(&g_cv);
            pthread_mutex_unlock(&g_mu);
            return NPU_FG_EST_WARMING;
        }
        NPU_LOGW("NPU estimate returned no motion at history=%u; GPU path resumes", answer.done.history);
        fail_while_busy_locked("fallback: NPU returned empty motion");
        g_pipe_busy = false;
        pthread_cond_broadcast(&g_cv);
        pthread_mutex_unlock(&g_mu);
        return NPU_FG_EST_FAIL;
    }

    motion->sets = answer.sets;
    g_pipe_busy = false;
    pthread_cond_broadcast(&g_cv);
    pthread_mutex_unlock(&g_mu);
    return NPU_FG_EST_READY;
}

bool npu_fg_parity_ok(const uint16_t* npu_rgba16f, const uint16_t* gpu_rgba16f, uint32_t texels) {
    if (!npu_rgba16f || !gpu_rgba16f || texels == 0) return false;
    uint32_t compared = 0;
    uint32_t close = 0;
    for (uint32_t i = 0; i < texels * 4u; i++) {
        const float fa = lsfg_npu_half_to(npu_rgba16f[i]);
        const float fb = lsfg_npu_half_to(gpu_rgba16f[i]);
        compared++;
        if (!isfinite(fa) || !isfinite(fb)) continue;
        const float diff = fabsf(fa - fb);
        const float tol = 0.15f + 0.15f * fabsf(fb);
        if (diff <= tol) close++;
    }
    const bool ok = compared > 0 && close * 100u >= compared * 90u;
    if (!ok) {
        NPU_LOGW("NPU parity failed (%u/%u half samples within tolerance)", close, compared);
        pthread_mutex_lock(&g_mu);
        if (g_enabled) {
            fail_and_release_locked("fallback: parity check failed");
        }
        pthread_mutex_unlock(&g_mu);
    }
    return ok;
}

void npu_fg_shutdown(void) {
    pthread_mutex_lock(&g_mu);
    request_close_locked(true, true);
    pthread_mutex_unlock(&g_mu);
}
