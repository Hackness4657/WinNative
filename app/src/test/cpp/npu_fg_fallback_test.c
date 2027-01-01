#include "../../main/cpp/winlator/vk/lsfg/npu_fg.h"
#include "../../main/cpp/thirdparty/lsfg-hexagon/host/lsfg_npu_pipe.h"

#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

static int failures;

static void expect(int cond, const char* msg) {
    if (!cond) {
        fprintf(stderr, "FAIL: %s\n", msg);
        failures++;
    }
}

static atomic_int g_stress_stop;

static void* ui_toggle_thread(void* arg) {
    (void)arg;
    char buf[192];
    for (int i = 0; i < 400; i++) {
        npu_fg_set_enabled((i & 1) == 0);
        npu_fg_status_copy(buf, sizeof(buf));
        (void)npu_fg_enabled();
        (void)npu_fg_active();
        (void)npu_fg_output_ready();
        (void)npu_fg_last_npu_ms();
        (void)npu_fg_last_gpu_ms();
        (void)npu_fg_gpu_ms_measured();
        if ((i % 25) == 0) {
            npu_fg_configure("/nonexistent/skel", "/nonexistent/params",
                             (i & 2) ? "/nonexistent/a.dll" : "/nonexistent/b.dll");
        }
    }
    atomic_store(&g_stress_stop, 1);
    return NULL;
}

static void* render_loop_thread(void* arg) {
    (void)arg;
    NpuFgFlow flow;
    NpuFgMotion motion;
    memset(&flow, 0, sizeof(flow));
    memset(&motion, 0, sizeof(motion));
    uint32_t frame = 0;
    while (!atomic_load(&g_stress_stop)) {
        npu_fg_gpu_span_begin();
        (void)npu_fg_try_start(640, 400);
        (void)npu_fg_estimate(&flow, &motion, frame++, 2);
        npu_fg_set_output_ready((frame & 3u) == 0u);
        npu_fg_gpu_span_end();
        if ((frame % 50u) == 0u) {
            npu_fg_shutdown();
        }
    }
    return NULL;
}

