#include "npu_fg.h"

#include "lsfg_npu_local.h"
#include "lsfg_npu_pipe.h"

#include <math.h>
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

static bool g_enabled;
static bool g_xr_mode;
static bool g_active;
static bool g_output_ready;
static bool g_probed_ok;
static bool g_probe_failed;
static uint32_t g_flow_w;
static uint32_t g_flow_h;
static uint32_t g_connect_polls;
static char g_status[192] = "off";
static float g_npu_ms;
static float g_gpu_ms;
static bool g_gpu_measured;
static struct timespec g_gpu_span_start;
static bool g_gpu_span_open;
static lsfg_npu_local_config g_cfg;
static lsfg_npu_pipe* g_pipe;
static char g_skel[512];
static char g_params[512];
static char g_dll[512];

static void set_status(const char* text) {
    snprintf(g_status, sizeof(g_status), "%s", text ? text : "");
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
    if (g_xr_mode != is_xr) {
        g_xr_mode = is_xr;
        if (g_pipe) {
            npu_fg_shutdown();
            g_probe_failed = false;
            if (g_enabled) set_status("starting");
        }
    }
}

bool npu_fg_xr_mode(void) { return g_xr_mode; }

void npu_fg_set_enabled(bool enabled) {
    if (!enabled) {
        g_enabled = false;
        g_probe_failed = false;
        npu_fg_shutdown();
        set_status("off");
        return;
    }
    const bool was_enabled = g_enabled;
    g_enabled = true;
    if (!was_enabled || g_probe_failed) {
        g_probe_failed = false;
        g_connect_polls = 0;
        if (!g_active) set_status("starting");
    }
}

bool npu_fg_enabled(void) { return g_enabled; }
bool npu_fg_active(void) { return g_enabled && g_active; }
bool npu_fg_output_ready(void) { return npu_fg_active() && g_output_ready; }
void npu_fg_set_output_ready(bool ready) {
    g_output_ready = ready;
    if (ready && npu_fg_active()) {
        set_status("active");
        NPU_LOGI("NPU frame generation active (%ux%u, xr=%d)", g_flow_w, g_flow_h, g_xr_mode ? 1 : 0);
    }
}
const char* npu_fg_status(void) { return g_status; }
float npu_fg_last_npu_ms(void) { return g_npu_ms; }
float npu_fg_last_gpu_ms(void) { return g_gpu_ms; }
bool npu_fg_gpu_ms_measured(void) { return g_gpu_measured; }

void npu_fg_gpu_span_begin(void) {
    if (!g_enabled) return;
    clock_gettime(CLOCK_MONOTONIC, &g_gpu_span_start);
    g_gpu_span_open = true;
}

void npu_fg_gpu_span_end(void) {
    if (!g_gpu_span_open) return;
    g_gpu_span_open = false;
    struct timespec end;
    clock_gettime(CLOCK_MONOTONIC, &end);
    float ms = (float)((end.tv_sec - g_gpu_span_start.tv_sec) * 1000.0 +
                       (end.tv_nsec - g_gpu_span_start.tv_nsec) / 1.0e6);
    if (g_npu_ms > 0.f && ms > g_npu_ms) ms -= g_npu_ms;
    npu_fg_note_gpu_ms(ms);
}

void npu_fg_note_gpu_ms(float ms) {
    if (ms <= 0.f) {
        g_gpu_measured = false;
        g_gpu_ms = 0.f;
        return;
    }
    g_gpu_ms = ms;
    g_gpu_measured = true;
}

bool npu_fg_configure(const char* skel_dir, const char* params_dir, const char* dll_path) {
    const char* s = skel_dir ? skel_dir : "";
    const char* p = params_dir ? params_dir : "";
    const char* d = dll_path ? dll_path : "";
    const bool changed = strcmp(g_skel, s) != 0 || strcmp(g_params, p) != 0 || strcmp(g_dll, d) != 0;
    snprintf(g_skel, sizeof(g_skel), "%s", s);
    snprintf(g_params, sizeof(g_params), "%s", p);
    snprintf(g_dll, sizeof(g_dll), "%s", d);
    if (changed) {
        g_probed_ok = false;
        g_probe_failed = false;
        if (g_pipe) npu_fg_shutdown();
    }
    return g_skel[0] && g_params[0];
}

static void npu_log(void* ctx, const char* line) {
    (void)ctx;
    NPU_LOGI("%s", line ? line : "");
}

static void fail_and_release(const char* reason) {
    npu_fg_shutdown();
    g_probe_failed = true;
    set_status(reason);
}

