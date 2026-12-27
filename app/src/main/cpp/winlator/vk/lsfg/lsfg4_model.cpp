// SPDX-FileCopyrightText: Copyright 2026 AreChen / LSFG4-VK
// SPDX-License-Identifier: GPL-3.0-only
#include "lsfg4_model.h"

#include <android/log.h>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <string>
#include <vector>

#include <dxbc_modinfo.h>
#include <dxbc_module.h>
#include <dxbc_reader.h>

#define LSFG4_TAG "Lsfg4Model"
#define LSFG4_LOGI(...) __android_log_print(ANDROID_LOG_INFO, LSFG4_TAG, __VA_ARGS__)
#define LSFG4_LOGW(...) __android_log_print(ANDROID_LOG_WARN, LSFG4_TAG, __VA_ARGS__)

namespace {

constexpr size_t LSFG4_MAX_FILE_BYTES = 64u * 1024u * 1024u;
constexpr uint32_t DXBC_MAGIC = 0x43425844u; // "DXBC"
constexpr char LSFG4_EXPECTED_SHA256[] =
    "3514a3db9af6e18275760fe150423f190913782445cc13e6cbba9498de359805";

struct Lsfg4CacheHeader {
    uint32_t magic;
    uint32_t version;
    uint64_t source_size;
    uint64_t source_hash;
    uint32_t module_count;
    uint32_t reserved;
};

struct Lsfg4CacheEntryHeader {
    uint32_t id;
    uint32_t byte_len;
};

// Minimal self-contained SHA-256 (FIPS 180-4) to verify the 32 LSFG 4.0 DXBC resources.
class Sha256 {
public:
    Sha256() { reset(); }

    void reset() {
        state_[0] = 0x6a09e667u;
        state_[1] = 0xbb67ae85u;
        state_[2] = 0x3c6ef372u;
        state_[3] = 0xa54ff53au;
        state_[4] = 0x510e527fu;
        state_[5] = 0x9b05688cu;
        state_[6] = 0x1f83d9abu;
        state_[7] = 0x5be0cd19u;
        bit_len_ = 0;
        buf_len_ = 0;
    }

    void update(const uint8_t* data, size_t len) {
        for (size_t i = 0; i < len; ++i) {
            buf_[buf_len_++] = data[i];
            if (buf_len_ == 64) {
                transform(buf_);
                bit_len_ += 512;
                buf_len_ = 0;
            }
        }
    }

    std::string finalHex() {
        uint64_t total_bits = bit_len_ + static_cast<uint64_t>(buf_len_) * 8ull;
        buf_[buf_len_++] = 0x80u;
        if (buf_len_ > 56) {
            while (buf_len_ < 64) buf_[buf_len_++] = 0;
            transform(buf_);
            buf_len_ = 0;
        }
        while (buf_len_ < 56) buf_[buf_len_++] = 0;
        for (int i = 7; i >= 0; --i) {
            buf_[buf_len_++] = static_cast<uint8_t>((total_bits >> (i * 8)) & 0xffu);
        }
        transform(buf_);

        static const char hex[] = "0123456789abcdef";
        std::string out(64, '0');
        for (int i = 0; i < 8; ++i) {
            for (int j = 0; j < 8; ++j) {
                out[static_cast<size_t>(i * 8 + j)] = hex[(state_[i] >> (28 - j * 4)) & 0xfu];
            }
        }
        return out;
    }

private:
    static inline uint32_t rotr(uint32_t x, uint32_t n) { return (x >> n) | (x << (32 - n)); }

    void transform(const uint8_t block[64]) {
        static const uint32_t k[64] = {
            0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u,
            0x923f82a4u, 0xab1c5ed5u, 0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u,
            0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u, 0xe49b69c1u, 0xefbe4786u,
            0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
            0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u,
            0x06ca6351u, 0x14292967u, 0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u,
            0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u, 0xa2bfe8a1u, 0xa81a664bu,
            0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
            0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au,
            0x5b9cca4fu, 0x682e6ff3u, 0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u,
            0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u};

        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            w[i] = (static_cast<uint32_t>(block[i * 4]) << 24) |
                   (static_cast<uint32_t>(block[i * 4 + 1]) << 16) |
                   (static_cast<uint32_t>(block[i * 4 + 2]) << 8) |
                   static_cast<uint32_t>(block[i * 4 + 3]);
        }
        for (int i = 16; i < 64; ++i) {
            const uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            const uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }

