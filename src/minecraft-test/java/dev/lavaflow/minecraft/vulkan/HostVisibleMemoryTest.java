package dev.lavaflow.minecraft.vulkan;

import com.mojang.blaze3d.buffers.GpuBuffer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * directWrites 的实验扩展只把 uniform 缓冲拉进 host-visible 内存：默认路径和其他缓冲类型不能跟着变。
 */
class HostVisibleMemoryTest {

    @Test
    void hostVisibleMemoryCoversMappedBuffersAndOptInUniformBuffersOnly() {
        int uniform = GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST;
        assertTrue(LavaFlowGpuBuffer.hostVisibleMemory(uniform, true, true),
                "directWrites 打开且是统一内存时 uniform 缓冲要进 host-visible 内存，否则 writeToBuffer 直写永远不命中");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(uniform, true, false),
                "非 UMA 设备上 uniform 缓冲必须留在 device-local，避免 GPU 每次都从系统内存读 UBO");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(uniform, false, true),
                "directWrites 关闭时 uniform 缓冲仍走 device-local + staging 拷贝，不能改变默认路径");
        assertTrue(LavaFlowGpuBuffer.hostVisibleMemory(
                        GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, false, false),
                "映射型缓冲不依赖开关和 UMA 判据，必须一直是 host-visible");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(
                        GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, true, true),
                "顶点/索引这类设备本地缓冲不能被顺手改成 host-visible，只有 uniform 是实验目标");
        int allGpuUsages = GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC
                | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_UNIFORM
                | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_INDIRECT_PARAMETERS;
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(allGpuUsages, true, true),
                "带 UNIFORM 位的复合用途块（LavaFlowTransientMemory 的 ALL_GPU_USAGES）必须留在设备本地，"
                        + "不能因为含 UNIFORM 位就整块掉进 host-visible 系统内存");
        assertTrue(LavaFlowGpuBuffer.hostVisibleMemory(
                        GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC, true, true),
                "纯 uniform 用途（带拷贝位）在 UMA 上仍要进 host-visible，保持直写命中");
    }
}
