package net.caffeinemc.mods.sodium.client.gpu.device.backend;

/**
 * Signature-only stub of Sodium's draw backend selector. Sodium supplies the real enum at runtime;
 * this exists so LavaFlow's compatibility mixins can be compiled without a Sodium artifact.
 *
 * <p>BACKEND was a plain static field here until 0.1.8, while Sodium declares it as a fourth enum
 * constant. Nothing referenced it, so the difference compiled and ran; it became visible only when
 * tools/check_sodium_stub.py compared the stub against a real jar.
 */
public enum DrawBackend {
    OPENGL,
    VK_MULTIDRAW,
    VK_INDIRECT,
    BACKEND;

    private static DrawBackend chooseBackend() {
        throw new AssertionError("Sodium stub");
    }
}
