package dev.lavaflow.minecraft.vulkan;

import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_vertex_shader;

/** Positive and negative controls for the shaderc target chosen for Vulkan 1.0 vs 1.1. */
class LavaFlowShadercTest {
    private static final String VERTEX = "#version 450\nvoid main() { gl_Position = vec4(0.0); }\n";

    private static int compileAndReadVersion(int maxSpirvVersion) {
        ByteBuffer module = LavaFlowShaderc.compile(VERTEX, shaderc_vertex_shader, "target.vert", maxSpirvVersion);
        try {
            ByteBuffer words = module.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(0x07230203, words.getInt(words.position()), "not a SPIR-V module");
            return words.getInt(words.position() + 4);
        } finally {
            MemoryUtil.memFree(module);
        }
    }

    @Test
    void vulkan10TargetProducesSpirv10AndVulkan11TargetProducesSpirv13() {
        assertEquals(0x00010000, compileAndReadVersion(0x00010000),
                "Vulkan 1.0 目标必须产出 SPIR-V 1.0");
        assertEquals(0x00010300, compileAndReadVersion(0x00010300),
                "Vulkan 1.1 目标必须保持 SPIR-V 1.3");
        assertNotEquals(compileAndReadVersion(0x00010000), compileAndReadVersion(0x00010300));
    }
}