        uint32_t a = state_[0], b = state_[1], c = state_[2], d = state_[3];
        uint32_t e = state_[4], f = state_[5], g = state_[6], h = state_[7];
        for (int i = 0; i < 64; ++i) {
            const uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            const uint32_t ch = (e & f) ^ ((~e) & g);
            const uint32_t t1 = h + S1 + ch + k[i] + w[i];
            const uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            const uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            const uint32_t t2 = S0 + maj;
            h = g; g = f; f = e; e = d + t1;
            d = c; c = b; b = a; a = t1 + t2;
        }

        state_[0] += a; state_[1] += b; state_[2] += c; state_[3] += d;
        state_[4] += e; state_[5] += f; state_[6] += g; state_[7] += h;
    }

    uint32_t state_[8]{};
    uint64_t bit_len_{0};
    uint8_t buf_[64]{};
    size_t buf_len_{0};
};

uint64_t fnv1a64(const uint8_t* data, size_t size) {
    uint64_t hash = 1469598103934665603ULL;
    for (size_t i = 0; i < size; ++i) {
        hash ^= static_cast<uint64_t>(data[i]);
        hash *= 1099511628211ULL;
    }
    return hash;
}

bool readFileBytes(const char* path, std::vector<uint8_t>& out) {
    if (!path || !*path) return false;
    std::ifstream f(path, std::ios::binary | std::ios::ate);
    if (!f) return false;
    const std::streamoff sz = f.tellg();
    if (sz <= 0 || static_cast<size_t>(sz) > LSFG4_MAX_FILE_BYTES) return false;
    out.resize(static_cast<size_t>(sz));
    f.seekg(0, std::ios::beg);
    return static_cast<bool>(f.read(reinterpret_cast<char*>(out.data()), sz));
}

struct ByteSlice {
    const uint8_t* data{nullptr};
    size_t size{0};

    bool readU16(size_t pos, uint16_t& out) const {
        if (pos > size || size - pos < 2) return false;
        out = static_cast<uint16_t>(data[pos] | (static_cast<uint16_t>(data[pos + 1]) << 8));
        return true;
    }

    bool readU32(size_t pos, uint32_t& out) const {
        if (pos > size || size - pos < 4) return false;
        out = static_cast<uint32_t>(data[pos]) |
              (static_cast<uint32_t>(data[pos + 1]) << 8) |
              (static_cast<uint32_t>(data[pos + 2]) << 16) |
              (static_cast<uint32_t>(data[pos + 3]) << 24);
        return true;
    }

    bool findDir(size_t dir, uint32_t id, bool sub, size_t& out_offset) const {
        uint16_t named = 0, ids = 0;
        if (dir > size || size - dir < 16) return false;
        if (!readU16(dir + 12, named) || !readU16(dir + 14, ids)) return false;
        const uint32_t count = static_cast<uint32_t>(named) + static_cast<uint32_t>(ids);
        if (count > 4096 || 8u * count > size - dir - 16) return false;
        for (uint32_t i = 0; i < count; ++i) {
            const size_t entry = dir + 16 + static_cast<size_t>(i) * 8;
            uint32_t entry_id = 0, value = 0;
            if (!readU32(entry, entry_id) || !readU32(entry + 4, value)) return false;
            if (entry_id != id) continue;
            if ((value >> 31) != (sub ? 1u : 0u)) return false;
            out_offset = value & 0x7fffffffu;
            return true;
        }
        return false;
    }
};

