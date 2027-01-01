#ifndef VK_NO_PROTOTYPES
#define VK_NO_PROTOTYPES
#endif
#include <zerofg/zerofg.h>

#include "vkr_lsfg.h"

#include "lsfg_chain.hpp"
#include "lsfg_pacer.hpp"
#include "lsfg_shaders.hpp"
#include "lsfg4_chain.hpp"
#include "lsfg4_model.h"
#include "npu_fg.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <memory>
#include <string>

#include <android/log.h>
#include <sys/system_properties.h>

#define LSFG_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "VkrLsfg", __VA_ARGS__)
#define LSFG_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "VkrLsfg", __VA_ARGS__)
#define LSFG_LOGV(...) __android_log_print(ANDROID_LOG_VERBOSE, "VkrLsfg", __VA_ARGS__)

namespace {

constexpr uint64_t LSFG_REQUIRED_FRAMES = 2;
constexpr uint32_t LSFG_RECURRENCE_FRAMES = 2;
constexpr uint64_t LSFG_TELEMETRY_INTERVAL = 120;
constexpr uint32_t ZFG_FRAME_CONTEXTS = 6;
constexpr char ZFG_CACHE_PREFIX[] = "zerofg:";

constexpr float LSFG_FLOW_SCALE_MIN = 0.25f;
constexpr float LSFG_FLOW_SCALE_MAX = 1.0f;
constexpr float LSFG_FLOW_SCALE_STEPS = 20.0f;
constexpr char LSFG_TRACE_PROPERTY[] = "log.tag.VkrLsfg";

VkImageMemoryBarrier MakeTransitionBarrier(VkImage image, VkAccessFlags src_access,
                                           VkAccessFlags dst_access, VkImageLayout old_layout,
                                           VkImageLayout new_layout) {
    VkImageMemoryBarrier barrier{};
    barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    barrier.srcAccessMask = src_access;
    barrier.dstAccessMask = dst_access;
    barrier.oldLayout = old_layout;
    barrier.newLayout = new_layout;
    barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.image = image;
    barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    barrier.subresourceRange.levelCount = 1;
    barrier.subresourceRange.layerCount = 1;
    return barrier;
}

void CopyPresentedFrame(VkCommandBuffer cmd, VkImage source, lsfg::LsfgImage& destination,
                        VkExtent2D extent) {
    const VkImageMemoryBarrier before[] = {
        MakeTransitionBarrier(source, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                              VK_ACCESS_TRANSFER_READ_BIT, VK_IMAGE_LAYOUT_GENERAL,
                              VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL),
        MakeTransitionBarrier(destination.Handle(), VK_ACCESS_SHADER_READ_BIT,
                              VK_ACCESS_TRANSFER_WRITE_BIT, destination.Layout(),
                              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
    };
    vkd.CmdPipelineBarrier(cmd,
                           VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
                               VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                           VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 2, before);

    VkImageCopy region{};
    region.srcSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.srcSubresource.layerCount = 1;
    region.dstSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.dstSubresource.layerCount = 1;
    region.extent = {extent.width, extent.height, 1};
    vkd.CmdCopyImage(cmd, source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, destination.Handle(),
                     VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);

    const VkImageMemoryBarrier after[] = {
        MakeTransitionBarrier(source, VK_ACCESS_TRANSFER_READ_BIT,
                              VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT |
                                  VK_ACCESS_SHADER_READ_BIT,
                              VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL),
        MakeTransitionBarrier(destination.Handle(), VK_ACCESS_TRANSFER_WRITE_BIT,
                              VK_ACCESS_SHADER_READ_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                              VK_IMAGE_LAYOUT_GENERAL),
    };
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                           VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
                               VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT |
                               VK_PIPELINE_STAGE_TRANSFER_BIT |
                               VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                           0, 0, nullptr, 0, nullptr, 2, after);

    destination.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
}

void BlitFallbackFrame(VkCommandBuffer cmd, lsfg::LsfgImage& source, VkImage target_image,
                       VkExtent2D dst_extent) {
    const VkImageMemoryBarrier before[] = {
        MakeTransitionBarrier(source.Handle(),
                              VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
                              VK_ACCESS_TRANSFER_READ_BIT, VK_IMAGE_LAYOUT_GENERAL,
                              VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL),
        MakeTransitionBarrier(target_image,
                              VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT |
                                  VK_ACCESS_TRANSFER_READ_BIT,
                              VK_ACCESS_TRANSFER_WRITE_BIT, VK_IMAGE_LAYOUT_UNDEFINED,
                              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
    };
    vkd.CmdPipelineBarrier(cmd,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                           VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 2, before);

    VkImageBlit blit{};
    blit.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    blit.srcOffsets[1] = {static_cast<int32_t>(source.Extent().width),
                          static_cast<int32_t>(source.Extent().height), 1};
    blit.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    blit.dstOffsets[1] = {static_cast<int32_t>(dst_extent.width),
                          static_cast<int32_t>(dst_extent.height), 1};
    vkd.CmdBlitImage(cmd, source.Handle(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, target_image,
                     VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &blit, VK_FILTER_LINEAR);

    const VkImageMemoryBarrier after[] = {
        MakeTransitionBarrier(source.Handle(), VK_ACCESS_TRANSFER_READ_BIT,
                              VK_ACCESS_SHADER_READ_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                              VK_IMAGE_LAYOUT_GENERAL),
        MakeTransitionBarrier(target_image, VK_ACCESS_TRANSFER_WRITE_BIT,
                              VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT |
                                  VK_ACCESS_SHADER_READ_BIT,
                              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL),
    };
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT |
                               VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                           0, 0, nullptr, 0, nullptr, 2, after);
}

}

struct VkrLsfg {
    lsfg::Device device;
    VkPhysicalDevice physical_device{VK_NULL_HANDLE};
    std::string cache_path;
    bool is_v4{false};
    bool is_zerofg{false};
    bool prefer_fp16{false};

