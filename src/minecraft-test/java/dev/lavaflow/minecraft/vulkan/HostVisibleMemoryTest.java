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
        assertTrue(LavaFlowGpuBuffer.hostVisibleMemory(uniform, true),
                "directWrites 打开时 uniform 缓冲要进 host-visible 内存，否则 writeToBuffer 直写永远不命中");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(uniform, false),
                "directWrites 关闭时 uniform 缓冲仍走 device-local + staging 拷贝，不能改变默认路径");
        assertTrue(LavaFlowGpuBuffer.hostVisibleMemory(
                        GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, false),
                "映射型缓冲不依赖开关，必须一直是 host-visible");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(
                        GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, true),
                "顶点/索引这类设备本地缓冲不能被顺手改成 host-visible，只有 uniform 是实验目标");
    }
}