LsfgStatus extractProgramsFromDll(const std::vector<uint8_t>& file_bytes,
                                  std::array<ByteSlice, LSFG4_SHADER_COUNT>& out_programs) {
    ByteSlice file{file_bytes.data(), file_bytes.size()};
    uint16_t dos_magic = 0;
    uint32_t pe_off = 0, pe_sig = 0;
    uint16_t opt_magic = 0, sections = 0, opt_header = 0;

    if (!file.readU16(0, dos_magic) || dos_magic != 0x5a4du) return LSFG_NOT_PORTABLE_EXECUTABLE;
    if (!file.readU32(60, pe_off) || pe_off >= file.size) return LSFG_NOT_PORTABLE_EXECUTABLE;
    if (!file.readU32(pe_off, pe_sig) || pe_sig != 0x00004550u) return LSFG_NOT_PORTABLE_EXECUTABLE;
    if (!file.readU16(pe_off + 24, opt_magic) || opt_magic != 0x020bu) {
        return LSFG_NOT_PORTABLE_EXECUTABLE;
    }
    if (!file.readU16(pe_off + 6, sections) || !file.readU16(pe_off + 20, opt_header)) {
        return LSFG_NOT_PORTABLE_EXECUTABLE;
    }

    uint32_t rva = 0, res_size = 0;
    if (!file.readU32(pe_off + 24 + 128, rva) || !file.readU32(pe_off + 24 + 132, res_size)) {
        return LSFG_MISSING_SHADERS;
    }
    if (!rva || sections > 96 || opt_header < 136) return LSFG_MISSING_SHADERS;

    ByteSlice res{};
    for (uint16_t i = 0; i < sections; ++i) {
        const size_t pos = static_cast<size_t>(pe_off) + 24 + opt_header + 40u * i;
        uint32_t va = 0, length = 0, start = 0;
        if (!file.readU32(pos + 12, va) || !file.readU32(pos + 16, length) ||
            !file.readU32(pos + 20, start)) {
            return LSFG_NOT_PORTABLE_EXECUTABLE;
        }
        if (rva < va || rva - va >= length) continue;
        if (start > file.size || length > file.size - start) return LSFG_NOT_PORTABLE_EXECUTABLE;
        if (res_size > length - (rva - va)) return LSFG_NOT_PORTABLE_EXECUTABLE;
        res = {file.data + start + (rva - va), res_size};
        break;
    }
    if (!res.data) return LSFG_MISSING_SHADERS;

    size_t rcdata_dir = 0;
    if (!res.findDir(0, 10u /* RT_RCDATA */, true, rcdata_dir)) return LSFG_MISSING_SHADERS;

    Sha256 sha;
    for (uint32_t i = 0; i < LSFG4_SHADER_COUNT; ++i) {
        size_t id_dir = 0, entry = 0;
        if (!res.findDir(rcdata_dir, LSFG4_SHADER_FIRST + i, true, id_dir)) {
            return LSFG_MISSING_SHADERS;
        }
        if (!res.findDir(id_dir, 1033u, false, entry)) {
            return LSFG_MISSING_SHADERS;
        }
        uint32_t ptr = 0, len = 0;
        if (!res.readU32(entry, ptr) || !res.readU32(entry + 4, len)) {
            return LSFG_MISSING_SHADERS;
        }
        if (ptr < rva || len < 32 || len > 1024u * 1024u) return LSFG_MISSING_SHADERS;
        const size_t offset = ptr - rva;
        if (offset > res.size || len > res.size - offset) return LSFG_MISSING_SHADERS;

        uint32_t magic = 0, dxbc_len = 0;
        if (!res.readU32(offset, magic) || !res.readU32(offset + 24, dxbc_len)) {
            return LSFG_MISSING_SHADERS;
        }
        if (magic != DXBC_MAGIC || dxbc_len != len) return LSFG_MISSING_SHADERS;

        out_programs[i] = {res.data + offset, len};
        sha.update(res.data + entry + 4, 4);
        sha.update(out_programs[i].data, out_programs[i].size);
    }

    const std::string digest = sha.finalHex();
    if (digest != LSFG4_EXPECTED_SHA256) {
        LSFG4_LOGW("LSFG 4.0 resource digest mismatch: %s", digest.c_str());
        return LSFG_MISSING_SHADERS;
    }
    return LSFG_OK;
}

} // namespace

