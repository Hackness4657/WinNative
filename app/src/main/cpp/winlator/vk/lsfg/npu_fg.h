#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

enum { NPU_FG_LEVELS = 7, NPU_FG_MAX_GENS = 3 };

typedef struct NpuFgFlow {
    uint32_t w[NPU_FG_LEVELS];
    uint32_t h[NPU_FG_LEVELS];
    const uint8_t* mip[NPU_FG_LEVELS];
} NpuFgFlow;

typedef struct NpuFgMotion {
    uint32_t ow;
    uint32_t oh;
    int sets;                                     /* output: motion sets produced (0 during warmup) */
    uint16_t* image[NPU_FG_MAX_GENS][3];          /* per-generation RGBA16F: g0m, d0o1, d0_o2 */
} NpuFgMotion;

typedef enum NpuFgEstimateResult {
    NPU_FG_EST_FAIL = 0,
    NPU_FG_EST_WARMING = 1,
    NPU_FG_EST_READY = 2,
} NpuFgEstimateResult;

void npu_fg_set_enabled(bool enabled);
void npu_fg_set_xr_mode(bool is_xr);
bool npu_fg_xr_mode(void);
bool npu_fg_enabled(void);
bool npu_fg_can_run(void);
bool npu_fg_active(void);
bool npu_fg_output_ready(void);
void npu_fg_set_output_ready(bool ready);
const char* npu_fg_status(void);
size_t npu_fg_status_copy(char* out, size_t cap);
float npu_fg_last_npu_ms(void);
float npu_fg_last_gpu_ms(void);
bool npu_fg_gpu_ms_measured(void);
void npu_fg_note_gpu_ms(float ms);
void npu_fg_gpu_span_begin(void);
void npu_fg_gpu_span_end(void);

/* Compute LSFG 3.1 level-0 motion dimensions for a given flow input extent. */
void npu_fg_motion_extent(uint32_t flow_w, uint32_t flow_h, uint32_t* out_ow, uint32_t* out_oh);

/* Effective DSP sharing budget (4 MB VTCM / 4 HVX threads / allow_sleep on XR; auto 8 MB on phones). */
void npu_fg_dsp_limits(bool is_xr, int* out_vtcm_bytes, int* out_threads, int* out_allow_sleep);

/* paths: skel directory, private params directory, user's Lossless.dll. */
bool npu_fg_configure(const char* skel_dir, const char* params_dir, const char* dll_path);

/* Probe + open. On any failure the GPU path stays in charge and npu_fg_active() is false. */
bool npu_fg_try_start(uint32_t flow_w, uint32_t flow_h);

/* Run one LSFG 3.1 motion estimate. Distinguishes normal 3-frame history warmup from errors. */
NpuFgEstimateResult npu_fg_estimate(const NpuFgFlow* flow, NpuFgMotion* motion,
                                    uint32_t frame, int generations);

/* Compare NPU motion with the GPU reference in IEEE-754 float space. False means fall back. */
bool npu_fg_parity_ok(const uint16_t* npu_rgba16f, const uint16_t* gpu_rgba16f, uint32_t texels);

void npu_fg_shutdown(void);

#ifdef __cplusplus
}
#endif
