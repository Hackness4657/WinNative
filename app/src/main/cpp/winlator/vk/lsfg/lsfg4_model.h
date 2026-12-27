// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include "lsfg_dll.h"

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define LSFG4_CACHE_MAGIC    0x3446534Cu /* "LSF4" */
#define LSFG4_CACHE_VERSION  1u
#define LSFG4_SHADER_FIRST   401u
#define LSFG4_SHADER_COUNT   32u

// Fast check whether a cache file begins with the LSF4 header magic.
bool lsfg4_is_v4_cache(const char* cache_path);

// Validate whether dll_path is a compatible LSFG 4.0 Lossless.dll (PE32+ RT_RCDATA 401..432 + SHA-256).
LsfgStatus lsfg4_validate_dll(const char* dll_path);

// Extract & persist the 32 verified DXBC shaders into a compact LSF4 cache file.
LsfgStatus lsfg4_build_cache(const char* dll_path, const char* cache_path);

// Verify an existing LSF4 cache file is intact.
LsfgStatus lsfg4_inspect_cache(const char* cache_path);

// Check whether cache_path matches the size & hash of dll_path.
LsfgStatus lsfg4_cache_matches_source(const char* cache_path, const char* dll_path,
                                      bool* out_matches);

#ifdef __cplusplus
}

#include <array>
#include <vector>

namespace lsfg4 {

struct ModelData {
    std::array<std::vector<uint8_t>, LSFG4_SHADER_COUNT> programs;
    bool valid{false};
};

struct CompiledShader {
    std::vector<uint32_t> spirv;
    std::vector<uint32_t> bindings;
    uint32_t x{0};
    uint32_t y{0};
    uint32_t z{0};
};

bool LoadModelFromCache(const char* cache_path, ModelData& out);

bool CompileShader(const std::vector<uint8_t>& dxbc, int resource_id, bool compat11,
                   bool mixed_fp16, CompiledShader& out);

} // namespace lsfg4
#endif