int main(void) {
    /* 1. Default state and starting transition (never shows "off" while enabled). */
    npu_fg_set_enabled(false);
    expect(!npu_fg_enabled(), "option defaults off");
    expect(!npu_fg_can_run(), "cannot run while off");
    expect(!npu_fg_active(), "inactive while off");
    expect(strcmp(npu_fg_status(), "off") == 0, "status off");

    char status_buf[192];
    expect(npu_fg_status_copy(status_buf, sizeof(status_buf)) == 3, "status_copy length for off");
    expect(strcmp(status_buf, "off") == 0, "status_copy content for off");
    char tiny_buf[3];
    expect(npu_fg_status_copy(tiny_buf, sizeof(tiny_buf)) == 2, "status_copy truncates cleanly");
    expect(strcmp(tiny_buf, "of") == 0, "status_copy truncated content");

    npu_fg_set_enabled(true);
    expect(npu_fg_enabled(), "option on");
    expect(npu_fg_can_run(), "can run before probe failure");
    expect(strcmp(npu_fg_status(), "starting") == 0, "status transitions to starting when enabled");
    expect(!npu_fg_try_start(640, 400), "start fails without libraries");
    expect(!npu_fg_can_run(), "cannot run after probe fallback so renderer skips mid-frame split");
    expect(!npu_fg_active(), "fallback leaves NPU inactive");
    expect(strstr(npu_fg_status(), "fallback") != NULL, "fallback reason recorded");

    /* 2. Regression for npu-live.txt:94 (xfer.ow/oh must match LSFG motion image extent). */
    uint32_t ow = 0, oh = 0;
    npu_fg_motion_extent(640, 400, &ow, &oh);
    expect(ow == 160 && oh == 100, "640x400 flow yields 160x100 motion extent");
    npu_fg_motion_extent(1280, 720, &ow, &oh);
    expect(ow == 320 && oh == 180, "1280x720 flow yields 320x180 motion extent");
    npu_fg_motion_extent(321, 201, &ow, &oh);
    expect(ow == 81 && oh == 51, "odd flow extent rounds identically to LsfgAlpha HalveExtent");

    /* Verify motion placement matches all 3 output images (g0m, d0o1, d0_o2). */
    const char* names[3] = {"g0m", "d0o1", "d0_o2"};
    unsigned have[3] = {0, 0, 0};
    for (int i = 0; i < 3; i++) {
        int img = -1, ch0 = -1;
        expect(lsfg_npu_motion_place(names[i], 4, &img, &ch0) == 1, "motion region name recognized");
        if (img >= 0 && img < 3) have[img] |= 15u << ch0;
    }
    expect(have[0] == 15u && have[1] == 15u && have[2] == 15u, "all 3 motion images mapped");

    /* 3. Regression for npu-live.txt:96-268 (XR must cap VTCM to 4 MB, 4 threads, allow_sleep=1). */
    int vtcm = -1, threads = -1, sleep_ok = -1;
    npu_fg_dsp_limits(true, &vtcm, &threads, &sleep_ok);
    expect(vtcm == (4 << 20), "XR caps VTCM to 4 MB leaving 4 MB free for XR tracking QNN");
    expect(threads == 4, "XR caps HVX threads to 4 leaving 2 HVX units free");
    expect(sleep_ok == 1, "XR enables CDSP sleep between calls");

    npu_fg_dsp_limits(false, &vtcm, &threads, &sleep_ok);
    expect(vtcm == 0, "non-XR phone keeps full auto 8 MB VTCM");
    expect(threads == 0, "non-XR phone keeps auto HVX thread scaling");
    expect(sleep_ok == 0, "non-XR phone keeps low-latency wake mode");

    /* 4. IEEE-754 FP16 parity regression (+0.0 vs -0.0 must pass; large mismatch & NaN fail). */
    const uint16_t h_pos0 = lsfg_npu_half_of(0.0f);
    const uint16_t h_neg0 = 0x8000u; /* IEEE-754 binary16 -0.0 */
    const uint16_t h_half = lsfg_npu_half_of(0.50f);
    const uint16_t h_near = lsfg_npu_half_of(0.55f);
    const uint16_t h_far  = lsfg_npu_half_of(2.00f);
    const uint16_t h_nan  = 0x7e00u;

    uint16_t a[8] = {h_pos0, h_half, h_pos0, h_half, h_pos0, h_half, h_pos0, h_half};
    uint16_t b[8] = {h_neg0, h_near, h_neg0, h_near, h_neg0, h_near, h_neg0, h_near};
    uint16_t c[8] = {h_far,  h_far,  h_far,  h_far,  h_far,  h_far,  h_far,  h_far};
    uint16_t d[8] = {h_nan,  h_nan,  h_nan,  h_nan,  h_nan,  h_nan,  h_nan,  h_nan};

    npu_fg_set_enabled(true);
    expect(npu_fg_can_run(), "re-enabling clears fallback lockout");
    expect(npu_fg_parity_ok(a, a, 2), "identical FP16 motion passes parity");
    expect(npu_fg_parity_ok(a, b, 2), "FP16 -0.0 vs +0.0 and small quantization delta pass parity");
    expect(!npu_fg_parity_ok(a, c, 2), "mismatched FP16 motion fails parity");
    expect(!npu_fg_can_run(), "parity failure stops further mid-frame NPU submits");
    expect(!npu_fg_active(), "parity failure clears active");
    expect(strstr(npu_fg_status(), "parity") != NULL, "parity failure status recorded");

    npu_fg_set_enabled(true);
    expect(!npu_fg_parity_ok(d, a, 2), "NaN FP16 motion fails parity");

    /* 5. Option B (npu-27.3.txt): XR mode must refuse CDSP0 start even if enabled is set. */
    npu_fg_set_xr_mode(true);
    npu_fg_set_enabled(true);
    expect(!npu_fg_can_run(), "XR mode disables npu_fg_can_run");
    expect(!npu_fg_try_start(640, 400), "XR mode refuses npu_fg_try_start");
    expect(!npu_fg_active(), "XR mode leaves NPU inactive");
    expect(strcmp(npu_fg_status(), "disabled on Android XR") == 0, "XR disabled status recorded");
    npu_fg_set_xr_mode(false);

    /* 6. Concurrent UI toggle + render loop stress test (must not race, crash, or deadlock). */
    atomic_store(&g_stress_stop, 0);
    pthread_t t_ui, t_ren;
    expect(pthread_create(&t_ui, NULL, ui_toggle_thread, NULL) == 0, "spawn ui thread");
    expect(pthread_create(&t_ren, NULL, render_loop_thread, NULL) == 0, "spawn render thread");
    pthread_join(t_ui, NULL);
    pthread_join(t_ren, NULL);

    npu_fg_set_enabled(true);
    npu_fg_gpu_span_begin();
    struct timespec span_sleep = {0, 2000000};
    nanosleep(&span_sleep, NULL);
    npu_fg_gpu_span_end();
    expect(npu_fg_gpu_ms_measured(), "GPU span marks measured without NPU run");
    expect(npu_fg_last_gpu_ms() > 0.f, "GPU span records positive elapsed time");

    npu_fg_set_enabled(false);
    npu_fg_shutdown();
    expect(npu_fg_status_copy(status_buf, sizeof(status_buf)) == 3, "status_copy after stress");
    expect(strcmp(status_buf, "off") == 0, "disable returns status to off");

    if (failures) return 1;
    printf("npu_fg_fallback_test: ok\n");
    return 0;
}
