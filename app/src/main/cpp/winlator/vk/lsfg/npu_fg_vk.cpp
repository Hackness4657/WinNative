#include "npu_fg.h"
#include "vkr_lsfg.h"
#include "lsfg_chain.hpp"
#include "../vk_dispatch.h"

#include <cstring>
#include <vector>

extern "C" lsfg::LsfgChain* vkr_lsfg_chain_for_npu(VkrLsfg* lsfg);
extern "C" VkDevice vkr_lsfg_device_for_npu(VkrLsfg* lsfg);
extern "C" VkPhysicalDevice vkr_lsfg_physical_for_npu(VkrLsfg* lsfg);
extern "C" uint64_t vkr_lsfg_count_for_npu(VkrLsfg* lsfg);

namespace {

struct Staging {
    VkBuffer buffer{VK_NULL_HANDLE};
    VkDeviceMemory memory{VK_NULL_HANDLE};
    void* mapped{nullptr};
    VkDeviceSize size{0};
};

bool make_staging(const lsfg::Device& device, VkDeviceSize size, Staging* out) {
    VkBufferCreateInfo ci{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    ci.size = size;
    ci.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    if (vkd.CreateBuffer(device.Handle(), &ci, nullptr, &out->buffer) != VK_SUCCESS) return false;
    VkMemoryRequirements req{};
    vkd.GetBufferMemoryRequirements(device.Handle(), out->buffer, &req);
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize = req.size;
    ai.memoryTypeIndex = device.FindMemoryType(
        req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (ai.memoryTypeIndex == UINT32_MAX ||
        vkd.AllocateMemory(device.Handle(), &ai, nullptr, &out->memory) != VK_SUCCESS) {
        return false;
    }
    vkd.BindBufferMemory(device.Handle(), out->buffer, out->memory, 0);
    out->size = size;
    return vkd.MapMemory(device.Handle(), out->memory, 0, size, 0, &out->mapped) == VK_SUCCESS;
}

void free_staging(VkDevice device, Staging* s) {
    if (s->mapped) vkd.UnmapMemory(device, s->memory);
    if (s->buffer) vkd.DestroyBuffer(device, s->buffer, nullptr);
    if (s->memory) vkd.FreeMemory(device, s->memory, nullptr);
    *s = {};
}

bool submit_once(VkDevice device, VkQueue queue, uint32_t family, void (*record)(VkCommandBuffer, void*), void* ctx) {
    VkCommandPool pool = VK_NULL_HANDLE;
    VkCommandPoolCreateInfo pci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pci.queueFamilyIndex = family;
    pci.flags = VK_COMMAND_POOL_CREATE_TRANSIENT_BIT;
    if (vkd.CreateCommandPool(device, &pci, nullptr, &pool) != VK_SUCCESS) return false;
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkCommandBufferAllocateInfo cai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    cai.commandPool = pool;
    cai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cai.commandBufferCount = 1;
    bool ok = vkd.AllocateCommandBuffers(device, &cai, &cmd) == VK_SUCCESS;
    if (ok) {
        VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        vkd.BeginCommandBuffer(cmd, &bi);
        record(cmd, ctx);
        vkd.EndCommandBuffer(cmd);
        VkFence fence = VK_NULL_HANDLE;
        VkFenceCreateInfo fci{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
        ok = vkd.CreateFence(device, &fci, nullptr, &fence) == VK_SUCCESS;
        if (ok) {
            VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
            si.commandBufferCount = 1;
            si.pCommandBuffers = &cmd;
            ok = vkd.QueueSubmit(queue, 1, &si, fence) == VK_SUCCESS &&
                 vkd.WaitForFences(device, 1, &fence, VK_TRUE, 1000000000ull) == VK_SUCCESS;
            vkd.DestroyFence(device, fence, nullptr);
        }
    }
    vkd.DestroyCommandPool(device, pool, nullptr);
    return ok;
}

struct CopyCtx {
    lsfg::LsfgImage* image;
    VkBuffer buffer;
    bool to_buffer;
    uint32_t width;
    uint32_t height;
};

void record_copy(VkCommandBuffer cmd, void* raw) {
    auto* ctx = static_cast<CopyCtx*>(raw);
    VkImageMemoryBarrier barrier{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    barrier.oldLayout = ctx->image->Layout();
    barrier.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.image = ctx->image->Handle();
    barrier.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    barrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT;
    barrier.dstAccessMask = ctx->to_buffer ? VK_ACCESS_TRANSFER_READ_BIT : VK_ACCESS_TRANSFER_WRITE_BIT;
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                           0, nullptr, 0, nullptr, 1, &barrier);
    VkBufferImageCopy region{};
    region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.imageExtent = {ctx->width, ctx->height, 1};
    if (ctx->to_buffer) {
        vkd.CmdCopyImageToBuffer(cmd, ctx->image->Handle(), VK_IMAGE_LAYOUT_GENERAL, ctx->buffer, 1, &region);
    } else {
        vkd.CmdCopyBufferToImage(cmd, ctx->buffer, ctx->image->Handle(), VK_IMAGE_LAYOUT_GENERAL, 1, &region);
    }
    ctx->image->SetLayout(VK_IMAGE_LAYOUT_GENERAL);
}

}  // namespace

extern "C" bool vkr_lsfg_npu_exchange(VkrLsfg* lsfg, VkQueue queue, uint32_t queue_family, int generations) {
    if (!lsfg || !queue || !npu_fg_enabled() || !vkr_lsfg_npu_candidate(lsfg)) return false;
    lsfg::LsfgChain* chain = vkr_lsfg_chain_for_npu(lsfg);
    lsfg::Device device(vkr_lsfg_device_for_npu(lsfg), vkr_lsfg_physical_for_npu(lsfg));
    const VkExtent2D flow = chain->FlowLevel(0).Extent();
    if (!npu_fg_active() && !npu_fg_try_start(flow.width, flow.height)) return false;

    NpuFgFlow inputs{};
    std::vector<uint8_t> owned[NPU_FG_LEVELS];
    for (int level = 0; level < NPU_FG_LEVELS; level++) {
        lsfg::LsfgImage& image = chain->FlowLevel(static_cast<size_t>(level));
        const VkExtent2D extent = image.Extent();
        inputs.w[level] = extent.width;
        inputs.h[level] = extent.height;
        Staging staging;
        const VkDeviceSize bytes = VkDeviceSize(extent.width) * extent.height;
        if (!make_staging(device, bytes, &staging)) {
            free_staging(device.Handle(), &staging);
            return false;
        }
        CopyCtx ctx{&image, staging.buffer, true, extent.width, extent.height};
        if (!submit_once(device.Handle(), queue, queue_family, record_copy, &ctx)) {
            free_staging(device.Handle(), &staging);
            return false;
        }
        owned[level].resize(static_cast<size_t>(bytes));
        std::memcpy(owned[level].data(), staging.mapped, owned[level].size());
        inputs.mip[level] = owned[level].data();
        free_staging(device.Handle(), &staging);
    }

    lsfg::LsfgImage* outs[3] = {&chain->MotionImage(), &chain->DetailImage1(), &chain->DetailImage2()};
    const VkExtent2D motion_extent = outs[0]->Extent();
    NpuFgMotion motion{};
    motion.ow = motion_extent.width;
    motion.oh = motion_extent.height;
    std::vector<uint16_t> motion_store[3];
    const size_t texels = size_t(motion.ow) * motion.oh;
    for (int i = 0; i < 3; i++) {
        motion_store[i].assign(texels * 4u, 0);
        motion.image[i] = motion_store[i].data();
    }
    if (!npu_fg_estimate(&inputs, &motion, static_cast<uint32_t>(vkr_lsfg_count_for_npu(lsfg)), generations)) {
        return false;
    }

    if (!npu_fg_active()) return false;

    /* Parity: read the GPU motion the shared dispatch already wrote, before any upload. */
    if (!npu_fg_output_ready()) {
        Staging gpu;
        const VkDeviceSize bytes = VkDeviceSize(texels * 4u * sizeof(uint16_t));
        if (!make_staging(device, bytes, &gpu)) return false;
        CopyCtx ctx{outs[0], gpu.buffer, true, motion.ow, motion.oh};
        const bool copied = submit_once(device.Handle(), queue, queue_family, record_copy, &ctx);
        const bool ok = copied && npu_fg_parity_ok(motion.image[0], static_cast<const uint16_t*>(gpu.mapped),
                                                   static_cast<uint32_t>(texels));
        free_staging(device.Handle(), &gpu);
        if (!ok) return false;
        npu_fg_set_output_ready(true);
        /* This frame still uses the GPU motion already in the images. */
        return false;
    }

    for (int i = 0; i < 3; i++) {
        Staging staging;
        const VkDeviceSize bytes = VkDeviceSize(texels * 4u * sizeof(uint16_t));
        if (!make_staging(device, bytes, &staging)) return false;
        std::memcpy(staging.mapped, motion.image[i], static_cast<size_t>(bytes));
        CopyCtx ctx{outs[i], staging.buffer, false, outs[i]->Extent().width, outs[i]->Extent().height};
        const bool ok = submit_once(device.Handle(), queue, queue_family, record_copy, &ctx);
        free_staging(device.Handle(), &staging);
        if (!ok) return false;
    }
    return true;
}
