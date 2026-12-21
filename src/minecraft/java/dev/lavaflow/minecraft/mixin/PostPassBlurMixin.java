package dev.lavaflow.minecraft.mixin;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.lavaflow.minecraft.blur.BlurPassScale;
import net.minecraft.client.renderer.PostPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 半分辨率界面模糊下，把读半尺寸输入纹理的通道写进 {@code SamplerInfo} 的 InSize 放大一倍。
 *
 * <p>{@code box_blur} 用 {@code oneTexel = 1.0 / InSize} 算采样步长，半径取全局
 * {@code MenuBlurRadius}。输入降到 1/2 尺寸后 InSize 也减半，同样的半径在屏幕上会宽一倍；
 * 把 InSize 报回全分辨率尺寸，采样步长回到 1 屏幕像素，半径与原版一致。
 * 只由 {@code PostChainBlurMixin} 在校验过原版 blur 链后按通道设置，其余后处理链不受影响。
 */
@Mixin(PostPass.class)
abstract class PostPassBlurMixin implements BlurPassScale {
    @Unique
    private boolean lavaflow$scaleInSize;

    @Override
    public void lavaflow$setScaleInSize(boolean scale) {
        this.lavaflow$scaleInSize = scale;
    }

    @Override
    public boolean lavaflow$scaleInSize() {
        return this.lavaflow$scaleInSize;
    }

    @Redirect(method = "lambda$addToFrame$1",
            at = @At(value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/textures/GpuTextureView;getWidth(I)I"))
    private int lavaflow$inWidth(GpuTextureView view, int mip) {
        int width = view.getWidth(mip);
        return lavaflow$scaleInSize ? width * 2 : width;
    }

    @Redirect(method = "lambda$addToFrame$1",
            at = @At(value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/textures/GpuTextureView;getHeight(I)I"))
    private int lavaflow$inHeight(GpuTextureView view, int mip) {
        int height = view.getHeight(mip);
        return lavaflow$scaleInSize ? height * 2 : height;
    }
}
