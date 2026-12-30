#pragma once

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

enum { NPU_FG_LEVELS = 7 };

typedef struct NpuFgFlow {
    uint32_t w[NPU_FG_LEVELS];
    uint32_t h[NPU_FG_LEVELS];
    const uint8_t* mip[NPU_FG_LEVELS];
} NpuFgFlow;

typedef struct NpuFgMotion {
    uint32_t ow;
    uint32_t oh;
    uint16_t* image[3]; /* RGBA16F, oh rows of ow texels */
} NpuFgMotion;

void npu_fg_set_enabled(bool enabled);
bool npu_fg_enabled(void);
bool npu_fg_active(void);
bool npu_fg_output_ready(void);
void npu_fg_set_output_ready(bool ready);
const char* npu_fg_status(void);
float npu_fg_last_npu_ms(void);
float npu_fg_last_gpu_ms(void);
bool npu_fg_gpu_ms_measured(void);
void npu_fg_note_gpu_ms(float ms);
void npu_fg_gpu_span_begin(void);
void npu_fg_gpu_span_end(void);

/* paths: skel directory, private params directory, user's Lossless.dll. */
bool npu_fg_configure(const char* skel_dir, const char* params_dir, const char* dll_path);

/* Probe + open. On any failure the GPU path stays in charge and npu_fg_active() is false. */
bool npu_fg_try_start(uint32_t flow_w, uint32_t flow_h);

/* Run one LSFG 3.1 motion estimate. Returns false on timeout, init loss, or empty motion. */
bool npu_fg_estimate(const NpuFgFlow* flow, NpuFgMotion* motion, uint32_t frame, int generations);

/* Compare NPU motion with the GPU reference. False means fall back. */
bool npu_fg_parity_ok(const uint16_t* npu_rgba16f, const uint16_t* gpu_rgba16f, uint32_t texels);

void npu_fg_shutdown(void);

#ifdef __cplusplus
}
#endif
