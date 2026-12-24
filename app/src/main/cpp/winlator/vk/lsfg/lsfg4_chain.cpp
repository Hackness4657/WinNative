// SPDX-FileCopyrightText: Copyright 2026 AreChen / LSFG4-VK
// SPDX-License-Identifier: GPL-3.0-only
#include "lsfg4_chain.hpp"

#include <android/log.h>
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <fstream>

#define LSFG4_LOG_TAG "Lsfg4Chain"
#define LSFG4_LOGI(...) __android_log_print(ANDROID_LOG_INFO, LSFG4_LOG_TAG, __VA_ARGS__)
#define LSFG4_LOGW(...) __android_log_print(ANDROID_LOG_WARN, LSFG4_LOG_TAG, __VA_ARGS__)

namespace lsfg4 {

namespace {

constexpr VkImageSubresourceRange RGBA_RANGE{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

struct ParamsUbo {
    uint32_t originX;
    uint32_t originY;
    uint32_t alpha;
    uint32_t hdr;
    float ratio;
    float time;
    uint32_t padding[2];
};
static_assert(sizeof(ParamsUbo) == 32, "LSFG 4.0 Params UBO must be 32 bytes");

VkFormat NativeFormat(Format f) {
    switch (f) {
        case Format::rg16: return VK_FORMAT_R16G16_SFLOAT;
        case Format::r16:  return VK_FORMAT_R16_SFLOAT;
        case Format::r8:   return VK_FORMAT_R8_UNORM;
        default:           return VK_FORMAT_R8G8B8A8_UNORM;
    }
}

VkDescriptorType DescriptorTypeForSlot(uint32_t slot) {
    if (slot == 0u) return VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    if (slot <= 2u) return VK_DESCRIPTOR_TYPE_SAMPLER;
    return slot < 16u ? VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE : VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
}

std::string MakePipelineCachePath(const char* cache_path, const VkPhysicalDeviceProperties& props,
                                  bool mixed_fp16) {
    if (!cache_path || !*cache_path) return {};
    char suffix[96];
    std::snprintf(suffix, sizeof(suffix), ".vkpipe.%04x_%04x_%u_%s.bin",
                  static_cast<unsigned>(props.vendorID),
                  static_cast<unsigned>(props.deviceID),
                  static_cast<unsigned>(props.driverVersion),
                  mixed_fp16 ? "fp16" : "fp32");
    return std::string(cache_path) + suffix;
}

std::vector<uint8_t> ReadBinaryFile(const std::string& path) {
    if (path.empty()) return {};
    std::ifstream f(path, std::ios::binary | std::ios::ate);
    if (!f) return {};
    const std::streamoff sz = f.tellg();
    if (sz <= 0 || sz > 32 * 1024 * 1024) return {};
    std::vector<uint8_t> buf(static_cast<size_t>(sz));
    f.seekg(0, std::ios::beg);
    if (!f.read(reinterpret_cast<char*>(buf.data()), sz)) return {};
    return buf;
}

void WriteBinaryFileAtomic(const std::string& path, const std::vector<uint8_t>& data) {
    if (path.empty() || data.empty()) return;
    const std::string tmp = path + ".tmp";
    {
        std::ofstream f(tmp, std::ios::binary | std::ios::trunc);
        if (!f) return;
        f.write(reinterpret_cast<const char*>(data.data()),
                static_cast<std::streamsize>(data.size()));
        f.flush();
        if (!f.good()) {
            std::remove(tmp.c_str());
            return;
        }
    }
    if (std::rename(tmp.c_str(), path.c_str()) != 0) {
        std::remove(tmp.c_str());
    }
}

VkImageMemoryBarrier MakeBarrier(VkImage image, VkAccessFlags src_access, VkAccessFlags dst_access,
                                 VkImageLayout old_layout, VkImageLayout new_layout) {
    VkImageMemoryBarrier b{};
    b.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    b.srcAccessMask = src_access;
    b.dstAccessMask = dst_access;
    b.oldLayout = old_layout;
    b.newLayout = new_layout;
    b.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.image = image;
    b.subresourceRange = RGBA_RANGE;
    return b;
}

} // namespace

// ============================================================================
// Lsfg4Shaders
// ============================================================================

bool Lsfg4Shaders::DeviceSupportsLsfg4(VkPhysicalDevice physical_device, bool* out_supports_fp16) {
    if (out_supports_fp16) *out_supports_fp16 = false;
    if (!physical_device || !vkd.GetPhysicalDeviceProperties || !vkd.GetPhysicalDeviceFeatures2) {
        return false;
    }

    VkPhysicalDeviceProperties props{};
    vkd.GetPhysicalDeviceProperties(physical_device, &props);
    if (props.apiVersion < VK_API_VERSION_1_1) {
        LSFG4_LOGW("LSFG 4.0 requires Vulkan 1.1+ (device reports %u.%u)",
                   VK_API_VERSION_MAJOR(props.apiVersion),
                   VK_API_VERSION_MINOR(props.apiVersion));
        return false;
    }

    if (props.apiVersion < VK_API_VERSION_1_2) {
        uint32_t ext_count = 0;
        if (!vkd.EnumerateDeviceExtensionProperties ||
            vkd.EnumerateDeviceExtensionProperties(physical_device, nullptr, &ext_count, nullptr) !=
                VK_SUCCESS) {
            return false;
        }
        std::vector<VkExtensionProperties> exts(ext_count);
        if (vkd.EnumerateDeviceExtensionProperties(physical_device, nullptr, &ext_count,
                                                   exts.data()) != VK_SUCCESS) {
            return false;
        }
        static const char* const kRequired11[] = {
            VK_KHR_SHADER_FLOAT_CONTROLS_EXTENSION_NAME,
            VK_KHR_SPIRV_1_4_EXTENSION_NAME,
            VK_KHR_VULKAN_MEMORY_MODEL_EXTENSION_NAME,
        };
        for (const char* name : kRequired11) {
            bool found = false;
            for (const auto& e : exts) {
                if (std::strcmp(e.extensionName, name) == 0) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                LSFG4_LOGW("LSFG 4.0 on Vulkan 1.1 missing required extension %s", name);
                return false;
            }
        }
    }

    VkPhysicalDeviceShaderFloat16Int8Features f16{};
    f16.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES;

    VkPhysicalDeviceVulkanMemoryModelFeatures mem_model{};
    mem_model.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_MEMORY_MODEL_FEATURES;
    mem_model.pNext = &f16;

    VkPhysicalDeviceFeatures2 feat2{};
    feat2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
    feat2.pNext = &mem_model;
    vkd.GetPhysicalDeviceFeatures2(physical_device, &feat2);

    if (!mem_model.vulkanMemoryModel ||
        !feat2.features.robustBufferAccess ||
        !feat2.features.shaderStorageImageExtendedFormats ||
        !feat2.features.shaderStorageImageWriteWithoutFormat) {
        LSFG4_LOGW("LSFG 4.0 missing required Vulkan features (vmm=%u rba=%u extFmt=%u writeNoFmt=%u)",
                   mem_model.vulkanMemoryModel, feat2.features.robustBufferAccess,
                   feat2.features.shaderStorageImageExtendedFormats,
                   feat2.features.shaderStorageImageWriteWithoutFormat);
        return false;
    }

    if (out_supports_fp16) {
        *out_supports_fp16 =
            (props.apiVersion >= VK_API_VERSION_1_2) && (f16.shaderFloat16 == VK_TRUE);
    }
    return true;
}

Lsfg4Shaders::Lsfg4Shaders(VkDevice device, VkPhysicalDevice physical_device,
                           const char* cache_path, bool prefer_fp16)
    : owner(device) {
    if (owner == VK_NULL_HANDLE || physical_device == VK_NULL_HANDLE || !cache_path ||
        !*cache_path) {
        return;
    }
    if (!vkd.CreateComputePipelines || !vkd.CmdClearColorImage || !vkd.CmdDispatch) {
        LSFG4_LOGW("LSFG 4.0 missing required VkDispatch entry points");
        return;
    }

    bool supports_fp16 = false;
    if (!DeviceSupportsLsfg4(physical_device, &supports_fp16)) {
        return;
    }

    vkd.GetPhysicalDeviceProperties(physical_device, &props);
    vkd.GetPhysicalDeviceMemoryProperties(physical_device, &mem_props);

    const bool compat11 = (props.apiVersion < VK_API_VERSION_1_2);
    mixed_fp16 = prefer_fp16 && supports_fp16 && !compat11;

    ModelData model;
    if (!LoadModelFromCache(cache_path, model)) {
        LSFG4_LOGW("Failed to load LSFG 4.0 model cache from %s", cache_path);
        return;
    }

    // Load persisted Vulkan pipeline cache when available to eliminate cold compile stalls.
    const std::string pipe_cache_path = MakePipelineCachePath(cache_path, props, mixed_fp16);
    std::vector<uint8_t> initial_cache = ReadBinaryFile(pipe_cache_path);
    if (vkd.CreatePipelineCache) {
        VkPipelineCacheCreateInfo pcci{};
        pcci.sType = VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO;
        pcci.initialDataSize = initial_cache.size();
        pcci.pInitialData = initial_cache.empty() ? nullptr : initial_cache.data();
        if (vkd.CreatePipelineCache(owner, &pcci, nullptr, &pipeline_cache) != VK_SUCCESS) {
            pipeline_cache = VK_NULL_HANDLE;
        }
    }

    const VkPhysicalDeviceLimits& limits = props.limits;
    for (uint32_t idx = 0; idx < LSFG4_SHADER_COUNT; ++idx) {
        const int res_id = static_cast<int>(LSFG4_SHADER_FIRST + idx);
        CompiledShader compiled;
        if (!CompileShader(model.programs[idx], res_id, compat11, mixed_fp16, compiled)) {
            LSFG4_LOGW("LSFG 4.0 DXBC->SPIR-V compilation failed for pass %d", res_id);
            return;
        }

        if (compiled.x * compiled.y * compiled.z > limits.maxComputeWorkGroupInvocations ||
            compiled.x > limits.maxComputeWorkGroupSize[0] ||
            compiled.y > limits.maxComputeWorkGroupSize[1]) {
            LSFG4_LOGW("LSFG 4.0 pass %d workgroup %ux%ux%u exceeds GPU limits",
                       res_id, compiled.x, compiled.y, compiled.z);
            return;
        }

        const uint32_t storage_count = static_cast<uint32_t>(std::count_if(
            compiled.bindings.begin(), compiled.bindings.end(),
            [](uint32_t b) { return b >= 16u; }));
        if (storage_count > limits.maxPerStageDescriptorStorageImages ||
            storage_count > limits.maxDescriptorSetStorageImages) {
            LSFG4_LOGW("LSFG 4.0 pass %d needs %u storage images (limit %u)",
                       res_id, storage_count, limits.maxPerStageDescriptorStorageImages);
            return;
        }

        KernelPipeline& kp = kernels[idx];
        kp.slots = std::move(compiled.bindings);

        std::vector<VkDescriptorSetLayoutBinding> bindings;
        bindings.reserve(kp.slots.size());
        for (uint32_t slot : kp.slots) {
            VkDescriptorSetLayoutBinding b{};
            b.binding = slot;
            b.descriptorType = DescriptorTypeForSlot(slot);
            b.descriptorCount = 1;
            b.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
            bindings.push_back(b);
        }

        VkDescriptorSetLayoutCreateInfo dci{};
        dci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        dci.bindingCount = static_cast<uint32_t>(bindings.size());
        dci.pBindings = bindings.data();
        if (vkd.CreateDescriptorSetLayout(owner, &dci, nullptr, &kp.descriptors) != VK_SUCCESS) {
            LSFG4_LOGW("vkCreateDescriptorSetLayout failed for LSFG 4.0 pass %d", res_id);
            return;
        }

        VkPipelineLayoutCreateInfo lci{};
        lci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        lci.setLayoutCount = 1;
        lci.pSetLayouts = &kp.descriptors;
        if (vkd.CreatePipelineLayout(owner, &lci, nullptr, &kp.layout) != VK_SUCCESS) {
            LSFG4_LOGW("vkCreatePipelineLayout failed for LSFG 4.0 pass %d", res_id);
            return;
        }

        VkShaderModuleCreateInfo smci{};
        smci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        smci.codeSize = compiled.spirv.size() * sizeof(uint32_t);
        smci.pCode = compiled.spirv.data();
        VkShaderModule mod = VK_NULL_HANDLE;
        if (vkd.CreateShaderModule(owner, &smci, nullptr, &mod) != VK_SUCCESS) {
            LSFG4_LOGW("vkCreateShaderModule failed for LSFG 4.0 pass %d", res_id);
            return;
        }

        VkComputePipelineCreateInfo cpci{};
        cpci.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        cpci.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        cpci.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        cpci.stage.module = mod;
        cpci.stage.pName = "main";
        cpci.layout = kp.layout;
        const VkResult pres = vkd.CreateComputePipelines(owner, pipeline_cache, 1, &cpci, nullptr,
                                                         &kp.pipeline);
        vkd.DestroyShaderModule(owner, mod, nullptr);
        if (pres != VK_SUCCESS) {
            LSFG4_LOGW("vkCreateComputePipelines failed (%d) for LSFG 4.0 pass %d",
                       static_cast<int>(pres), res_id);
            return;
        }
    }

    // Persist updated Vulkan pipeline cache back to disk for fast subsequent startups.
    if (pipeline_cache != VK_NULL_HANDLE && vkd.GetPipelineCacheData && !pipe_cache_path.empty()) {
        size_t cache_size = 0;
        if (vkd.GetPipelineCacheData(owner, pipeline_cache, &cache_size, nullptr) == VK_SUCCESS &&
            cache_size > 0 && cache_size <= 32 * 1024 * 1024) {
            std::vector<uint8_t> out_cache(cache_size);
            if (vkd.GetPipelineCacheData(owner, pipeline_cache, &cache_size, out_cache.data()) ==
                VK_SUCCESS) {
                out_cache.resize(cache_size);
                WriteBinaryFileAtomic(pipe_cache_path, out_cache);
            }
        }
    }

    valid = true;
    LSFG4_LOGI("LSFG 4.0 pipelines ready (32 passes, %s, Vulkan %u.%u, cache=%s)",
               mixed_fp16 ? "Mixed FP16" : "FP32",
               VK_API_VERSION_MAJOR(props.apiVersion),
               VK_API_VERSION_MINOR(props.apiVersion),
               initial_cache.empty() ? "cold" : "warm");
}

Lsfg4Shaders::~Lsfg4Shaders() {
    if (owner == VK_NULL_HANDLE) return;
    for (auto& kp : kernels) {
        if (kp.pipeline != VK_NULL_HANDLE) {
            vkd.DestroyPipeline(owner, kp.pipeline, nullptr);
        }
        if (kp.layout != VK_NULL_HANDLE) {
            vkd.DestroyPipelineLayout(owner, kp.layout, nullptr);
        }
        if (kp.descriptors != VK_NULL_HANDLE) {
            vkd.DestroyDescriptorSetLayout(owner, kp.descriptors, nullptr);
        }
    }
    if (pipeline_cache != VK_NULL_HANDLE && vkd.DestroyPipelineCache) {
        vkd.DestroyPipelineCache(owner, pipeline_cache, nullptr);
    }
}

// ============================================================================
// Lsfg4Chain
// ============================================================================

Lsfg4Chain::Lsfg4Chain(const lsfg::Device& device, VkPhysicalDevice physical_device,
                       const Lsfg4Shaders& shaders_, VkExtent2D extent, VkFormat format,
                       float flow_scale)
    : owner(device.Handle()),
      shaders(&shaders_),
      graph({static_cast<int>(extent.width), static_cast<int>(extent.height)}, flow_scale, true) {
    if (owner == VK_NULL_HANDLE || physical_device == VK_NULL_HANDLE || !shaders->IsValid() ||
        !graph.valid) {
        return;
    }

    for (auto& image : frames) {
        image = lsfg::LsfgImage(device, extent, format);
        if (!image.Valid()) return;
    }

    if (!BuildInternalImages(physical_device)) return;
    if (!BuildParamsAndSamplers()) return;

    graph.build(0);
    const uint32_t synth_sets =
        static_cast<uint32_t>(lsfg::LSFG_GENERATION_SLOTS * lsfg::LSFG_MAX_TARGETS * 2);
    const uint32_t work_sets = static_cast<uint32_t>(graph.synthBegin * 2);
    const uint32_t total_sets = work_sets + synth_sets + 8u;

    VkDescriptorPoolSize pool_sizes[4] = {
        {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, total_sets},
        {VK_DESCRIPTOR_TYPE_SAMPLER, total_sets * 2u},
        {VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, total_sets * 13u},
        {VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, total_sets * 8u},
    };
    VkDescriptorPoolCreateInfo pci{};
    pci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    pci.maxSets = total_sets;
    pci.poolSizeCount = 4;
    pci.pPoolSizes = pool_sizes;
    if (vkd.CreateDescriptorPool(owner, &pci, nullptr, &pool) != VK_SUCCESS) {
        LSFG4_LOGW("vkCreateDescriptorPool failed for LSFG 4.0 chain");
        return;
    }

    // Build shared work passes for both history banks (0 and 1).
    for (int bank = 0; bank < 2; ++bank) {
        graph.build(bank);
        work[static_cast<size_t>(bank)].reserve(graph.synthBegin);
        for (size_t z = 0; z < graph.synthBegin; ++z) {
            VkDescriptorSet set = VK_NULL_HANDLE;
            if (!BindPass(graph.steps[z], bank, 0, VK_NULL_HANDLE, set)) return;
            work[static_cast<size_t>(bank)].push_back(
                {graph.steps[z].id, graph.steps[z].groups, set});
        }
        synth_pass[static_cast<size_t>(bank)] = graph.steps.back();
    }

    // Pre-allocate descriptor sets for final synthesis pass 404 across all (slot, target, bank).
    const KernelPipeline& synth_kp = shaders->KernelFor(404);
    for (size_t slot = 0; slot < lsfg::LSFG_GENERATION_SLOTS; ++slot) {
        for (size_t t = 0; t < lsfg::LSFG_MAX_TARGETS; ++t) {
            for (int bank = 0; bank < 2; ++bank) {
                VkDescriptorSetAllocateInfo ai{};
                ai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
                ai.descriptorPool = pool;
                ai.descriptorSetCount = 1;
                ai.pSetLayouts = &synth_kp.descriptors;
                if (vkd.AllocateDescriptorSets(
                        owner, &ai, &synth_targets[slot][t].sets[static_cast<size_t>(bank)]) !=
                    VK_SUCCESS) {
                    LSFG4_LOGW("Failed allocating LSFG 4.0 synth descriptor set");
                    return;
                }
            }
        }
    }

    valid = true;
    LSFG4_LOGI("LSFG 4.0 chain ready: %ux%u flow=%dx%d levels=%d (%zu internal textures)",
               extent.width, extent.height, graph.flow.w, graph.flow.h, graph.levels,
               images.size());
}

Lsfg4Chain::~Lsfg4Chain() {
    if (owner == VK_NULL_HANDLE) return;
    if (pool != VK_NULL_HANDLE) {
        vkd.DestroyDescriptorPool(owner, pool, nullptr);
    }
    for (int i = 0; i < 2; ++i) {
        if (samplers[i] != VK_NULL_HANDLE) {
            vkd.DestroySampler(owner, samplers[i], nullptr);
        }
    }
    if (constants != VK_NULL_HANDLE) {
        vkd.DestroyBuffer(owner, constants, nullptr);
    }
    if (constants_mem != VK_NULL_HANDLE) {
        vkd.FreeMemory(owner, constants_mem, nullptr);
    }
    for (auto& t : images) {
        if (t.view != VK_NULL_HANDLE) vkd.DestroyImageView(owner, t.view, nullptr);
        if (t.image != VK_NULL_HANDLE) vkd.DestroyImage(owner, t.image, nullptr);
        if (t.memory != VK_NULL_HANDLE) vkd.FreeMemory(owner, t.memory, nullptr);
    }
}

bool Lsfg4Chain::AllocateMemory(VkMemoryRequirements req, VkMemoryPropertyFlags flags,
                                VkDeviceMemory& out_mem) const {
    const auto& heaps = shaders->MemoryProperties();
    for (uint32_t i = 0; i < heaps.memoryTypeCount; ++i) {
        if (!(req.memoryTypeBits & (1u << i))) continue;
        if ((heaps.memoryTypes[i].propertyFlags & flags) != flags) continue;
        VkMemoryAllocateInfo ai{};
        ai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        ai.allocationSize = req.size;
        ai.memoryTypeIndex = i;
        if (vkd.AllocateMemory(owner, &ai, nullptr, &out_mem) == VK_SUCCESS) {
            return true;
        }
    }
    return false;
}

bool Lsfg4Chain::CreateView(VkImage image, VkFormat format, VkImageView& out_view) const {
    VkImageViewCreateInfo ci{};
    ci.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    ci.image = image;
    ci.viewType = VK_IMAGE_VIEW_TYPE_2D;
    ci.format = format;
    ci.subresourceRange = RGBA_RANGE;
    return vkd.CreateImageView(owner, &ci, nullptr, &out_view) == VK_SUCCESS;
}

bool Lsfg4Chain::BuildInternalImages(VkPhysicalDevice physical_device) {
    zero_idx = graph.image({1, 1});
    for (int i = 0; i < 4; ++i) {
        discard_idx[i] = graph.image({64, 64});
    }

    images.resize(graph.images.size());
    for (size_t i = 0; i < images.size(); ++i) {
        const auto& desc = graph.images[i];
        const VkFormat fmt = NativeFormat(desc.format);

        VkFormatProperties fmt_props{};
        vkd.GetPhysicalDeviceFormatProperties(physical_device, fmt, &fmt_props);
        const VkFormatFeatureFlags needed =
            VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT |
            VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT;
        if ((fmt_props.optimalTilingFeatures & needed) != needed) {
            LSFG4_LOGW("LSFG 4.0 internal format %d unsupported on this GPU", static_cast<int>(fmt));
            return false;
        }

        VkImageCreateInfo ci{};
        ci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        ci.imageType = VK_IMAGE_TYPE_2D;
        ci.format = fmt;
        ci.extent = {static_cast<uint32_t>(desc.size.w), static_cast<uint32_t>(desc.size.h), 1};
        ci.mipLevels = 1;
        ci.arrayLayers = 1;
        ci.samples = VK_SAMPLE_COUNT_1_BIT;
        ci.tiling = VK_IMAGE_TILING_OPTIMAL;
        ci.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT |
                   VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        ci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        ci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

        Texture& tex = images[i];
        if (vkd.CreateImage(owner, &ci, nullptr, &tex.image) != VK_SUCCESS) return false;
        VkMemoryRequirements req{};
        vkd.GetImageMemoryRequirements(owner, tex.image, &req);
        if (!AllocateMemory(req, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, tex.memory)) return false;
        if (vkd.BindImageMemory(owner, tex.image, tex.memory, 0) != VK_SUCCESS) return false;
        if (!CreateView(tex.image, fmt, tex.view)) return false;
    }
    return true;
}

bool Lsfg4Chain::BuildParamsAndSamplers() {
    const VkDeviceSize align = shaders->Properties().limits.minUniformBufferOffsetAlignment;
    param_stride = std::max<VkDeviceSize>(sizeof(ParamsUbo), align > 0 ? align : 1);

    VkBufferCreateInfo bi{};
    bi.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bi.size = param_stride * 6;
    bi.usage = VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
    bi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (vkd.CreateBuffer(owner, &bi, nullptr, &constants) != VK_SUCCESS) return false;

    VkMemoryRequirements req{};
    vkd.GetBufferMemoryRequirements(owner, constants, &req);
    if (!AllocateMemory(req,
                        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                        constants_mem)) {
        return false;
    }
    if (vkd.BindBufferMemory(owner, constants, constants_mem, 0) != VK_SUCCESS) return false;

    void* mapped = nullptr;
    if (vkd.MapMemory(owner, constants_mem, 0, bi.size, 0, &mapped) != VK_SUCCESS) return false;
    static const float kTimes[6] = {0.0f, 0.5f, 1.0f / 3.0f, 2.0f / 3.0f, 0.25f, 0.75f};
    for (uint32_t i = 0; i < 6; ++i) {
        ParamsUbo p{};
        p.originX = 0;
        p.originY = 0;
        p.alpha = 0;
        p.hdr = 0;
        p.ratio = 1.0f / graph.scale;
        p.time = kTimes[i];
        std::memcpy(static_cast<uint8_t*>(mapped) + static_cast<size_t>(i * param_stride),
                    &p, sizeof(p));
    }
    vkd.UnmapMemory(owner, constants_mem);

    for (int i = 0; i < 2; ++i) {
        VkSamplerCreateInfo si{};
        si.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
        si.magFilter = VK_FILTER_LINEAR;
        si.minFilter = VK_FILTER_LINEAR;
        si.mipmapMode = VK_SAMPLER_MIPMAP_MODE_LINEAR;
        si.addressModeU = si.addressModeV = si.addressModeW =
            i ? VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_BORDER;
        si.maxLod = VK_LOD_CLAMP_NONE;
        if (vkd.CreateSampler(owner, &si, nullptr, &samplers[i]) != VK_SUCCESS) return false;
    }
    return true;
}

bool Lsfg4Chain::BindPass(const Pass& p, int bank, int param_index, VkImageView output_view,
                          VkDescriptorSet& out_set) {
    const KernelPipeline& kp = shaders->KernelFor(p.id);
    VkDescriptorSetAllocateInfo ai{};
    ai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    ai.descriptorPool = pool;
    ai.descriptorSetCount = 1;
    ai.pSetLayouts = &kp.descriptors;
    if (vkd.AllocateDescriptorSets(owner, &ai, &out_set) != VK_SUCCESS) return false;

    UpdatePassDescriptors(p, bank, param_index, output_view, out_set);
    return true;
}

void Lsfg4Chain::UpdatePassDescriptors(const Pass& p, int bank, int param_index,
                                       VkImageView output_view, VkDescriptorSet set) const {
    const KernelPipeline& kp = shaders->KernelFor(p.id);
    VkDescriptorBufferInfo bi{constants, static_cast<VkDeviceSize>(param_index) * param_stride,
                              sizeof(ParamsUbo)};
    VkDescriptorImageInfo ii[24]{};
    VkWriteDescriptorSet writes[24]{};
    uint32_t count = 0;

    for (uint32_t b : kp.slots) {
        if (b >= 24u || count >= 24u) continue;
        VkWriteDescriptorSet& w = writes[count++];
        w.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        w.dstSet = set;
        w.dstBinding = b;
        w.descriptorCount = 1;
        w.descriptorType = DescriptorTypeForSlot(b);
        if (b == 0u) {
            w.pBufferInfo = &bi;
            continue;
        }
        w.pImageInfo = &ii[b];
        if (b < 3u) {
            ii[b].sampler = samplers[b - 1u];
            continue;
        }
        const bool is_out = (b >= 16u);
        const size_t slot = static_cast<size_t>(b - (is_out ? 16u : 3u));
        const Ids& ids = is_out ? p.out : p.in;
        const int idx = (slot < ids.size())
                            ? ids[slot]
                            : (is_out ? discard_idx[slot % 4u] : zero_idx);
        ii[b].imageLayout = VK_IMAGE_LAYOUT_GENERAL;
        if (idx == Plan::source) {
            ii[b].imageView = frames[static_cast<size_t>(bank)].View();
        } else if (idx == Plan::output) {
            ii[b].imageView = output_view;
        } else {
            ii[b].imageView = images.at(static_cast<size_t>(idx)).view;
        }
    }

    if (count > 0) {
        vkd.UpdateDescriptorSets(owner, count, writes, 0, nullptr);
    }
}

void Lsfg4Chain::SyncCompute(VkCommandBuffer cmdbuf) {
    VkMemoryBarrier bar{};
    bar.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    bar.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    bar.dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT;
    vkd.CmdPipelineBarrier(cmdbuf, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 1, &bar, 0, nullptr, 0,
                           nullptr);
}

void Lsfg4Chain::ResetInternalImages(VkCommandBuffer cmdbuf) const {
    std::vector<VkImageMemoryBarrier> bars(images.size());
    for (size_t i = 0; i < images.size(); ++i) {
        bars[i] = MakeBarrier(images[i].image, 0, VK_ACCESS_TRANSFER_WRITE_BIT,
                              VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
    }
    vkd.CmdPipelineBarrier(cmdbuf, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                           VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr,
                           static_cast<uint32_t>(bars.size()), bars.data());

    VkClearColorValue black{};
    for (const auto& tex : images) {
        vkd.CmdClearColorImage(cmdbuf, tex.image, VK_IMAGE_LAYOUT_GENERAL, &black, 1, &RGBA_RANGE);
    }

    VkMemoryBarrier bar{};
    bar.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    bar.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    bar.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
    vkd.CmdPipelineBarrier(cmdbuf, VK_PIPELINE_STAGE_TRANSFER_BIT,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 1, &bar, 0, nullptr, 0,
                           nullptr);
}

int Lsfg4Chain::ParamIndexForSlot(size_t generation_count, size_t generation) {
    // times[] = {0.f, 0.5f, 1/3, 2/3, 0.25f, 0.75f}
    if (generation_count == 1) return 1; // 2x -> 0.5
    if (generation_count == 2) return generation == 0 ? 2 : 3; // 3x -> 1/3, 2/3
    // 4x -> 0.25, 0.5, 0.75
    if (generation == 0) return 4;
    if (generation == 1) return 1;
    return 5;
}

void Lsfg4Chain::DispatchShared(VkCommandBuffer cmdbuf, uint64_t frame_count,
                                uint32_t generations) {
    if (!valid) return;
    const size_t bank = static_cast<size_t>(frame_count & 1ull);
    const bool first = !history_seeded;
    if (first) {
        ResetInternalImages(cmdbuf);
        history_seeded = true;
    }

    const size_t limit = (first || generations == 0u) ? graph.prepareEnd : graph.synthBegin;
    const auto& passes = work[bank];
    for (size_t i = 0; i < limit && i < passes.size(); ++i) {
        SyncCompute(cmdbuf);
        const Draw& d = passes[i];
        const KernelPipeline& kp = shaders->KernelFor(d.id);
        vkd.CmdBindPipeline(cmdbuf, VK_PIPELINE_BIND_POINT_COMPUTE, kp.pipeline);
        vkd.CmdBindDescriptorSets(cmdbuf, VK_PIPELINE_BIND_POINT_COMPUTE, kp.layout, 0, 1, &d.set,
                                  0, nullptr);
        vkd.CmdDispatch(cmdbuf, static_cast<uint32_t>(d.groups.w),
                        static_cast<uint32_t>(d.groups.h), 1u);
    }
}

void Lsfg4Chain::SetTarget(const lsfg::Device& device, size_t generation_count, size_t generation,
                           uint32_t target, VkImageView view) {
    (void)device;
    if (!valid || target >= lsfg::LSFG_MAX_TARGETS || view == VK_NULL_HANDLE) return;
    const size_t slot = lsfg::LsfgGenerationSlot(generation_count, generation);
    if (slot >= lsfg::LSFG_GENERATION_SLOTS) return;

    SynthTarget& entry = synth_targets[slot][target];
    if (entry.view == view) return;
    entry.view = view;

    const int param_idx = ParamIndexForSlot(generation_count, generation);
    for (int bank = 0; bank < 2; ++bank) {
        UpdatePassDescriptors(synth_pass[static_cast<size_t>(bank)], bank, param_idx, view,
                              entry.sets[static_cast<size_t>(bank)]);
    }
}

void Lsfg4Chain::DispatchGeneration(VkCommandBuffer cmdbuf, uint64_t frame_count,
                                    size_t generation_count, size_t generation, uint32_t target,
                                    VkImage image, VkExtent2D extent) {
    (void)extent;
    if (!valid || target >= lsfg::LSFG_MAX_TARGETS) return;
    const size_t slot = lsfg::LsfgGenerationSlot(generation_count, generation);
    if (slot >= lsfg::LSFG_GENERATION_SLOTS) return;

    const size_t bank = static_cast<size_t>(frame_count & 1ull);
    const SynthTarget& entry = synth_targets[slot][target];
    if (entry.view == VK_NULL_HANDLE) return;

    VkMemoryBarrier mem_bar{};
    mem_bar.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    mem_bar.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    mem_bar.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;

    const VkImageMemoryBarrier target_before =
        MakeBarrier(image, 0, VK_ACCESS_SHADER_WRITE_BIT, VK_IMAGE_LAYOUT_UNDEFINED,
                    VK_IMAGE_LAYOUT_GENERAL);
    vkd.CmdPipelineBarrier(cmdbuf, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 1, &mem_bar, 0, nullptr, 1,
                           &target_before);

    const Pass& p = synth_pass[bank];
    const KernelPipeline& kp = shaders->KernelFor(p.id);
    vkd.CmdBindPipeline(cmdbuf, VK_PIPELINE_BIND_POINT_COMPUTE, kp.pipeline);
    vkd.CmdBindDescriptorSets(cmdbuf, VK_PIPELINE_BIND_POINT_COMPUTE, kp.layout, 0, 1,
                              &entry.sets[bank], 0, nullptr);
    vkd.CmdDispatch(cmdbuf, static_cast<uint32_t>(p.groups.w),
                    static_cast<uint32_t>(p.groups.h), 1u);

    const VkImageMemoryBarrier target_after =
        MakeBarrier(image, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT |
                        VK_ACCESS_SHADER_READ_BIT,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
    vkd.CmdPipelineBarrier(cmdbuf, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                           VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
                               VK_PIPELINE_STAGE_TRANSFER_BIT |
                               VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                           0, 0, nullptr, 0, nullptr, 1, &target_after);
}

void Lsfg4Chain::ForgetTargets() {
    for (auto& slot : synth_targets) {
        for (auto& entry : slot) {
            entry.view = VK_NULL_HANDLE;
        }
    }
}

} // namespace lsfg4
