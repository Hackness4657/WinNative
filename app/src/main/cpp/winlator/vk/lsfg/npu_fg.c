#include "npu_fg.h"

#include "lsfg_npu_local.h"
#include "lsfg_npu_pipe.h"

#include <android/log.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#define NPU_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "NpuFg", __VA_ARGS__)
#define NPU_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "NpuFg", __VA_ARGS__)

static bool g_enabled;
static bool g_active;
static bool g_output_ready;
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

void npu_fg_set_enabled(bool enabled) {
    g_enabled = enabled;
    if (!enabled) {
        npu_fg_shutdown();
        set_status("off");
    }
}

bool npu_fg_enabled(void) { return g_enabled; }
bool npu_fg_active(void) { return g_enabled && g_active; }
bool npu_fg_output_ready(void) { return npu_fg_active() && g_output_ready; }
void npu_fg_set_output_ready(bool ready) { g_output_ready = ready; }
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
    snprintf(g_skel, sizeof(g_skel), "%s", skel_dir ? skel_dir : "");
    snprintf(g_params, sizeof(g_params), "%s", params_dir ? params_dir : "");
    snprintf(g_dll, sizeof(g_dll), "%s", dll_path ? dll_path : "");
    return g_skel[0] && g_params[0];
}

static void npu_log(void* ctx, const char* line) {
    (void)ctx;
    NPU_LOGI("%s", line ? line : "");
}

bool npu_fg_try_start(uint32_t flow_w, uint32_t flow_h) {
    g_active = false;
    if (!g_enabled) {
        set_status("off");
        return false;
    }
    if (!g_skel[0] || !g_dll[0]) {
        set_status("fallback: Lossless.dll or NPU library missing");
        return false;
    }

    lsfg_npu_local_config_init(&g_cfg);
    g_cfg.dsp_dir = g_skel;
    g_cfg.params_dir = g_params;
    g_cfg.dll_path = g_dll;
    g_cfg.log = npu_log;

    lsfg_npu_local_status probe;
    memset(&probe, 0, sizeof(probe));
    const int state = lsfg_npu_local_probe(&g_cfg, &probe);
    NPU_LOGI("probe state=%d rc=%d reason=%s", state, probe.rc, probe.reason);
    if (state != LSFG_NPU_LOCAL_OK) {
        set_status(probe.reason[0] ? probe.reason : "fallback: NPU probe failed");
        return false;
    }

    char why[192];
    why[0] = 0;
    if (!lsfg_npu_local_check_dll(&g_cfg, why, sizeof(why))) {
        set_status(why[0] ? why : "fallback: Lossless.dll rejected");
        return false;
    }

    if (!g_pipe) {
        lsfg_npu_host host;
        memset(&host, 0, sizeof(host));
        host.log = npu_log;
        g_pipe = lsfg_npu_pipe_new(&host);
        if (!g_pipe || !lsfg_npu_pipe_start(g_pipe)) {
            set_status("fallback: NPU worker failed");
            return false;
        }
        lsfg_npu_pipe_set_connect(g_pipe, lsfg_npu_local_open, &g_cfg);
    }

    lsfg_npu_xfer xfer;
    memset(&xfer, 0, sizeof(xfer));
    xfer.w[0] = flow_w;
    xfer.h[0] = flow_h;
    uint32_t offer_w = 0, offer_h = 0;
    if (!lsfg_npu_pipe_service(g_pipe, &xfer, 1, &offer_w, &offer_h) || !lsfg_npu_pipe_motion_ok(g_pipe)) {
        set_status("fallback: NPU session did not become ready");
        return false;
    }

    g_active = true;
    set_status("active");
    NPU_LOGI("NPU frame generation active at flow %ux%u", flow_w, flow_h);
    return true;
}

bool npu_fg_estimate(const NpuFgFlow* flow, NpuFgMotion* motion, uint32_t frame, int generations) {
    if (!npu_fg_active() || !g_pipe || !flow || !motion) return false;
    lsfg_npu_xfer xfer;
    memset(&xfer, 0, sizeof(xfer));
    for (int i = 0; i < NPU_FG_LEVELS; i++) {
        xfer.w[i] = flow->w[i];
        xfer.h[i] = flow->h[i];
        xfer.mip[i] = flow->mip[i];
    }
    xfer.ow = motion->ow;
    xfer.oh = motion->oh;
    for (int g = 0; g < 3; g++) {
        for (int image = 0; image < 3; image++) {
            xfer.mot[g][image] = motion->image[image];
        }
    }
    const int ng = generations < 1 ? 1 : (generations > 3 ? 3 : generations);
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    lsfg_npu_pipe_post(g_pipe, frame, frame, &xfer, 20, 40, 0, ng);
    lsfg_npu_answer answer;
    memset(&answer, 0, sizeof(answer));
    const int ok = lsfg_npu_pipe_join(g_pipe, &answer);
    lsfg_npu_pipe_mot_release(g_pipe, frame);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    g_npu_ms = (float)((t1.tv_sec - t0.tv_sec) * 1000.0 + (t1.tv_nsec - t0.tv_nsec) / 1.0e6);
    if (!ok || answer.sets <= 0) {
        g_active = false;
        set_status("fallback: NPU frame failed");
        NPU_LOGW("NPU estimate failed; GPU path resumes");
        return false;
    }
    return true;
}

bool npu_fg_parity_ok(const uint16_t* npu_rgba16f, const uint16_t* gpu_rgba16f, uint32_t texels) {
    if (!npu_rgba16f || !gpu_rgba16f || texels == 0) return false;
    uint32_t compared = 0;
    uint32_t close = 0;
    for (uint32_t i = 0; i < texels * 4u; i++) {
        const uint16_t a = npu_rgba16f[i];
        const uint16_t b = gpu_rgba16f[i];
        compared++;
        const int da = (int)a - (int)b;
        if (da <= 64 && da >= -64) close++;
    }
    const bool ok = compared > 0 && close * 100u >= compared * 90u;
    if (!ok) {
        g_active = false;
        set_status("fallback: parity check failed");
        NPU_LOGW("NPU parity failed (%u/%u half samples)", close, compared);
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
    g_npu_ms = 0.f;
    g_gpu_ms = 0.f;
    g_gpu_measured = false;
}
