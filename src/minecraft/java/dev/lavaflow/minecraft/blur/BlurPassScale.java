package dev.lavaflow.minecraft.blur;

/**
 * {@code PostPassBlurMixin} 暴露给 {@code PostChainBlurMixin} 的 InSize 放大开关。
 *
 * <p>接口必须放在 mixin 包之外：目标类注入后的字节码直接引用它，若它位于
 * {@code dev.lavaflow.minecraft.mixin.*}（已声明的 mixin 包）里，Mixin 会以
 * "cannot be referenced directly" 拒绝变换整个目标类。
 */
public interface BlurPassScale {
    void lavaflow$setScaleInSize(boolean scale);

    boolean lavaflow$scaleInSize();
}