extern "C" {

bool lsfg4_is_v4_cache(const char* cache_path) {
    if (!cache_path || !*cache_path) return false;
    std::ifstream f(cache_path, std::ios::binary);
    if (!f) return false;
    uint32_t magic = 0;
    if (!f.read(reinterpret_cast<char*>(&magic), sizeof(magic))) return false;
    return magic == LSFG4_CACHE_MAGIC;
}

LsfgStatus lsfg4_validate_dll(const char* dll_path) {
    std::vector<uint8_t> bytes;
    if (!readFileBytes(dll_path, bytes)) return LSFG_UNREADABLE_FILE;
    std::array<ByteSlice, LSFG4_SHADER_COUNT> programs;
    return extractProgramsFromDll(bytes, programs);
}

LsfgStatus lsfg4_build_cache(const char* dll_path, const char* cache_path) {
    if (!dll_path || !cache_path) return LSFG_NOT_INSTALLED;
    std::vector<uint8_t> bytes;
    if (!readFileBytes(dll_path, bytes)) return LSFG_UNREADABLE_FILE;

    std::array<ByteSlice, LSFG4_SHADER_COUNT> programs;
    const LsfgStatus status = extractProgramsFromDll(bytes, programs);
    if (status != LSFG_OK) return status;

    const std::string tmp_path = std::string(cache_path) + ".tmp";
    {
        std::ofstream out(tmp_path, std::ios::binary | std::ios::trunc);
        if (!out) return LSFG_CACHE_UNUSABLE;

        Lsfg4CacheHeader hdr{};
        hdr.magic = LSFG4_CACHE_MAGIC;
        hdr.version = LSFG4_CACHE_VERSION;
        hdr.source_size = static_cast<uint64_t>(bytes.size());
        hdr.source_hash = fnv1a64(bytes.data(), bytes.size());
        hdr.module_count = LSFG4_SHADER_COUNT;
        hdr.reserved = 0;
        out.write(reinterpret_cast<const char*>(&hdr), sizeof(hdr));

        for (uint32_t i = 0; i < LSFG4_SHADER_COUNT; ++i) {
            Lsfg4CacheEntryHeader entry{};
            entry.id = LSFG4_SHADER_FIRST + i;
            entry.byte_len = static_cast<uint32_t>(programs[i].size);
            out.write(reinterpret_cast<const char*>(&entry), sizeof(entry));
            out.write(reinterpret_cast<const char*>(programs[i].data),
                      static_cast<std::streamsize>(programs[i].size));
        }
        out.flush();
        if (!out.good()) {
            std::remove(tmp_path.c_str());
            return LSFG_CACHE_UNUSABLE;
        }
    }

    if (std::rename(tmp_path.c_str(), cache_path) != 0) {
        std::remove(tmp_path.c_str());
        return LSFG_CACHE_UNUSABLE;
    }

    LSFG4_LOGI("Built LSFG 4.0 shader cache at %s (%zu source bytes)", cache_path, bytes.size());
    return LSFG_OK;
}

LsfgStatus lsfg4_inspect_cache(const char* cache_path) {
    lsfg4::ModelData data;
    return lsfg4::LoadModelFromCache(cache_path, data) ? LSFG_OK : LSFG_CACHE_UNUSABLE;
}

LsfgStatus lsfg4_cache_matches_source(const char* cache_path, const char* dll_path,
                                      bool* out_matches) {
    if (out_matches) *out_matches = false;
    if (!cache_path || !dll_path) return LSFG_NOT_INSTALLED;

    std::ifstream in(cache_path, std::ios::binary);
    if (!in) return LSFG_CACHE_UNUSABLE;
    Lsfg4CacheHeader hdr{};
    if (!in.read(reinterpret_cast<char*>(&hdr), sizeof(hdr))) return LSFG_CACHE_UNUSABLE;
    if (hdr.magic != LSFG4_CACHE_MAGIC || hdr.version != LSFG4_CACHE_VERSION ||
        hdr.module_count != LSFG4_SHADER_COUNT) {
        return LSFG_CACHE_UNUSABLE;
    }

    std::vector<uint8_t> bytes;
    if (!readFileBytes(dll_path, bytes)) return LSFG_UNREADABLE_FILE;

    const bool matches = (hdr.source_size == static_cast<uint64_t>(bytes.size())) &&
                         (hdr.source_hash == fnv1a64(bytes.data(), bytes.size()));
    if (out_matches) *out_matches = matches;
    return LSFG_OK;
}

} // extern "C"