    std::unique_ptr<lsfg::LsfgShaders> shaders;
    std::unique_ptr<lsfg::LsfgChain> chain;

    std::unique_ptr<lsfg4::Lsfg4Shaders> shaders4;
    std::unique_ptr<lsfg4::Lsfg4Chain> chain4;

    std::unique_ptr<zerofg::Interpolator> zerofg;
    std::array<lsfg::LsfgImage, 2> zfg_frames;
    bool zfg_ready{false};
    uint64_t zfg_seq_counter{0};
    uint64_t zfg_prev_seq{0};
    uint64_t zfg_cur_seq{0};
    uint32_t zfg_ctx_cursor{0};
    std::string zfg_pipeline_cache_path;

    lsfg::LsfgPacer pacer;
    lsfg::LsfgPlan plan{};

    VkExtent2D built_extent{};
    VkExtent2D peak_guest_extent{};
    VkFormat built_format{VK_FORMAT_UNDEFINED};
    float built_flow_scale{};
    float flow_scale{1.0f};

    uint64_t frame_count{};
    uint64_t last_count{};
    size_t last_generations{};
    uint64_t plan_calls{};
    uint64_t last_draw_ns{};
    uint32_t last_delivered{};
    uint32_t warm_streak{};
    bool warm{};
    bool generated{};
    bool unavailable{};
    bool trace{};

