package dev.lavaflow.minecraft.mixin;

/** {@code PostPassBlurMixin} 暴露给 {@code PostChainBlurMixin} 的 InSize 放大开关。 */
public interface BlurPassScale {
    void lavaflow$setScaleInSize(boolean scale);

    boolean lavaflow$scaleInSize();
}
