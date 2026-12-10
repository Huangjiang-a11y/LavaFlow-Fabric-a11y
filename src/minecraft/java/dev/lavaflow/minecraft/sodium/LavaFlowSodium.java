package dev.lavaflow.minecraft.sodium;

import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassBackend;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.lavaflow.minecraft.sodium.mixin.GpuDeviceBackendAccessor;
import dev.lavaflow.minecraft.sodium.mixin.RenderPassBackendAccessor;
import dev.lavaflow.minecraft.vulkan.LavaFlowDevice;
import dev.lavaflow.minecraft.vulkan.LavaFlowPushConstants;
import dev.lavaflow.minecraft.vulkan.LavaFlowVulkanPass;
import net.caffeinemc.mods.sodium.client.gpu.device.backend.DrawBackend;
import net.caffeinemc.mods.sodium.client.gpu.device.context.DrawContext;

/**
 * Sodium compatibility support.
 *
 * <p>Sodium selects its terrain backend by testing whether the backend behind the current Blaze3D
 * device is Mojang's own {@code VulkanDevice}. LavaFlow is a different backend, so Sodium would
 * otherwise fall back to its OpenGL path, which cannot run on a Vulkan-only device. This class
 * supplies the one fact Sodium cannot determine for itself: whether the device it is running on is
 * LavaFlow's.
 *
 * <p>Nothing else is required. Sodium issues its terrain draws through the Blaze3D render-pass API
 * ({@code multiDrawIndexed} / {@code drawIndexedIndirect}) and declares its own push-constant size on
 * the pipeline it builds, so it never needs a Vulkan command buffer, pipeline layout or descriptor
 * set from the backend. Earlier Sodium releases did, which is why the compatibility layer used to
 * hand those over and reserve a push-constant range; both mechanisms are gone and have been removed.
 *
 * <p>Both multi-draw forms are advertised by {@code LavaFlowDevice}: the interleaved one is reported
 * as available because LavaFlow emulates it with core commands, so Sodium normally picks
 * {@code VK_MULTIDRAW} here and {@link #drawBackend()} is only the fallback for its OpenGL
 * conclusion.
 */
public final class LavaFlowSodium {
    private static final System.Logger LOGGER = System.getLogger("LavaFlow");
    /** Last path reported, so the choice is logged once instead of on every selection. */
    private static DrawBackend reported;
    private static volatile boolean installed;

    private LavaFlowSodium() {}

    /** Returns whether Blaze3D is currently driving the LavaFlow backend. */
    public static boolean isLavaFlowDevice() {
        GpuDevice device = RenderSystem.getDevice();
        if (device == null) return false;
        return ((GpuDeviceBackendAccessor) device).lavaflow$backend() instanceof LavaFlowDevice;
    }

    /**
     * Reserves the push-constant range Sodium's terrain shaders declare.
     *
     * <p>Sodium's chunk shaders take the region offset, section time, and region id through a
     * {@code push_constant} block when compiled for Vulkan. Minecraft's own backend reserves that
     * range with a mixin on its pipeline compiler; LavaFlow reserves it through its push-constant
     * provider instead. Called during Sodium's backend selection, which happens when the chunk
     * renderer is constructed and therefore before any Sodium pipeline is compiled.
     */
    public static synchronized void install() {
        if (installed) return;
        installed = true;
        int range = DrawContext.PUSH_CONSTANT_RANGE;
        LavaFlowPushConstants.setProvider(pipeline ->
                pipeline.getLocation().getNamespace().contains("sodium") ? range : 0);
        LOGGER.log(System.Logger.Level.INFO,
                "Sodium compatibility active: reserving {0} push-constant bytes for Sodium pipelines", range);
    }

    /**
     * Picks the Sodium draw path for LavaFlow, for the case where Sodium itself concluded OpenGL.
     *
     * <p>Mirrors Sodium's own order so the two agree: the interleaved form first, because it lets
     * Sodium pack draws into a plain CPU array instead of an indirect-parameter buffer the tile-based
     * GPU would have to read back once per draw; indirect second. LavaFlow advertises both, so the
     * second branch is a safety net rather than a path we expect to take.
     */
    public static DrawBackend drawBackend() {
        GpuDevice device = RenderSystem.getDevice();
        if (device == null) return DrawBackend.VK_INDIRECT;

        var features = device.getDeviceInfo().features();
        DrawBackend backend;
        if (features.multiDrawDirectInterleaved()) {
            backend = DrawBackend.VK_MULTIDRAW;
        } else if (features.multiDrawIndirect()) {
            backend = DrawBackend.VK_INDIRECT;
        } else {
            LOGGER.log(System.Logger.Level.ERROR,
                    "Sodium asked for a Vulkan draw path, but LavaFlow reported neither an interleaved "
                            + "nor an indirect multi-draw; falling back to indirect, terrain draws may fail");
            backend = DrawBackend.VK_INDIRECT;
        }
        if (backend != reported) {
            reported = backend;
            LOGGER.log(System.Logger.Level.INFO, "Sodium draw path: {0}", backend);
        }
        return backend;
    }

    /**
     * Returns the Vulkan handles of {@code pass}, or {@code null} when it is not a LavaFlow pass.
     */
    public static LavaFlowVulkanPass asLavaFlowPass(RenderPass pass) {
        if (pass == null) return null;
        RenderPassBackend backend = ((RenderPassBackendAccessor) pass).lavaflow$backend();
        return backend instanceof LavaFlowVulkanPass vulkanPass ? vulkanPass : null;
    }
}