namespace lsfg4 {

bool LoadModelFromCache(const char* cache_path, ModelData& out) {
    out.valid = false;
    if (!cache_path || !*cache_path) return false;

    std::ifstream in(cache_path, std::ios::binary);
    if (!in) return false;

    Lsfg4CacheHeader hdr{};
    if (!in.read(reinterpret_cast<char*>(&hdr), sizeof(hdr))) return false;
    if (hdr.magic != LSFG4_CACHE_MAGIC || hdr.version != LSFG4_CACHE_VERSION ||
        hdr.module_count != LSFG4_SHADER_COUNT) {
        return false;
    }

    Sha256 sha;
    for (uint32_t i = 0; i < LSFG4_SHADER_COUNT; ++i) {
        Lsfg4CacheEntryHeader entry{};
        if (!in.read(reinterpret_cast<char*>(&entry), sizeof(entry))) return false;
        if (entry.id != LSFG4_SHADER_FIRST + i || entry.byte_len < 32 ||
            entry.byte_len > 1024u * 1024u) {
            return false;
        }
        auto& prog = out.programs[i];
        prog.resize(entry.byte_len);
        if (!in.read(reinterpret_cast<char*>(prog.data()),
                     static_cast<std::streamsize>(entry.byte_len))) {
            return false;
        }
        uint8_t len_le[4] = {
            static_cast<uint8_t>(entry.byte_len & 0xffu),
            static_cast<uint8_t>((entry.byte_len >> 8) & 0xffu),
            static_cast<uint8_t>((entry.byte_len >> 16) & 0xffu),
            static_cast<uint8_t>((entry.byte_len >> 24) & 0xffu),
        };
        sha.update(len_le, 4);
        sha.update(prog.data(), prog.size());
    }

    if (sha.finalHex() != LSFG4_EXPECTED_SHA256) {
        LSFG4_LOGW("LSFG 4.0 cache integrity check failed for %s", cache_path);
        return false;
    }

    out.valid = true;
    return true;
}

bool CompileShader(const std::vector<uint8_t>& dxbc, int resource_id, bool compat11,
                   bool mixed_fp16, CompiledShader& out) {
    out = CompiledShader{};
    if (dxbc.size() < 32) return false;

    const bool use_mixed =
        mixed_fp16 &&
        ((resource_id >= 406 && resource_id <= 409) ||
         (resource_id >= 412 && resource_id <= 414) ||
         (resource_id >= 423 && resource_id <= 425));

    try {
        dxvk::DxbcReader reader(reinterpret_cast<const char*>(dxbc.data()), dxbc.size());
        dxvk::DxbcModule shader(reader);
        dxvk::DxbcModuleInfo info{};
        info.spirvMinor = compat11 ? 4u : 5u;
        info.mixedWeightDots = use_mixed;
        auto result = shader.compile(info, "CS");
        if (shader.icbInfo().size || result.dwords() < 5 ||
            result.data()[1] != (compat11 ? 0x10400u : 0x10500u)) {
            LSFG4_LOGW("Unexpected DXBC conversion for LSFG4 pass %d", resource_id);
            return false;
        }

        out.spirv.assign(result.data(), result.data() + result.dwords());
        for (size_t i = 5; i < out.spirv.size();) {
            const uint32_t op = out.spirv[i] & 0xffffu;
            const uint32_t n = out.spirv[i] >> 16;
            if (!n || n > out.spirv.size() - i) return false;

            if (op == 71u /* OpDecorate */ && n == 4u && out.spirv[i + 2] == 33u /* Binding */) {
                uint32_t& b = out.spirv[i + 3];
                if (b == 800u) {
                    b = 0u;
                } else if (b >= 816u && b <= 817u) {
                    b = b - 816u + 1u;
                } else if (b >= 832u && b < 845u) {
                    b = b - 832u + 3u;
                } else if (b >= 1088u && b < 1096u) {
                    b = b - 1088u + 16u;
                } else {
                    LSFG4_LOGW("Unsupported binding %u in LSFG4 pass %d", b, resource_id);
                    return false;
                }
                out.bindings.push_back(b);
            }
            if (op == 16u /* OpExecutionMode */ && n == 6u &&
                out.spirv[i + 2] == 17u /* LocalSize */) {
                out.x = out.spirv[i + 3];
                out.y = out.spirv[i + 4];
                out.z = out.spirv[i + 5];
            }
            i += n;
        }
        return out.x > 0 && out.y > 0 && out.z > 0 && !out.bindings.empty();
    } catch (...) {
        LSFG4_LOGW("Exception compiling LSFG4 pass %d", resource_id);
        return false;
    }
}

} // namespace lsfg4
