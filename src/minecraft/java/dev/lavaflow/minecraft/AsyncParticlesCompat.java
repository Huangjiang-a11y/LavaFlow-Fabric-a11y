package dev.lavaflow.minecraft;

import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import fun.qu_an.minecraft.asyncparticles.client.core.backend.VkCommands;

/**
 * Support code for {@code AsyncParticlesVulkanBackendMixin}.
 *
 * <p>Kept out of the mixin class on purpose: ordinary members of a {@code @Mixin} class are merged into
 * the target class, and the target here is a third-party mod's {@code Backends}. Only the injector
 * itself belongs there; everything else lives here, where it is also reachable from tests.
 *
 * <p>AsyncParticles is a {@code compileOnly} dependency ({@code maven.modrinth:asyncparticles}, version
 * pinned in {@code gradle.properties}), so {@code VkCommands.Unsupported} is created as a type. The
 * previous version reflected on {@code "fun.qu_an...VkCommands"}, enumerated its nested classes and
 * searched for a no-arg constructor, because a string was the only way to reach a class that was not on
 * the classpath. That bought nothing: the shape was pinned by a comment naming the version it had been
 * checked against, and a mismatch surfaced as a log line at runtime instead of a build failure. Now
 * either the nested class exists with an accessible constructor or the build stops.
 *
 * <p>The one risk this trades for is loading a class that is absent, and that is bounded by the only
 * caller: {@link #unsupportedVkCaps()} is called from a {@code @Pseudo} mixin, which Mixin applies only
 * when AsyncParticles is installed. Nothing in this class's signatures names an AsyncParticles type —
 * the return is {@code Object}, because {@code CallbackInfoReturnable.setReturnValue} takes one anyway.
 */
public final class AsyncParticlesCompat {
    private static final System.Logger LOGGER = System.getLogger("LavaFlow");

    private AsyncParticlesCompat() {}

    /**
     * Returns whether {@code device} is Mojang's own Vulkan device, in which case AsyncParticles' original
     * detection logic is correct and must be left alone.
     *
     * <p>Unknown backends answer {@code false}: the one thing AsyncParticles would do with the result is
     * cast it to {@link VulkanDevice}, which cannot succeed for anything LavaFlow registered.
     */
    public static boolean isMojangVulkanDevice(GpuDevice device) {
        return LavaFlowDevices.backendOf(device) instanceof VulkanDevice;
    }

    /**
     * Records that the guard is about to take effect.
     *
     * <p>Without this the guard is invisible when it works: every other message in this class reports a
     * failure, so a run where the guard fired and a run where AsyncParticles never asked look identical
     * in a device log. The two call for different investigations, and this line is what separates them.
     *
     * <p>It also states the consequence where someone reading a log will find it: particles run on the
     * CPU. That is a deliberate trade, not a fault, and it should not have to be re-derived from the
     * source by whoever reads this next.
     */
    public static void reportGuardFired(GpuDevice device) {
        LOGGER.log(System.Logger.Level.INFO, guardFiredMessage(device));
    }

    /**
     * The line {@link #reportGuardFired} logs. Built by concatenation instead of a {@code {0}} parameter,
     * and that is not a style preference.
     *
     * <p>{@code java.text.MessageFormat} treats an apostrophe as the start of a quoted section. A message
     * containing "Mojang's" plus a placeholder therefore leaves the quote open, and the placeholder is
     * logged verbatim: the device name silently never appears, while the line itself still prints and
     * looks plausible. That is exactly how this message first shipped. Keeping it parameterless selects
     * the overload that performs no formatting at all, so the apostrophe is just a character.
     */
    static String guardFiredMessage(GpuDevice device) {
        return "AsyncParticles asked for Vulkan caps on a backend that is not Mojang's Vulkan device ("
                + (device == null ? "null device" : device.getClass().getSimpleName())
                + "); answering unsupported, so particles stay on the CPU path";
    }

    /**
     * Returns a {@code VkCommands} instance that reports no Vulkan acceleration.
     *
     * <p>AsyncParticles treats that as "this backend cannot do GPU particles" and stays on its CPU path,
     * which is the outcome the guard exists to produce. {@code Unsupported} answers
     * {@code isSupported() == false} with both capability flags false, so nothing else has to be set.
     */
    public static Object unsupportedVkCaps() {
        return new VkCommands.Unsupported();
    }
}
