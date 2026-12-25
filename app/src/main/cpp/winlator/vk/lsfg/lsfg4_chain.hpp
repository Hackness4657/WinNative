// SPDX-FileCopyrightText: Copyright 2026 AreChen / LSFG4-VK
// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include "lsfg4_graph.hpp"
#include "lsfg4_model.h"
#include "lsfg_common.hpp"

#include <array>
#include <cstdint>
#include <string>
#include <vector>

namespace lsfg4 {

struct KernelPipeline {
    std::vector<uint32_t> slots;
    VkDescriptorSetLayout descriptors{VK_NULL_HANDLE};
    VkPipelineLayout layout{VK_NULL_HANDLE};
    VkPipeline pipeline{VK_NULL_HANDLE};
};

class Lsfg4Shaders {
public:
    Lsfg4Shaders(VkDevice device, VkPhysicalDevice physical_device, const char* cache_path,
                 bool prefer_fp16);
    ~Lsfg4Shaders();

    Lsfg4Shaders(const Lsfg4Shaders&) = delete;
    Lsfg4Shaders& operator=(const Lsfg4Shaders&) = delete;

    [[nodiscard]] bool IsValid() const { return valid; }
    [[nodiscard]] bool IsMixedFp16() const { return mixed_fp16; }
    [[nodiscard]] bool UsesTiledPyramid() const { return tiled_pyramid; }
    [[nodiscard]] bool HasEdgeGuard() const { return has_edge_guard; }
    [[nodiscard]] bool HasShield() const { return has_shield; }

    [[nodiscard]] const KernelPipeline& KernelFor(int resource_id) const {
        if (resource_id == kEdgeKernelId) {
            return edge_kernel;
        }
        if (resource_id == kShieldKernelId) {
            return shield_kernel;
        }
        return kernels.at(static_cast<size_t>(resource_id - static_cast<int>(LSFG4_SHADER_FIRST)));
    }

    [[nodiscard]] const VkPhysicalDeviceProperties& Properties() const { return props; }
    [[nodiscard]] const VkPhysicalDeviceMemoryProperties& MemoryProperties() const {
        return mem_props;
    }

    static bool DeviceSupportsLsfg4(VkPhysicalDevice physical_device, bool* out_supports_fp16);

private:
    bool BuildKernelFromSpirv(const uint32_t* code, size_t code_bytes,
                              std::vector<uint32_t> slots, VkPipelineCache cache,
                              KernelPipeline& out) const;
    void DestroyKernel(KernelPipeline& kp) const;

    VkDevice owner{VK_NULL_HANDLE};
    VkPipelineCache pipeline_cache{VK_NULL_HANDLE};
    VkPhysicalDeviceProperties props{};
    VkPhysicalDeviceMemoryProperties mem_props{};
    std::array<KernelPipeline, LSFG4_SHADER_COUNT> kernels{};
    KernelPipeline edge_kernel{};
    KernelPipeline shield_kernel{};
    bool mixed_fp16{false};
    bool tiled_pyramid{false};
    bool has_edge_guard{false};
    bool has_shield{false};
    bool valid{false};
};

class Lsfg4Chain {
public:
    Lsfg4Chain(const lsfg::Device& device, VkPhysicalDevice physical_device,
               const Lsfg4Shaders& shaders, VkExtent2D extent, VkFormat format, float flow_scale);
    ~Lsfg4Chain();

    Lsfg4Chain(const Lsfg4Chain&) = delete;
    Lsfg4Chain& operator=(const Lsfg4Chain&) = delete;

    void DispatchShared(VkCommandBuffer cmdbuf, uint64_t frame_count, uint32_t generations);

    void SetTarget(const lsfg::Device& device, size_t generation_count, size_t generation,
                   uint32_t target, VkImageView view);

    void DispatchGeneration(VkCommandBuffer cmdbuf, uint64_t frame_count, size_t generation_count,
                            size_t generation, uint32_t target, VkImage image, VkExtent2D extent);

    void ForgetTargets();

    void ResetHistory() { history_seeded = false; }

    [[nodiscard]] lsfg::LsfgImage& Input(uint64_t frame_count) {
        return frames[frame_count % frames.size()];
    }

    [[nodiscard]] bool Valid() const { return valid; }

private:
    struct Texture {
        VkImage image{VK_NULL_HANDLE};
        VkImageView view{VK_NULL_HANDLE};
    };

    struct Draw {
        int id{0};
        Extent groups{};
        VkDescriptorSet set{VK_NULL_HANDLE};
        bool sync_before{true};
    };

    struct SynthTarget {
        VkImageView view{VK_NULL_HANDLE};
        std::array<VkDescriptorSet, 2> sets{VK_NULL_HANDLE, VK_NULL_HANDLE};
        std::array<VkDescriptorSet, 2> edge_sets{VK_NULL_HANDLE, VK_NULL_HANDLE};
    };

    bool AllocateMemory(VkMemoryRequirements req, VkMemoryPropertyFlags flags,
                        VkDeviceMemory& out_mem) const;
    uint32_t FindMemoryType(uint32_t type_bits, VkMemoryPropertyFlags flags) const;
    bool CreateView(VkImage image, VkFormat format, VkImageView& out_view) const;
    bool BuildInternalImages(VkPhysicalDevice physical_device);
    bool BuildParamsAndSamplers();
    bool BindPass(const Pass& p, int bank, int param_index, VkImageView output_view,
                  VkDescriptorSet& out_set);
    void UpdatePassDescriptors(const Pass& p, int bank, int param_index, VkImageView output_view,
                               VkDescriptorSet set) const;
    void ResetInternalImages(VkCommandBuffer cmdbuf) const;
    static void SyncCompute(VkCommandBuffer cmdbuf);
    static int ParamIndexForSlot(size_t generation_count, size_t generation);

    VkDevice owner{VK_NULL_HANDLE};
    const Lsfg4Shaders* shaders{nullptr};
    VkFormat output_format{VK_FORMAT_UNDEFINED};
    Plan graph;

    lsfg::LsfgImagePair frames;
    std::vector<Texture> images;
    std::vector<VkDeviceMemory> image_slabs;
    VkDeviceSize total_slab_bytes{0};
    int zero_idx{0};
    int discard_idx[4]{0, 0, 0, 0};

    VkBuffer constants{VK_NULL_HANDLE};
    VkDeviceMemory constants_mem{VK_NULL_HANDLE};
    VkDeviceSize param_stride{0};
    VkSampler samplers[2]{VK_NULL_HANDLE, VK_NULL_HANDLE};
    VkDescriptorPool pool{VK_NULL_HANDLE};

    std::array<std::vector<Draw>, 2> work;
    std::array<Pass, 2> synth_pass;
    std::array<Pass, 2> edge_pass;
    std::array<std::array<SynthTarget, lsfg::LSFG_MAX_TARGETS>, lsfg::LSFG_GENERATION_SLOTS>
        synth_targets{};

    bool edge_enabled{false};
    bool shared_synced{false};
    bool history_seeded{false};
    bool valid{false};
};

} // namespace lsfg4
