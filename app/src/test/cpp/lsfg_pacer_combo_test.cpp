#include "lsfg_pacer.hpp"

#include <cmath>
#include <cstdio>
#include <cstdlib>

static void expect_combo(float source, float target, float refresh, float native_fps,
                         uint32_t multiplier, float output) {
    const lsfg::LsfgDivisibleCombo combo = lsfg::SelectDivisibleCombo(source, target, refresh);
    if (std::fabs(combo.native_fps - native_fps) > 0.01f || combo.multiplier != multiplier ||
        std::fabs(combo.output_fps - output) > 0.01f) {
        std::fprintf(stderr,
                     "combo mismatch source=%.1f target=%.1f got %.1fx%u=%.1f want %.1fx%u=%.1f\n",
                     source, target, combo.native_fps, combo.multiplier, combo.output_fps,
                     native_fps, multiplier, output);
        std::exit(1);
    }
}

int main() {
    expect_combo(23.0f, 60.0f, 60.0f, 20.0f, 3, 60.0f);
    expect_combo(29.0f, 60.0f, 60.0f, 20.0f, 3, 60.0f);
    expect_combo(30.0f, 60.0f, 60.0f, 30.0f, 2, 60.0f);
    expect_combo(20.0f, 60.0f, 60.0f, 20.0f, 3, 60.0f);
    expect_combo(18.0f, 60.0f, 60.0f, 15.0f, 3, 45.0f);
    expect_combo(20.0f, 40.0f, 60.0f, 20.0f, 2, 40.0f);
    expect_combo(15.0f, 45.0f, 60.0f, 15.0f, 3, 45.0f);
    // 72 Hz: keep custom22 30→60, and prefer 24/36 when the source can sustain them.
    expect_combo(30.0f, 72.0f, 72.0f, 30.0f, 2, 60.0f);
    expect_combo(36.0f, 72.0f, 72.0f, 36.0f, 2, 72.0f);
    expect_combo(24.0f, 72.0f, 72.0f, 24.0f, 3, 72.0f);

    lsfg::LsfgPacer pacer;
    lsfg::LsfgPacerConfig cfg;
    cfg.multiplier = 2;
    cfg.target_rate = 60;
    cfg.refresh_rate = 60.0f;
    pacer.SetConfig(cfg);
    pacer.Reset();
    const lsfg::LsfgPlan first = pacer.Plan(3, 1);
    (void)first;
    if (pacer.Stats().cost_limit == 0) {
        std::fprintf(stderr, "cost_limit should start at the ceiling, got 0\n");
        return 1;
    }

    std::puts("lsfg_pacer_combo_test ok");
    return 0;
}
