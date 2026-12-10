package dev.lavaflow.minecraft.sodium.mixin;

import dev.lavaflow.minecraft.sodium.LavaFlowSodium;
import net.caffeinemc.mods.sodium.client.gpu.device.backend.DrawBackend;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Corrects the one step of Sodium's draw-backend selection that cannot be right for a foreign
 * Vulkan backend, and leaves the rest of it intact.
 *
 * <p>Sodium decides by asking whether the backend behind the current device is Mojang's own
 * {@code VulkanDevice}. Through 0.9.4 that is {@code GpuDeviceAccessor.sodium$getBackend()
 * instanceof VulkanDevice}: true only for Mojang's backend, false for LavaFlow and for OpenGL. So
 * LavaFlow always lands on the OpenGL conclusion while the device it is running on has no OpenGL at
 * all.
 *
 * <p>The previous version injected at {@code HEAD} and replaced the whole decision with its own copy
 * of the feature test. That worked, but it duplicated Sodium's logic — and Sodium's logic moves:
 * 0.9.4 added the {@code multiDrawDirectInterleaved} check ahead of the indirect one, and the
 * copy here would have needed the same edit twice, with the second one forgotten sooner or later.
 *
 * <p>Injecting at {@code RETURN} inverts that: Sodium runs its own selection, and only its OpenGL
 * conclusion — the one that is wrong for a backend that is Vulkan but not {@code VulkanDevice} — is
 * replaced. A Vulkan path Sodium picks on its own, now or in a later release, is passed through
 * untouched.
 *
 * <p>When Sodium fails to find any usable path it throws from inside the method, so no return value
 * exists and this injection never runs; {@link LavaFlowSodium#drawBackend()} is then unreachable,
 * which is the intended reading of "Sodium found nothing".
 */
@Mixin(DrawBackend.class)
abstract class DrawBackendMixin {
    @Inject(method = "chooseBackend", at = @At("RETURN"), cancellable = true)
    private static void lavaflow$replaceOpenGlFallback(CallbackInfoReturnable<DrawBackend> callback) {
        if (callback.getReturnValue() != DrawBackend.OPENGL) return;
        if (!LavaFlowSodium.isLavaFlowDevice()) return;
        // 26.2 的 Sodium 还要从 LavaFlow 借一段 push-constant 区间；26.3/26.4 的 Sodium 自己声明了
        // 尺寸，这一步在那里已经删掉，所以只有本分支保留。必须在任何 Sodium 管线编译之前完成，
        // 而后端选择恰好发生在区块渲染器构造时。
        LavaFlowSodium.install();
        callback.setReturnValue(LavaFlowSodium.drawBackend());
    }
}