bool npu_fg_try_start(uint32_t flow_w, uint32_t flow_h) {
    if (!g_enabled) {
        set_status("off");
        return false;
    }
    if (g_xr_mode) {
        fail_and_release("disabled on Android XR");
        return false;
    }
    if (g_active && g_pipe && flow_w == g_flow_w && flow_h == g_flow_h) {
        return true;
    }
    if (g_probe_failed) {
        return false;
    }
    if (!g_skel[0] || !g_dll[0]) {
        fail_and_release("fallback: Lossless.dll or NPU library missing");
        return false;
    }
    if (flow_w < 256u || flow_h < 256u || flow_w > 4096u || flow_h > 4096u) {
        fail_and_release("fallback: unsupported flow size");
        return false;
    }

    if (g_active && (flow_w != g_flow_w || flow_h != g_flow_h)) {
        g_active = false;
        g_output_ready = false;
        g_connect_polls = 0;
    }

    if (!g_probed_ok) {
        lsfg_npu_local_config_init(&g_cfg);
        g_cfg.dsp_dir = g_skel;
        g_cfg.params_dir = g_params;
        g_cfg.dll_path = g_dll;
        g_cfg.log = npu_log;
        npu_fg_dsp_limits(g_xr_mode, &g_cfg.vtcm_bytes, &g_cfg.threads, &g_cfg.allow_sleep);

        lsfg_npu_local_status probe;
        memset(&probe, 0, sizeof(probe));
        const int state = lsfg_npu_local_probe(&g_cfg, &probe);
        NPU_LOGI("probe state=%d rc=%d xr=%d vtcm=%d threads=%d sleep=%d reason=%s",
                 state, probe.rc, g_xr_mode ? 1 : 0, g_cfg.vtcm_bytes, g_cfg.threads,
                 g_cfg.allow_sleep, probe.reason);
        if (state != LSFG_NPU_LOCAL_OK) {
            char msg[192];
            snprintf(msg, sizeof(msg), "fallback: %.180s",
                     probe.reason[0] ? probe.reason : "NPU probe failed");
            fail_and_release(msg);
            return false;
        }

        char why[192];
        why[0] = 0;
        if (!lsfg_npu_local_check_dll(&g_cfg, why, sizeof(why))) {
            char msg[192];
            snprintf(msg, sizeof(msg), "fallback: %.180s",
                     why[0] ? why : "Lossless.dll rejected");
            fail_and_release(msg);
            return false;
        }
        g_probed_ok = true;
    }

    if (!g_pipe) {
        lsfg_npu_host host;
        memset(&host, 0, sizeof(host));
        host.log = npu_log;
        g_pipe = lsfg_npu_pipe_new(&host);
        if (!g_pipe || !lsfg_npu_pipe_start(g_pipe)) {
            fail_and_release("fallback: NPU worker failed");
            return false;
        }
        lsfg_npu_pipe_set_connect(g_pipe, lsfg_npu_local_open, &g_cfg);
        g_connect_polls = 0;
    }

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
    if (!lsfg_npu_pipe_service(g_pipe, &xfer, 0, &offer_w, &offer_h)) {
        g_connect_polls++;
        if (g_connect_polls > NPU_FG_CONNECT_MAX_POLLS) {
            fail_and_release("fallback: NPU session timed out");
            return false;
        }
        set_status("starting (preparing NPU)");
        return false;
    }

    if (!lsfg_npu_pipe_motion_ok(g_pipe)) {
        fail_and_release("fallback: NPU motion layout mismatch");
        return false;
    }

    g_active = true;
    g_output_ready = false;
    g_flow_w = flow_w;
    g_flow_h = flow_h;
    g_connect_polls = 0;
    set_status("warming up");
    NPU_LOGI("NPU session connected at flow %ux%u (motion %ux%u, xr=%d)",
             flow_w, flow_h, xfer.ow, xfer.oh, g_xr_mode ? 1 : 0);
    return true;
}

NpuFgEstimateResult npu_fg_estimate(const NpuFgFlow* flow, NpuFgMotion* motion,
                                    uint32_t frame, int generations) {
    if (!npu_fg_active() || !g_pipe || !flow || !motion) return NPU_FG_EST_FAIL;
    motion->sets = 0;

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
    lsfg_npu_pipe_post(g_pipe, frame, frame, &xfer, 20, 100, 0, ng);
    lsfg_npu_answer answer;
    memset(&answer, 0, sizeof(answer));
    const int ok = lsfg_npu_pipe_join(g_pipe, &answer);
    lsfg_npu_pipe_mot_release(g_pipe, frame);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    g_npu_ms = (float)((t1.tv_sec - t0.tv_sec) * 1000.0 + (t1.tv_nsec - t0.tv_nsec) / 1.0e6);

    if (!ok) {
        NPU_LOGW("NPU estimate IPC/DSP failed (history=%u); GPU path resumes", answer.done.history);
        fail_and_release("fallback: NPU frame failed");
        return NPU_FG_EST_FAIL;
    }

    if (answer.sets <= 0) {
        if (answer.done.history < 3u) {
            if (!g_output_ready) set_status("warming up");
            return NPU_FG_EST_WARMING;
        }
        NPU_LOGW("NPU estimate returned no motion at history=%u; GPU path resumes", answer.done.history);
        fail_and_release("fallback: NPU returned empty motion");
        return NPU_FG_EST_FAIL;
    }

    motion->sets = answer.sets;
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
        fail_and_release("fallback: parity check failed");
    }
    return ok;
}

void npu_fg_shutdown(void) {
    if (g_pipe) {
        lsfg_npu_pipe_close(g_pipe);
        g_pipe = NULL;
    }
    g_active = false;
    g_output_ready = false;
    g_probed_ok = false;
    g_flow_w = 0;
    g_flow_h = 0;
    g_connect_polls = 0;
    g_npu_ms = 0.f;
    g_gpu_ms = 0.f;
    g_gpu_measured = false;
    g_gpu_span_open = false;
}
