package dev.lavaflow.minecraft.sodium.mixin;

import dev.lavaflow.minecraft.sodium.LavaFlowSodium;
import net.caffeinemc.mods.sodium.client.gpu.device.backend.DrawBackend;
import net.caffeinemc.mods.sodium.client.gpu.device.context.DrawContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Routes Sodium's terrain rendering onto its Vulkan path when LavaFlow is the active backend.
 *
 * <p>26.2 的 Sodium 没有 chooseBackend 之类的方法：它在 {@code DrawContext} 的静态字段
 * {@code BACKEND} 里、由 {@code <clinit>} 一次性选路，判据是当前设备是否为 Minecraft 自己的
 * {@code VulkanDevice}。LavaFlow 是另一个后端，于是被判成 OPENGL。这里在 {@code <clinit>}
 * 末尾把 {@code BACKEND} 改写成 LavaFlow 能走的那条 Vulkan 路径。
 *
 * <p>26.3 起 Sodium 改成了 chooseBackend，对应注入在 26.3 分支里，两者不能共用。
 */
@Mixin(DrawContext.class)
abstract class DrawBackendMixin {
    @Mutable
    @Accessor("BACKEND")
    static void lavaflow$setBackend(DrawBackend backend) {
        throw new AssertionError();
    }

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void lavaflow$chooseVulkanBackend(CallbackInfo callback) {
        if (!LavaFlowSodium.isLavaFlowDevice()) return;
        LavaFlowSodium.install();
        lavaflow$setBackend(LavaFlowSodium.drawBackend());
    }
}