    void* npu_vk_state{nullptr};
    bool npu_mipmaps_only{false};
    bool npu_frame_ready{false};
    int npu_motion_sets{0};
    uint32_t npu_stale_alpha_frames{0};
};

extern "C" void vkr_lsfg_npu_state_destroy(void* raw);
extern "C" bool vkr_lsfg_npu_record_upload(VkrLsfg* lsfg, VkCommandBuffer cmd, uint32_t generation);

static bool lsfg_trace_requested() {
    char value[PROP_VALUE_MAX] = {};
    if (__system_property_get(LSFG_TRACE_PROPERTY, value) <= 0) return false;
    return value[0] == 'V' || value[0] == 'v';
}

static float lsfg_effective_flow_scale(const VkrLsfg* lsfg, uint32_t width) {
    if (width == 0 || lsfg->peak_guest_extent.width == 0) return lsfg->flow_scale;

    const float ratio =
        static_cast<float>(lsfg->peak_guest_extent.width) / static_cast<float>(width);
    const float stepped = std::ceil(ratio * LSFG_FLOW_SCALE_STEPS) / LSFG_FLOW_SCALE_STEPS;
    return std::clamp(std::min(stepped, lsfg->flow_scale), LSFG_FLOW_SCALE_MIN,
                      LSFG_FLOW_SCALE_MAX);
}

static bool lsfg_init_zerofg(VkrLsfg* lsfg, VkDevice device, VkPhysicalDevice physical_device,
                             const std::string& base_cache_path) {
    VkInstance instance = vkd_instance();
    if (instance == VK_NULL_HANDLE || vkd.GetInstanceProcAddr == nullptr) {
        LSFG_LOGW("ZeroFG 1.3 unavailable: Vulkan instance/loader missing");
        return false;
    }
    if (!vkd_sync2_enabled() || !vkd_ext_storage_fmt_enabled()) {
        LSFG_LOGW("ZeroFG 1.3 unavailable: sync2=%d ext_storage_fmt=%d",
                  vkd_sync2_enabled() ? 1 : 0, vkd_ext_storage_fmt_enabled() ? 1 : 0);
        return false;
    }

    VkPhysicalDeviceProperties pd_props{};
    vkd.GetPhysicalDeviceProperties(physical_device, &pd_props);

    zerofg::Capabilities caps{};
    caps.effective_api_version =
        std::min<uint32_t>(pd_props.apiVersion, static_cast<uint32_t>(VK_API_VERSION_1_3));
    caps.synchronization2_enabled = vkd_sync2_enabled();
    caps.shader_storage_image_extended_formats_enabled = vkd_ext_storage_fmt_enabled();
    caps.shader_float16_enabled = vkd_f16_enabled();
    caps.filter_cubic_enabled = vkd_cubic_enabled();

    if (vkd.GetPhysicalDeviceProperties2 != nullptr) {
        VkPhysicalDeviceSubgroupSizeControlProperties ssc{};
        ssc.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_PROPERTIES;
        VkPhysicalDeviceSubgroupProperties sg{};
        sg.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES;
        if (pd_props.apiVersion >= VK_API_VERSION_1_3) {
            sg.pNext = &ssc;
        }
        VkPhysicalDeviceProperties2 p2{};
        p2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
        p2.pNext = &sg;
        vkd.GetPhysicalDeviceProperties2(physical_device, &p2);
        caps.subgroup_size = sg.subgroupSize;
        caps.subgroup_supported_operations = sg.supportedOperations;
        caps.subgroup_supported_stages = sg.supportedStages;
        if (pd_props.apiVersion >= VK_API_VERSION_1_3) {
            caps.subgroup_min_size = ssc.minSubgroupSize;
            caps.subgroup_max_size = ssc.maxSubgroupSize;
        }
    }

    if (!base_cache_path.empty()) {
        char suffix[96];
        std::snprintf(suffix, sizeof(suffix), ".vkpipe.v1.%04x_%04x_%08x.bin",
                      pd_props.vendorID, pd_props.deviceID, pd_props.driverVersion);
        lsfg->zfg_pipeline_cache_path = base_cache_path + suffix;
    }

    zerofg::CreateInfo ci{};
    ci.vulkan.instance = instance;
    ci.vulkan.physical_device = physical_device;
    ci.vulkan.device = device;
    ci.vulkan.get_instance_proc_addr = vkd.GetInstanceProcAddr;
    ci.mode = zerofg::Mode::kReallyZero;
    ci.backend = zerofg::Backend::kAuto;
    ci.capabilities = caps;
    ci.frame_context_count = ZFG_FRAME_CONTEXTS;
    ci.pipeline_cache_path =
        lsfg->zfg_pipeline_cache_path.empty() ? nullptr : lsfg->zfg_pipeline_cache_path.c_str();

    zerofg::Status status = zerofg::Status::kSuccess;
    lsfg->zerofg = zerofg::Interpolator::Create(ci, &status);
    if (!lsfg->zerofg) {
        ci.backend = zerofg::Backend::kCompat;
        lsfg->zerofg = zerofg::Interpolator::Create(ci, &status);
    }
    if (!lsfg->zerofg) {
        LSFG_LOGW("ZeroFG 1.3 Interpolator::Create failed (status=%d, api=%u.%u)",
                  static_cast<int>(status),
                  VK_API_VERSION_MAJOR(caps.effective_api_version),
                  VK_API_VERSION_MINOR(caps.effective_api_version));
        return false;
    }

    LSFG_LOGI("ZeroFG 1.3 ready (backend=%s, sg=%u [%u..%u], f16=%d, cubic=%d, cache=%s)",
              ci.backend == zerofg::Backend::kCompat ? "Compat" : "Modern",
              caps.subgroup_size, caps.subgroup_min_size, caps.subgroup_max_size,
              caps.shader_float16_enabled ? 1 : 0, caps.filter_cubic_enabled ? 1 : 0,
              lsfg->zfg_pipeline_cache_path.empty() ? "none" : lsfg->zfg_pipeline_cache_path.c_str());
    return true;
}

VkrLsfg* vkr_lsfg_create(VkDevice device, VkPhysicalDevice physical_device,
                         const char* cache_path) {
    if (device == VK_NULL_HANDLE || physical_device == VK_NULL_HANDLE || cache_path == nullptr) {
        return nullptr;
    }

    std::string real_path(cache_path);
    const size_t zfg_prefix_len = std::strlen(ZFG_CACHE_PREFIX);
    if (real_path.compare(0, zfg_prefix_len, ZFG_CACHE_PREFIX) == 0) {
        auto* lsfg = new VkrLsfg();
        lsfg->device = lsfg::Device(device, physical_device);
        lsfg->physical_device = physical_device;
        lsfg->cache_path = real_path;
        lsfg->is_zerofg = true;
        std::string base_cache = real_path.substr(zfg_prefix_len);
        if (!lsfg_init_zerofg(lsfg, device, physical_device, base_cache)) {
            delete lsfg;
            return nullptr;
        }
        return lsfg;
    }

    bool prefer_fp16 = false;
    const std::string fp16_suffix = "#fp16";
    if (real_path.size() > fp16_suffix.size() &&
        real_path.compare(real_path.size() - fp16_suffix.size(), fp16_suffix.size(), fp16_suffix) ==
            0) {
        real_path.resize(real_path.size() - fp16_suffix.size());
        prefer_fp16 = true;
    }

    auto* lsfg = new VkrLsfg();
    lsfg->device = lsfg::Device(device, physical_device);
    lsfg->physical_device = physical_device;
    lsfg->cache_path = real_path;
    lsfg->prefer_fp16 = prefer_fp16;

    if (lsfg4_is_v4_cache(real_path.c_str())) {
        lsfg->is_v4 = true;
        lsfg->shaders4 = std::make_unique<lsfg4::Lsfg4Shaders>(device, physical_device,
                                                               real_path.c_str(), prefer_fp16);
        if (!lsfg->shaders4->IsValid()) {
            LSFG_LOGW("LSFG 4.0 shader cache at %s unavailable on this device", real_path.c_str());
            delete lsfg;
            return nullptr;
        }
        LSFG_LOGI("LSFG 4.0 frame generation shaders ready (%s)",
                  lsfg->shaders4->IsMixedFp16() ? "Mixed FP16" : "FP32");
        return lsfg;
    }

    lsfg->shaders = std::make_unique<lsfg::LsfgShaders>(lsfg->device, real_path.c_str());
    if (!lsfg->shaders->IsValid()) {
        LSFG_LOGW("shader cache at %s did not yield all modules", real_path.c_str());
        delete lsfg;
        return nullptr;
    }

    LSFG_LOGI("LSFG 3.1 frame generation shaders ready");
    return lsfg;
}

void vkr_lsfg_destroy(VkrLsfg* lsfg) {
    if (!lsfg) return;
    if (lsfg->npu_vk_state) {
        vkr_lsfg_npu_state_destroy(lsfg->npu_vk_state);
        lsfg->npu_vk_state = nullptr;
    }
    if (!lsfg->is_v4 && !lsfg->is_zerofg) {
        npu_fg_shutdown();
    }
    delete lsfg;
}

void vkr_lsfg_configure(VkrLsfg* lsfg, uint32_t multiplier, uint32_t target_rate,
                        float flow_scale, float refresh_rate, float source_rate) {
    if (!lsfg) return;

    lsfg::LsfgPacerConfig config = lsfg->pacer.Config();
    config.multiplier = multiplier;
    config.target_rate = target_rate;
    config.refresh_rate = refresh_rate;
    config.source_rate = source_rate > 0.0f ? source_rate : 0.0f;
    lsfg->pacer.SetConfig(config);
    lsfg->flow_scale = std::clamp(flow_scale, LSFG_FLOW_SCALE_MIN, LSFG_FLOW_SCALE_MAX);
}

void vkr_lsfg_set_guest_extent(VkrLsfg* lsfg, uint32_t width, uint32_t height) {
    if (!lsfg || width == 0 || height == 0) return;
    lsfg->peak_guest_extent.width = std::max(lsfg->peak_guest_extent.width, width);
    lsfg->peak_guest_extent.height = std::max(lsfg->peak_guest_extent.height, height);
}

void vkr_lsfg_set_refresh_rate(VkrLsfg* lsfg, float refresh_rate) {
    if (!lsfg) return;

    lsfg::LsfgPacerConfig config = lsfg->pacer.Config();
    if (config.refresh_rate == refresh_rate) return;
    config.refresh_rate = refresh_rate;
    lsfg->pacer.SetConfig(config);
}

bool vkr_lsfg_needs_rebuild(const VkrLsfg* lsfg, uint32_t width, uint32_t height,
                            VkFormat format) {
    if (!lsfg || lsfg->unavailable) return false;
    if (lsfg->is_zerofg) {
        return !lsfg->zfg_ready || lsfg->built_extent.width != width
            || lsfg->built_extent.height != height || lsfg->built_format != format;
    }
    const bool has_chain = lsfg->is_v4 ? static_cast<bool>(lsfg->chain4)
                                       : static_cast<bool>(lsfg->chain);
    return !has_chain || lsfg->built_extent.width != width
        || lsfg->built_extent.height != height || lsfg->built_format != format
        || lsfg->built_flow_scale != lsfg_effective_flow_scale(lsfg, width);
}

bool vkr_lsfg_prepare(VkrLsfg* lsfg, uint32_t width, uint32_t height, VkFormat format) {
    if (!lsfg || lsfg->unavailable) return false;
    if (width == 0 || height == 0 || format == VK_FORMAT_UNDEFINED) return false;

    if (!vkr_lsfg_needs_rebuild(lsfg, width, height, format)) {
        if (lsfg->is_zerofg) return lsfg->zfg_ready && lsfg->zerofg != nullptr;
        return lsfg->is_v4 ? (lsfg->chain4 && lsfg->chain4->Valid())
                           : (lsfg->chain && lsfg->chain->Valid());
    }

    const float scale = lsfg_effective_flow_scale(lsfg, width);

    if (lsfg->is_zerofg) {
        if (!lsfg->zerofg || width < 64 || height < 64) {
            return false;
        }
        lsfg->zfg_ready = false;
        lsfg->zfg_frames[0] = lsfg::LsfgImage(lsfg->device, VkExtent2D{width, height}, format);
        lsfg->zfg_frames[1] = lsfg::LsfgImage(lsfg->device, VkExtent2D{width, height}, format);
        if (!lsfg->zfg_frames[0].Valid() || !lsfg->zfg_frames[1].Valid()) {
            LSFG_LOGW("ZeroFG 1.3 history image allocation failed at %ux%u", width, height);
            lsfg->zfg_frames[0] = lsfg::LsfgImage{};
            lsfg->zfg_frames[1] = lsfg::LsfgImage{};
            lsfg->unavailable = true;
            return false;
        }
        const zerofg::Status zstatus = lsfg->zerofg->Resize(width, height, format, format);
        if (zstatus != zerofg::Status::kSuccess) {
            LSFG_LOGW("ZeroFG 1.3 Resize(%ux%u, fmt=%d) failed: status=%d", width, height,
                      static_cast<int>(format), static_cast<int>(zstatus));
            lsfg->zfg_frames[0] = lsfg::LsfgImage{};
            lsfg->zfg_frames[1] = lsfg::LsfgImage{};
            lsfg->unavailable = true;
            return false;
        }
        lsfg->zfg_ready = true;
        lsfg->zfg_seq_counter += 2;
        lsfg->zfg_prev_seq = 0;
        lsfg->zfg_cur_seq = 0;
        lsfg->zfg_ctx_cursor = 0;
    } else if (lsfg->is_v4) {
        lsfg->chain4.reset();
        lsfg->chain4 = std::make_unique<lsfg4::Lsfg4Chain>(
            lsfg->device, lsfg->physical_device, *lsfg->shaders4, VkExtent2D{width, height},
            format, scale);
        if (!lsfg->chain4->Valid()) {
            LSFG_LOGW("LSFG 4.0 chain build failed at %ux%u; frame generation unavailable", width,
                      height);
            lsfg->chain4.reset();
            lsfg->unavailable = true;
            return false;
        }
    } else {
        npu_fg_set_output_ready(false);
        lsfg->npu_mipmaps_only = false;
        lsfg->npu_frame_ready = false;
        lsfg->npu_motion_sets = 0;
        lsfg->npu_stale_alpha_frames = 0;
        lsfg->chain.reset();
        lsfg->chain = std::make_unique<lsfg::LsfgChain>(
            lsfg->device, *lsfg->shaders, VkExtent2D{width, height}, format, scale);
        if (!lsfg->chain->Valid()) {
            LSFG_LOGW("chain build failed at %ux%u; frame generation unavailable", width, height);
            lsfg->chain.reset();
            lsfg->unavailable = true;
            return false;
        }
    }

    lsfg->built_extent = VkExtent2D{width, height};
    lsfg->built_format = format;
    lsfg->built_flow_scale = scale;
    lsfg->frame_count = 0;
    lsfg->plan_calls = 0;
    lsfg->warm_streak = 0;
    lsfg->warm = false;
    lsfg->generated = false;
    lsfg->trace = lsfg_trace_requested();
    lsfg->pacer.Reset();
    if (lsfg->is_zerofg) {
        LSFG_LOGI("ZeroFG 1.3 chain built at %ux%u (fmt=%d, direct RGBA8=%d)", width, height,
                  static_cast<int>(format), format == VK_FORMAT_R8G8B8A8_UNORM ? 1 : 0);
    } else {
        LSFG_LOGI("LSFG %s chain built at %ux%u, flow %ux%u scale %.2f (preset %.2f, guest %ux%u)",
                  lsfg->is_v4 ? "4.0" : "3.1", width, height,
                  (unsigned)(width * lsfg->built_flow_scale),
                  (unsigned)(height * lsfg->built_flow_scale), (double)lsfg->built_flow_scale,
                  (double)lsfg->flow_scale, lsfg->peak_guest_extent.width,
                  lsfg->peak_guest_extent.height);
    }
    return true;
}

uint32_t vkr_lsfg_plan(VkrLsfg* lsfg, uint32_t capacity, uint64_t source_frames) {
    if (!lsfg || lsfg->unavailable) return 0;

    lsfg->plan = lsfg->pacer.Plan(std::min<size_t>(capacity, VKR_LSFG_MAX_GENERATIONS),
                                  source_frames);

    lsfg->warm = lsfg->plan.warm && lsfg->frame_count + 1 >= LSFG_REQUIRED_FRAMES;
    lsfg->warm_streak = lsfg->warm ? lsfg->warm_streak + 1 : 0;
    lsfg->generated =
        lsfg->warm && lsfg->warm_streak >= LSFG_RECURRENCE_FRAMES && lsfg->plan.generations > 0;

    const lsfg::LsfgPacerStats stats = lsfg->pacer.Stats();
    if (lsfg->trace) {
        LSFG_LOGV("trace t=%lld src=%llu cap=%u drawn=%llu el=%.3f inst=%.3f si=%.3f jumps=%u "
              "settled=%d cost=%zu lim=%zu probing=%d rar=%.1f credit=%.3f delay=%.2f gen=%zu "
              "warm=%d streak=%u out=%u draw=%.2f got=%u",
              (long long)stats.now_ns, (unsigned long long)source_frames, capacity,
              (unsigned long long)stats.last_drawn, (double)stats.last_elapsed * 1000.0,
              (double)stats.instant_interval * 1000.0,
              stats.source_rate > 0.0f ? 1000.0 / (double)stats.source_rate : 0.0,
              stats.rate_jumps, stats.rates_settled ? 1 : 0, stats.cost_limit, stats.limit,
              stats.probing ? 1 : 0, (double)stats.rate_at_raise, (double)stats.output_credit,
              (double)stats.raise_delay, lsfg->plan.generations, lsfg->plan.warm ? 1 : 0,
              lsfg->warm_streak,
              lsfg->generated ? static_cast<unsigned>(lsfg->plan.generations) : 0u,
              (double)lsfg->last_draw_ns / 1.0e6, lsfg->last_delivered);
    }

    if ((lsfg->plan_calls++ % LSFG_TELEMETRY_INTERVAL) == 0) {
        const float wanted =
            stats.source_rate * static_cast<float>(lsfg->plan.generations + 1);
        LSFG_LOGI("pace(%s) gen=%zu max=%zu cost=%zu cap=%u guest=%.1f loop=%.1f refresh=%.1f "
                  "target=%.0f slots=%.2f drawn=%llu needs=%.1fHz%s%s",
                  lsfg->is_zerofg ? "zfg" : (lsfg->is_v4 ? "v4" : "v3"),
                  lsfg->plan.generations, lsfg->pacer.MaxGenerations(), stats.cost_limit, capacity,
                  (double)stats.source_rate, (double)stats.loop_rate,
                  (double)stats.refresh_rate, (double)stats.target_rate, (double)stats.slots,
                  (unsigned long long)stats.last_drawn, (double)wanted,
                  (stats.refresh_rate > 0.0f && wanted > stats.refresh_rate + 1.0f)
                      ? " PANEL-BOUND"
                      : "",
                  stats.rates_settled ? (lsfg->warm ? "" : " cold") : " sampling");
    }

    return lsfg->generated ? static_cast<uint32_t>(lsfg->plan.generations) : 0;
}

void vkr_lsfg_note_frame(VkrLsfg* lsfg, uint64_t draw_ns, uint32_t delivered) {
    if (!lsfg) return;
    lsfg->last_draw_ns = draw_ns;
    lsfg->last_delivered = delivered;
}

void vkr_lsfg_process(VkrLsfg* lsfg, VkCommandBuffer cmd, VkImage source, uint32_t width,
                      uint32_t height, uint32_t generations) {
    if (!lsfg) return;

    if (lsfg->is_zerofg) {
        if (!lsfg->zfg_ready || !lsfg->zerofg) return;
        const uint64_t count = lsfg->frame_count++;
        lsfg->last_count = count;
        lsfg->last_generations = generations;

        CopyPresentedFrame(cmd, source, lsfg->zfg_frames[count & 1u], VkExtent2D{width, height});
        lsfg->zfg_prev_seq = lsfg->zfg_cur_seq;
        lsfg->zfg_cur_seq = ++lsfg->zfg_seq_counter;
        return;
    }

    if (lsfg->is_v4) {
        if (!lsfg->chain4 || !lsfg->chain4->Valid()) return;
        const uint64_t count = lsfg->frame_count++;
        lsfg->last_count = count;
        lsfg->last_generations = generations;

        CopyPresentedFrame(cmd, source, lsfg->chain4->Input(count), VkExtent2D{width, height});
        lsfg->chain4->DispatchShared(cmd, count, lsfg->warm ? generations : 0u);
        return;
    }

    if (!lsfg->chain || !lsfg->chain->Valid()) return;

    const uint64_t count = lsfg->frame_count++;
    lsfg->last_count = count;
    lsfg->last_generations = generations;
    lsfg->npu_frame_ready = false;
    lsfg->npu_motion_sets = 0;
    lsfg->npu_mipmaps_only = false;

    CopyPresentedFrame(cmd, source, lsfg->chain->Input(count), VkExtent2D{width, height});
    if (lsfg->warm) {
        if (npu_fg_output_ready()) {
            lsfg->chain->DispatchMipmapsOnly(cmd, count);
            lsfg->npu_mipmaps_only = true;
            lsfg->npu_stale_alpha_frames = 3;
        } else {
            lsfg->chain->DispatchShared(cmd, count);
            if (lsfg->npu_stale_alpha_frames > 0) lsfg->npu_stale_alpha_frames--;
        }
    }
}

void vkr_lsfg_generate_into(VkrLsfg* lsfg, VkCommandBuffer cmd, uint32_t generation,
                            uint32_t target_index, VkImage target_image, VkImageView target_view,
                            uint32_t width, uint32_t height) {
    if (!lsfg || target_index >= lsfg::LSFG_MAX_TARGETS) return;

    if (lsfg->is_zerofg) {
        if (!lsfg->zfg_ready || !lsfg->zerofg || lsfg->last_count == 0
            || lsfg->last_generations == 0 || lsfg->zfg_prev_seq == 0
            || lsfg->zfg_cur_seq == 0) {
            return;
        }
        const lsfg::LsfgImage& prev_img = lsfg->zfg_frames[(lsfg->last_count - 1u) & 1u];
        const lsfg::LsfgImage& cur_img = lsfg->zfg_frames[lsfg->last_count & 1u];
        if (!prev_img.Valid() || !cur_img.Valid()) return;

        zerofg::Image prev{};
        prev.image = prev_img.Handle();
        prev.view = prev_img.View();
        prev.layout = prev_img.Layout();
        prev.format = lsfg->built_format;
        prev.width = lsfg->built_extent.width;
        prev.height = lsfg->built_extent.height;
        prev.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        prev.sequence = lsfg->zfg_prev_seq;

        zerofg::Image cur{};
        cur.image = cur_img.Handle();
        cur.view = cur_img.View();
        cur.layout = cur_img.Layout();
        cur.format = lsfg->built_format;
        cur.width = lsfg->built_extent.width;
        cur.height = lsfg->built_extent.height;
        cur.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        cur.sequence = lsfg->zfg_cur_seq;

        zerofg::Image out{};
        out.image = target_image;
        out.view = target_view;
        out.layout = VK_IMAGE_LAYOUT_GENERAL;
        out.format = lsfg->built_format;
        out.width = width;
        out.height = height;
        out.usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;

        const float phase =
            static_cast<float>(generation + 1u) / static_cast<float>(lsfg->last_generations + 1u);
        const uint32_t ctx_idx = lsfg->zfg_ctx_cursor;
        lsfg->zfg_ctx_cursor = (lsfg->zfg_ctx_cursor + 1u) % ZFG_FRAME_CONTEXTS;

        const zerofg::Status zstatus =
            lsfg->zerofg->Interpolate(cmd, ctx_idx, prev, cur, phase, out);
        if (zstatus != zerofg::Status::kSuccess) {
            LSFG_LOGW("ZeroFG 1.3 Interpolate(phase=%.3f) failed: status=%d", (double)phase,
                      static_cast<int>(zstatus));
        }
        return;
    }

    if (lsfg->is_v4) {
        if (!lsfg->chain4 || !lsfg->chain4->Valid()) return;
        lsfg->chain4->SetTarget(lsfg->device, lsfg->last_generations, generation, target_index,
                                target_view);
        lsfg->chain4->DispatchGeneration(cmd, lsfg->last_count, lsfg->last_generations, generation,
                                         target_index, target_image, VkExtent2D{width, height});
        return;
    }

    if (!lsfg->chain || !lsfg->chain->Valid()) return;

    lsfg->chain->SetTarget(lsfg->device, lsfg->last_generations, generation, target_index,
                           target_view);
    if (lsfg->npu_frame_ready && static_cast<int>(generation) < lsfg->npu_motion_sets &&
        vkr_lsfg_npu_record_upload(lsfg, cmd, generation)) {
        lsfg->chain->DispatchGenerateOnly(cmd, lsfg->last_count, lsfg->last_generations, generation,
                                          target_index, target_image, VkExtent2D{width, height});
        return;
    }
    if (lsfg->npu_mipmaps_only) {
        /* NPU dropped after DispatchMipmapsOnly ran for this frame: compute alpha/beta on GPU
         * before gamma/delta so fallback is visually seamless. */
        lsfg->chain->DispatchAlphaBetaOnly(cmd, lsfg->last_count);
        lsfg->npu_mipmaps_only = false;
        if (lsfg->npu_stale_alpha_frames > 0) lsfg->npu_stale_alpha_frames--;
    }
    if (lsfg->npu_stale_alpha_frames > 0) {
        BlitFallbackFrame(cmd, lsfg->chain->Input(lsfg->last_count), target_image,
                          VkExtent2D{width, height});
        return;
    }
    lsfg->chain->DispatchGeneration(cmd, lsfg->last_count, lsfg->last_generations, generation,
                                    target_index, target_image, VkExtent2D{width, height});
}

void vkr_lsfg_forget_targets(VkrLsfg* lsfg) {
    if (!lsfg) return;
    if (lsfg->chain4) lsfg->chain4->ForgetTargets();
    if (lsfg->chain) lsfg->chain->ForgetTargets();
}

void vkr_lsfg_reset(VkrLsfg* lsfg) {
    if (!lsfg) return;
    lsfg->pacer.Reset();
    lsfg->peak_guest_extent = VkExtent2D{};
    lsfg->warm_streak = 0;
    lsfg->warm = false;
    lsfg->generated = false;
    lsfg->plan = {};
    lsfg->npu_mipmaps_only = false;
    lsfg->npu_frame_ready = false;
    lsfg->npu_motion_sets = 0;
    lsfg->npu_stale_alpha_frames = 0;
    if (lsfg->is_zerofg) {
        lsfg->zfg_seq_counter += 2;
        lsfg->zfg_prev_seq = 0;
        lsfg->zfg_cur_seq = 0;
    }
    if (lsfg->chain4) lsfg->chain4->ResetHistory();
}

bool vkr_lsfg_npu_candidate(const VkrLsfg* lsfg) {
    return lsfg && !lsfg->is_v4 && !lsfg->is_zerofg && lsfg->chain && lsfg->chain->Valid() &&
           lsfg->warm;
}

extern "C" lsfg::LsfgChain* vkr_lsfg_chain_for_npu(VkrLsfg* lsfg) {
    return lsfg ? lsfg->chain.get() : nullptr;
}

extern "C" VkDevice vkr_lsfg_device_for_npu(VkrLsfg* lsfg) {
    return lsfg ? lsfg->device.Handle() : VK_NULL_HANDLE;
}

extern "C" VkPhysicalDevice vkr_lsfg_physical_for_npu(VkrLsfg* lsfg) {
    return lsfg ? lsfg->physical_device : VK_NULL_HANDLE;
}

extern "C" uint64_t vkr_lsfg_count_for_npu(VkrLsfg* lsfg) {
    return lsfg ? lsfg->last_count : 0;
}

extern "C" void** vkr_lsfg_npu_state_slot(VkrLsfg* lsfg) {
    return lsfg ? &lsfg->npu_vk_state : nullptr;
}

extern "C" void vkr_lsfg_set_npu_frame_ready(VkrLsfg* lsfg, bool ready, int sets) {
    if (!lsfg) return;
    lsfg->npu_frame_ready = ready;
    lsfg->npu_motion_sets = ready ? sets : 0;
}
