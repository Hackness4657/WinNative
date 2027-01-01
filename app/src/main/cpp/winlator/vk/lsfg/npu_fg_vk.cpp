#include "npu_fg.h"
#include "vkr_lsfg.h"
#include "lsfg_chain.hpp"
#include "../vk_dispatch.h"

#include <algorithm>
#include <cstring>

extern "C" lsfg::LsfgChain* vkr_lsfg_chain_for_npu(VkrLsfg* lsfg);
extern "C" VkDevice vkr_lsfg_device_for_npu(VkrLsfg* lsfg);
extern "C" VkPhysicalDevice vkr_lsfg_physical_for_npu(VkrLsfg* lsfg);
extern "C" uint64_t vkr_lsfg_count_for_npu(VkrLsfg* lsfg);
extern "C" void** vkr_lsfg_npu_state_slot(VkrLsfg* lsfg);
extern "C" void vkr_lsfg_set_npu_frame_ready(VkrLsfg* lsfg, bool ready, int sets);

namespace {

constexpr size_t NPU_UPLOAD_BANKS = 2;

VkDeviceSize align16(VkDeviceSize n) {
    return (n + 15u) & ~VkDeviceSize(15u);
}

struct Staging {
    VkBuffer buffer{VK_NULL_HANDLE};
    VkDeviceMemory memory{VK_NULL_HANDLE};
    void* mapped{nullptr};
    VkDeviceSize size{0};
};

bool ensure_staging(const lsfg::Device& device, VkDeviceSize needed, Staging* s) {
    if (s->buffer != VK_NULL_HANDLE && s->size >= needed) return true;
    if (s->mapped) vkd.UnmapMemory(device.Handle(), s->memory);
    if (s->buffer) vkd.DestroyBuffer(device.Handle(), s->buffer, nullptr);
    if (s->memory) vkd.FreeMemory(device.Handle(), s->memory, nullptr);
    *s = {};

    VkBufferCreateInfo ci{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    ci.size = needed;
    ci.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    if (vkd.CreateBuffer(device.Handle(), &ci, nullptr, &s->buffer) != VK_SUCCESS) {
        s->buffer = VK_NULL_HANDLE;
        return false;
    }
    VkMemoryRequirements req{};
    vkd.GetBufferMemoryRequirements(device.Handle(), s->buffer, &req);
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize = req.size;
    ai.memoryTypeIndex = device.FindMemoryType(
        req.memoryTypeBits,
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (ai.memoryTypeIndex == UINT32_MAX ||
        vkd.AllocateMemory(device.Handle(), &ai, nullptr, &s->memory) != VK_SUCCESS) {
        vkd.DestroyBuffer(device.Handle(), s->buffer, nullptr);
        s->buffer = VK_NULL_HANDLE;
        s->memory = VK_NULL_HANDLE;
        return false;
    }
    vkd.BindBufferMemory(device.Handle(), s->buffer, s->memory, 0);
    if (vkd.MapMemory(device.Handle(), s->memory, 0, needed, 0, &s->mapped) != VK_SUCCESS) {
        vkd.DestroyBuffer(device.Handle(), s->buffer, nullptr);
        vkd.FreeMemory(device.Handle(), s->memory, nullptr);
        *s = {};
        return false;
    }
    s->size = needed;
    return true;
}

void free_staging(VkDevice device, Staging* s) {
    if (!s || device == VK_NULL_HANDLE) return;
    if (s->mapped) vkd.UnmapMemory(device, s->memory);
    if (s->buffer) vkd.DestroyBuffer(device, s->buffer, nullptr);
    if (s->memory) vkd.FreeMemory(device, s->memory, nullptr);
    *s = {};
}

struct NpuVkState {
    VkDevice device{VK_NULL_HANDLE};
    uint32_t queue_family{UINT32_MAX};
    VkCommandPool pool{VK_NULL_HANDLE};
    VkCommandBuffer cmd{VK_NULL_HANDLE};
    VkFence fence{VK_NULL_HANDLE};
    Staging readback{};
    Staging upload[NPU_UPLOAD_BANKS]{};
    Staging parity{};
    size_t active_bank{0};
    VkDeviceSize upload_stride{0};
    uint32_t upload_ow{0};
    uint32_t upload_oh{0};
    int ready_sets{0};
};

void destroy_state(NpuVkState* st) {
    if (!st) return;
    if (st->device != VK_NULL_HANDLE) {
        free_staging(st->device, &st->readback);
        for (size_t i = 0; i < NPU_UPLOAD_BANKS; ++i) {
            free_staging(st->device, &st->upload[i]);
        }
        free_staging(st->device, &st->parity);
        if (st->fence != VK_NULL_HANDLE) vkd.DestroyFence(st->device, st->fence, nullptr);
        if (st->pool != VK_NULL_HANDLE) vkd.DestroyCommandPool(st->device, st->pool, nullptr);
    }
    delete st;
}

NpuVkState* ensure_state(VkrLsfg* lsfg, VkDevice device, uint32_t queue_family) {
    void** slot = vkr_lsfg_npu_state_slot(lsfg);
    if (!slot) return nullptr;
    auto* st = static_cast<NpuVkState*>(*slot);
    if (st && (st->device != device || st->queue_family != queue_family)) {
        destroy_state(st);
        st = nullptr;
        *slot = nullptr;
    }
    if (!st) {
        st = new NpuVkState();
        st->device = device;
        st->queue_family = queue_family;

        VkCommandPoolCreateInfo pci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
        pci.queueFamilyIndex = queue_family;
        pci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT | VK_COMMAND_POOL_CREATE_TRANSIENT_BIT;
        if (vkd.CreateCommandPool(device, &pci, nullptr, &st->pool) != VK_SUCCESS) {
            destroy_state(st);
            return nullptr;
        }
        VkCommandBufferAllocateInfo cai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
        cai.commandPool = st->pool;
        cai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        cai.commandBufferCount = 1;
        if (vkd.AllocateCommandBuffers(device, &cai, &st->cmd) != VK_SUCCESS) {
            destroy_state(st);
            return nullptr;
        }
        VkFenceCreateInfo fci{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
        if (vkd.CreateFence(device, &fci, nullptr, &st->fence) != VK_SUCCESS) {
            destroy_state(st);
            return nullptr;
        }
        *slot = st;
    }
    return st;
}

bool run_cmd_sync(NpuVkState* st, VkQueue queue, pthread_mutex_t* queue_mutex) {
    if (vkd.EndCommandBuffer(st->cmd) != VK_SUCCESS) return false;
    vkd.ResetFences(st->device, 1, &st->fence);
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.commandBufferCount = 1;
    si.pCommandBuffers = &st->cmd;
    if (queue_mutex) pthread_mutex_lock(queue_mutex);
    const VkResult sr = vkd.QueueSubmit(queue, 1, &si, st->fence);
    if (queue_mutex) pthread_mutex_unlock(queue_mutex);
    return sr == VK_SUCCESS &&
           vkd.WaitForFences(st->device, 1, &st->fence, VK_TRUE, 1000000000ull) == VK_SUCCESS;
}

bool begin_cmd(NpuVkState* st) {
    if (vkd.ResetCommandBuffer(st->cmd, 0) != VK_SUCCESS) return false;
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    return vkd.BeginCommandBuffer(st->cmd, &bi) == VK_SUCCESS;
}

}  // namespace

extern "C" void vkr_lsfg_npu_state_destroy(void* raw) {
    destroy_state(static_cast<NpuVkState*>(raw));
}

extern "C" bool vkr_lsfg_npu_record_upload(VkrLsfg* lsfg, VkCommandBuffer cmd, uint32_t generation) {
    if (!lsfg || !cmd) return false;
    void** slot = vkr_lsfg_npu_state_slot(lsfg);
    if (!slot || !*slot) return false;
    auto* st = static_cast<NpuVkState*>(*slot);
    if (static_cast<int>(generation) >= st->ready_sets) return false;

    lsfg::LsfgChain* chain = vkr_lsfg_chain_for_npu(lsfg);
    if (!chain) return false;
    lsfg::LsfgImage* outs[3] = {&chain->MotionImage(), &chain->DetailImage1(), &chain->DetailImage2()};
    const VkBuffer src_buf = st->upload[st->active_bank].buffer;
    if (src_buf == VK_NULL_HANDLE) return false;

    VkImageMemoryBarrier before[3]{};
    for (int i = 0; i < 3; ++i) {
        before[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        before[i].oldLayout = outs[i]->Layout();
        before[i].newLayout = VK_IMAGE_LAYOUT_GENERAL;
        before[i].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        before[i].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        before[i].image = outs[i]->Handle();
        before[i].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        before[i].srcAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
        before[i].dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    }
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                           0, 0, nullptr, 0, nullptr, 3, before);

    for (int i = 0; i < 3; ++i) {
        VkBufferImageCopy region{};
        region.bufferOffset = (VkDeviceSize(generation) * 3u + VkDeviceSize(i)) * st->upload_stride;
        region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        region.imageExtent = {outs[i]->Extent().width, outs[i]->Extent().height, 1};
        vkd.CmdCopyBufferToImage(cmd, src_buf, outs[i]->Handle(), VK_IMAGE_LAYOUT_GENERAL, 1, &region);
        outs[i]->SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    }

    VkImageMemoryBarrier after[3]{};
    for (int i = 0; i < 3; ++i) {
        after[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        after[i].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
        after[i].newLayout = VK_IMAGE_LAYOUT_GENERAL;
        after[i].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        after[i].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        after[i].image = outs[i]->Handle();
        after[i].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        after[i].srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        after[i].dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    }
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                           0, 0, nullptr, 0, nullptr, 3, after);
    return true;
}

extern "C" bool vkr_lsfg_npu_exchange(VkrLsfg* lsfg, VkQueue queue, uint32_t queue_family,
                                      pthread_mutex_t* queue_mutex, int generations) {
    if (!lsfg) return false;
    vkr_lsfg_set_npu_frame_ready(lsfg, false, 0);
    if (!queue || !npu_fg_enabled() || !vkr_lsfg_npu_candidate(lsfg)) return false;

    lsfg::LsfgChain* chain = vkr_lsfg_chain_for_npu(lsfg);
    const VkDevice vk_device = vkr_lsfg_device_for_npu(lsfg);
    lsfg::Device device(vk_device, vkr_lsfg_physical_for_npu(lsfg));
    const VkExtent2D flow = chain->FlowLevel(0).Extent();
    if (!npu_fg_try_start(flow.width, flow.height)) return false;

    NpuVkState* st = ensure_state(lsfg, vk_device, queue_family);
    if (!st) return false;
    st->ready_sets = 0;

    /* 1. Compute packed readback offsets for all 7 R8_UNORM mip levels (1 submit total). */
    VkDeviceSize mip_off[NPU_FG_LEVELS]{};
    VkDeviceSize total_read = 0;
    NpuFgFlow inputs{};
    for (int level = 0; level < NPU_FG_LEVELS; ++level) {
        const VkExtent2D extent = chain->FlowLevel(static_cast<size_t>(level)).Extent();
        inputs.w[level] = extent.width;
        inputs.h[level] = extent.height;
        mip_off[level] = total_read;
        total_read += align16(VkDeviceSize(extent.width) * extent.height);
    }
    if (!ensure_staging(device, total_read, &st->readback)) return false;

    if (!begin_cmd(st)) return false;
    VkImageMemoryBarrier mip_barriers[NPU_FG_LEVELS]{};
    for (int level = 0; level < NPU_FG_LEVELS; ++level) {
        lsfg::LsfgImage& img = chain->FlowLevel(static_cast<size_t>(level));
        mip_barriers[level].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        mip_barriers[level].oldLayout = img.Layout();
        mip_barriers[level].newLayout = VK_IMAGE_LAYOUT_GENERAL;
        mip_barriers[level].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        mip_barriers[level].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        mip_barriers[level].image = img.Handle();
        mip_barriers[level].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        mip_barriers[level].srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT;
        mip_barriers[level].dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    }
    vkd.CmdPipelineBarrier(st->cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                           VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr,
                           NPU_FG_LEVELS, mip_barriers);
    for (int level = 0; level < NPU_FG_LEVELS; ++level) {
        lsfg::LsfgImage& img = chain->FlowLevel(static_cast<size_t>(level));
        VkBufferImageCopy region{};
        region.bufferOffset = mip_off[level];
        region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        region.imageExtent = {inputs.w[level], inputs.h[level], 1};
        vkd.CmdCopyImageToBuffer(st->cmd, img.Handle(), VK_IMAGE_LAYOUT_GENERAL,
                                 st->readback.buffer, 1, &region);
        img.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    }
    if (!run_cmd_sync(st, queue, queue_mutex)) return false;

    const auto* read_base = static_cast<const uint8_t*>(st->readback.mapped);
    for (int level = 0; level < NPU_FG_LEVELS; ++level) {
        inputs.mip[level] = read_base + mip_off[level];
    }

    /* 2. Prepare double-buffered host-visible upload bank for NPU motion outputs. */
    lsfg::LsfgImage* outs[3] = {&chain->MotionImage(), &chain->DetailImage1(), &chain->DetailImage2()};
    const VkExtent2D motion_extent = outs[0]->Extent();
    const size_t texels = size_t(motion_extent.width) * motion_extent.height;
    const VkDeviceSize one_image_bytes = VkDeviceSize(texels) * 4u * sizeof(uint16_t);
    const VkDeviceSize stride = align16(one_image_bytes);
    const VkDeviceSize bank_bytes = stride * 3u * NPU_FG_MAX_GENS;

    const uint64_t frame_count = vkr_lsfg_count_for_npu(lsfg);
    const size_t bank = static_cast<size_t>(frame_count % NPU_UPLOAD_BANKS);
    if (!ensure_staging(device, bank_bytes, &st->upload[bank])) return false;

    auto* upload_base = static_cast<uint8_t*>(st->upload[bank].mapped);
    NpuFgMotion motion{};
    motion.ow = motion_extent.width;
    motion.oh = motion_extent.height;
    for (int g = 0; g < NPU_FG_MAX_GENS; ++g) {
        for (int i = 0; i < 3; ++i) {
            motion.image[g][i] = reinterpret_cast<uint16_t*>(
                upload_base + (size_t(g) * 3u + size_t(i)) * size_t(stride));
        }
    }

    const int ng = std::clamp(generations, 1, static_cast<int>(NPU_FG_MAX_GENS));
    const NpuFgEstimateResult est =
        npu_fg_estimate(&inputs, &motion, static_cast<uint32_t>(frame_count), ng);
    if (est != NPU_FG_EST_READY || !npu_fg_active()) {
        return false;
    }

    /* 3. One-time exact same-frame parity check: run GPU gamma+delta for THIS exact frame & gen 0
     *    (alpha/beta from DispatchShared are already fresh in VRAM) and compare against NPU gen 0. */
    if (!npu_fg_output_ready()) {
        if (!ensure_staging(device, one_image_bytes, &st->parity)) return false;
        if (!begin_cmd(st)) return false;
        chain->DispatchMotionOnly(st->cmd, frame_count, static_cast<size_t>(ng), 0);

        VkImageMemoryBarrier pb{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        pb.oldLayout = outs[0]->Layout();
        pb.newLayout = VK_IMAGE_LAYOUT_GENERAL;
        pb.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        pb.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        pb.image = outs[0]->Handle();
        pb.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        pb.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        pb.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
        vkd.CmdPipelineBarrier(st->cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                               VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 1, &pb);
        VkBufferImageCopy region{};
        region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        region.imageExtent = {motion.ow, motion.oh, 1};
        vkd.CmdCopyImageToBuffer(st->cmd, outs[0]->Handle(), VK_IMAGE_LAYOUT_GENERAL,
                                 st->parity.buffer, 1, &region);
        outs[0]->SetLayout(VK_IMAGE_LAYOUT_GENERAL);

        const bool copied = run_cmd_sync(st, queue, queue_mutex);
        const bool ok = copied && npu_fg_parity_ok(
            motion.image[0][0], static_cast<const uint16_t*>(st->parity.mapped),
            static_cast<uint32_t>(texels));
        free_staging(vk_device, &st->parity);
        if (!ok) return false;

        npu_fg_set_output_ready(true);
        /* This verification frame still finishes on the GPU path; next frame takes NPU output live. */
        return false;
    }

    /* 4. Steady-state active NPU frame: motion images are already in st->upload[bank];
     *    vkr_lsfg_generate_into records the Buffer->Image copies directly into the main cmdbuf! */
    st->active_bank = bank;
    st->upload_stride = stride;
    st->upload_ow = motion.ow;
    st->upload_oh = motion.oh;
    st->ready_sets = motion.sets;
    vkr_lsfg_set_npu_frame_ready(lsfg, true, motion.sets);
    return true;
}
