#include "../../main/cpp/winlator/vk/lsfg/npu_fg.h"
#include "../../main/cpp/thirdparty/lsfg-hexagon/host/lsfg_npu_pipe.h"

#include <stdio.h>
#include <string.h>

static int failures;

static void expect(int cond, const char* msg) {
    if (!cond) {
        fprintf(stderr, "FAIL: %s\n", msg);
        failures++;
    }
}

int main(void) {
    /* 1. Default state and starting transition (never shows "off" while enabled). */
    npu_fg_set_enabled(false);
    expect(!npu_fg_enabled(), "option defaults off");
    expect(!npu_fg_active(), "inactive while off");
    expect(strcmp(npu_fg_status(), "off") == 0, "status off");

    npu_fg_set_enabled(true);
    expect(npu_fg_enabled(), "option on");
    expect(strcmp(npu_fg_status(), "starting") == 0, "status transitions to starting when enabled");
    expect(!npu_fg_try_start(640, 400), "start fails without libraries");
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
    expect(npu_fg_parity_ok(a, a, 2), "identical FP16 motion passes parity");
    expect(npu_fg_parity_ok(a, b, 2), "FP16 -0.0 vs +0.0 and small quantization delta pass parity");
    expect(!npu_fg_parity_ok(a, c, 2), "mismatched FP16 motion fails parity");
    expect(!npu_fg_active(), "parity failure clears active");
    expect(strstr(npu_fg_status(), "parity") != NULL, "parity failure status recorded");

    npu_fg_set_enabled(true);
    expect(!npu_fg_parity_ok(d, a, 2), "NaN FP16 motion fails parity");

    /* 5. Option B (npu-27.3.txt): XR mode must refuse CDSP0 start even if enabled is set. */
    npu_fg_set_xr_mode(true);
    npu_fg_set_enabled(true);
    expect(!npu_fg_try_start(640, 400), "XR mode refuses npu_fg_try_start");
    expect(!npu_fg_active(), "XR mode leaves NPU inactive");
    expect(strcmp(npu_fg_status(), "disabled on Android XR") == 0, "XR disabled status recorded");
    npu_fg_set_xr_mode(false);

    npu_fg_set_enabled(false);
    expect(strcmp(npu_fg_status(), "off") == 0, "disable returns status to off");

    if (failures) return 1;
    printf("npu_fg_fallback_test: ok\n");
    return 0;
}
