package dev.lavaflow.minecraft.blur;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.resource.ResourceDescriptor;

/**
 * 半分辨率界面模糊内部目标的描述符：只有颜色附件，且每帧不做清除。
 *
 * <p>原版 {@code RenderTargetDescriptor(..., useDepth, clearColor, format)} 在 26.2 会无条件
 * 在 {@code prepare()} 里清颜色（带深度时连深度一起清），而且 {@code useDepth=false} 也没法跳过
 * 颜色清除。模糊链的每一份后处理都铺满整个目标，上一帧内容在采样前就被完整覆盖，清屏纯属浪费。
 * 这里用无操作 {@code prepare()}，并只分配 RGBA8 颜色附件（模糊 shader 不读写深度）。
 */
public final class BlurTargetDescriptor implements ResourceDescriptor<RenderTarget> {
    private final int width;
    private final int height;

    public BlurTargetDescriptor(int width, int height) {
        this.width = width;
        this.height = height;
    }

    @Override
    public RenderTarget allocate() {
        return new TextureTarget(null, width, height, false, GpuFormat.RGBA8_UNORM);
    }

    @Override
    public void prepare(RenderTarget target) {
        // 每个通道都会重写整张颜色目标，不需要每帧清屏。
    }

    @Override
    public void free(RenderTarget target) {
        target.destroyBuffers();
    }

    @Override
    public boolean canUsePhysicalResource(ResourceDescriptor<?> other) {
        return other instanceof BlurTargetDescriptor descriptor
                && descriptor.width == width && descriptor.height == height;
    }
}
