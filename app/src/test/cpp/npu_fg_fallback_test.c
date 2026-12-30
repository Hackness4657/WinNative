#include "../../main/cpp/winlator/vk/lsfg/npu_fg.h"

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
    npu_fg_set_enabled(false);
    expect(!npu_fg_enabled(), "option defaults off");
    expect(!npu_fg_active(), "inactive while off");
    expect(strcmp(npu_fg_status(), "off") == 0, "status off");

    npu_fg_set_enabled(true);
    expect(npu_fg_enabled(), "option on");
    expect(!npu_fg_try_start(64, 64), "start fails without libraries");
    expect(!npu_fg_active(), "fallback leaves NPU inactive");
    expect(strstr(npu_fg_status(), "fallback") != NULL, "fallback reason recorded");

    uint16_t a[8] = {1, 2, 3, 4, 5, 6, 7, 8};
    uint16_t b[8] = {1, 2, 3, 4, 5, 6, 7, 8};
    uint16_t c[8] = {900, 900, 900, 900, 900, 900, 900, 900};
    npu_fg_set_enabled(true);
    /* parity helper does not require a live session */
    expect(npu_fg_parity_ok(a, b, 2), "identical motion passes parity");
    expect(!npu_fg_parity_ok(a, c, 2), "mismatched motion fails parity");
    expect(!npu_fg_active(), "parity failure clears active");

    npu_fg_set_enabled(false);
    if (failures) return 1;
    printf("npu_fg_fallback_test: ok\n");
    return 0;
}
