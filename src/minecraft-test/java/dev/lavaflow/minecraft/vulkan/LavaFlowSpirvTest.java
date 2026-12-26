package dev.lavaflow.minecraft.vulkan;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Tests the SPIR-V version handling that lets older devices consume the SPIR-V 1.5 modules the 26.3/26.4
 * frontend compiles: the header version is lowered and, below SPIR-V 1.4, OpEntryPoint interface lists are
 * normalized to Input/Output variables only.
 *
 * <p>These tests build synthetic modules: a real one is not needed to prove which words are rewritten,
 * that the rest survives, and that a module the device already accepts is passed through by reference.
 */
class LavaFlowSpirvTest {
    private static final int MAGIC = 0x07230203;
    private static final int GENERATOR = 0x00080007;
    private static final int BOUND = 42;
    private static final int SCHEMA = 0;
    /** Magic, version, generator, bound, schema, then one instruction word. */
    private static final int WORDS = 6;

    private static final int OP_VARIABLE = 59;
    private static final int OP_ENTRY_POINT = 15;
    private static final int INPUT = 10;
    private static final int UNIFORM_CONSTANT = 11;
    private static final int OUTPUT = 12;
    private static final int UNIFORM = 13;

    @BeforeEach
    void clearOverride() {
        System.clearProperty("lavaflow.noSpirvDowngrade");
    }

    private static ByteBuffer module(int version) {
        ByteBuffer module = ByteBuffer.allocateDirect(WORDS * 4).order(ByteOrder.LITTLE_ENDIAN);
        module.putInt(MAGIC).putInt(version).putInt(GENERATOR).putInt(BOUND).putInt(SCHEMA).putInt(0x00010001);
        module.flip();
        return module;
    }

    private static ByteBuffer rawModule(int version, int... bodyWords) {
        ByteBuffer module = ByteBuffer.allocateDirect((5 + bodyWords.length) * 4).order(ByteOrder.LITTLE_ENDIAN);
        module.putInt(MAGIC).putInt(version).putInt(GENERATOR).putInt(BOUND).putInt(SCHEMA);
        for (int word : bodyWords) module.putInt(word);
        module.flip();
        return module;
    }

    /**
     * A module with one entry point that lists four global variables in its SPIR-V 1.5 interface list,
     * plus the four OpVariable declarations after it (the normal logical layout) and a trailing instruction.
     */
    private static ByteBuffer interfaceModule(int version) {
        return rawModule(version,
                // OpEntryPoint: model=4, id=20, name="main", interface=10,11,12,13 (9 words).
                (9 << 16) | OP_ENTRY_POINT, 4, 20, 0x6e69616d, 0, INPUT, UNIFORM_CONSTANT, OUTPUT, UNIFORM,
                // Four OpVariables with storage classes Input, UniformConstant, Output, Uniform.
                (4 << 16) | OP_VARIABLE, 1, INPUT, 1,
                (4 << 16) | OP_VARIABLE, 1, UNIFORM_CONSTANT, 0,
                (4 << 16) | OP_VARIABLE, 1, OUTPUT, 3,
                (4 << 16) | OP_VARIABLE, 1, UNIFORM, 2,
                // OpTypeVoid, to prove the trailing instruction survives.
                (2 << 16) | 19, 30);
    }

    private static int countInstructions(ByteBuffer module, int opcode) {
        ByteBuffer m = module.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int count = 0;
        int offset = 20;
        while (offset + 4 <= m.limit()) {
            int first = m.getInt(offset);
            int wordCount = first >>> 16;
            if (wordCount == 0 || offset + wordCount * 4 > m.limit()) break;
            if ((first & 0xFFFF) == opcode) count++;
            offset += wordCount * 4;
        }
        return count;
    }

    private static int[] entryPointWords(ByteBuffer module) {
        ByteBuffer m = module.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int offset = 20;
        while (offset + 4 <= m.limit()) {
            int first = m.getInt(offset);
            int wordCount = first >>> 16;
            if (wordCount == 0 || offset + wordCount * 4 > m.limit()) return null;
            if ((first & 0xFFFF) == OP_ENTRY_POINT) {
                int[] words = new int[wordCount];
                for (int i = 0; i < wordCount; i++) words[i] = m.getInt(offset + i * 4);
                return words;
            }
            offset += wordCount * 4;
        }
        return null;
    }

    @Test void versionOf_readsHeaderWord() {
        assertEquals(LavaFlowSpirv.VERSION_1_5, LavaFlowSpirv.versionOf(module(LavaFlowSpirv.VERSION_1_5)));
        assertEquals(LavaFlowSpirv.VERSION_1_3, LavaFlowSpirv.versionOf(module(LavaFlowSpirv.VERSION_1_3)));
    }

    @Test void versionOf_rejectsTruncatedAndForeignBuffers() {
        assertEquals(0, LavaFlowSpirv.versionOf(null));
        assertEquals(0, LavaFlowSpirv.versionOf(ByteBuffer.allocateDirect(8)));
        ByteBuffer foreign = ByteBuffer.allocateDirect(24).order(ByteOrder.LITTLE_ENDIAN);
        foreign.putInt(0xDEADBEEF).putInt(LavaFlowSpirv.VERSION_1_5).flip();
        assertEquals(0, LavaFlowSpirv.versionOf(foreign));
    }

    @Test void downlevel_lowersVersionAndPreservesEverythingElse() {
        ByteBuffer original = module(LavaFlowSpirv.VERSION_1_5);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer lowered = LavaFlowSpirv.downlevel(stack, original, LavaFlowSpirv.VERSION_1_3);
            assertNotSame(original, lowered, "a downgraded module must be a copy, not the caller's buffer");
            assertEquals(LavaFlowSpirv.VERSION_1_3, LavaFlowSpirv.versionOf(lowered));
            assertEquals(WORDS * 4, lowered.remaining(), "the module must keep its length");
            ByteBuffer before = original.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer after = lowered.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            for (int word = 2; word < WORDS; word++) {
                assertEquals(before.getInt(word * 4), after.getInt(word * 4), "word " + word + " must survive");
            }
            assertEquals(MAGIC, after.getInt(0), "the magic must survive");
            assertEquals(LavaFlowSpirv.VERSION_1_5, before.getInt(4), "the caller's buffer must not be modified");
        }
    }

    @Test void downlevel_stripsNonInterfaceVariablesBelowSpirv14() {
        for (int target : new int[] {LavaFlowSpirv.VERSION_1_0, LavaFlowSpirv.VERSION_1_1,
                LavaFlowSpirv.VERSION_1_2, LavaFlowSpirv.VERSION_1_3}) {
            ByteBuffer original = interfaceModule(LavaFlowSpirv.VERSION_1_5);
            int originalBytes = original.remaining();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                ByteBuffer lowered = LavaFlowSpirv.downlevel(stack, original, target);
                assertEquals(target, LavaFlowSpirv.versionOf(lowered));
                int[] entryPoint = entryPointWords(lowered);
                assertNotNull(entryPoint, "entry point must survive");
                // 5 header words (opcode/model/id/name+/0) + Input + Output.
                assertEquals(7, entryPoint.length, "uniform variables must leave the interface list");
                assertEquals(4, entryPoint[1]);
                assertEquals(20, entryPoint[2]);
                assertEquals(0x6e69616d, entryPoint[3]);
                assertEquals(0, entryPoint[4]);
                assertEquals(INPUT, entryPoint[5]);
                assertEquals(OUTPUT, entryPoint[6]);
                assertEquals(originalBytes - 8, lowered.remaining(),
                        "only the two non-Input/Output interface ids are removed");
                assertEquals(4, countInstructions(lowered, OP_VARIABLE),
                        "variable declarations themselves must be preserved");
                assertEquals(1, countInstructions(lowered, 19),
                        "instructions after the entry point must be preserved");
                assertEquals(LavaFlowSpirv.VERSION_1_5, LavaFlowSpirv.versionOf(original));
                assertEquals(originalBytes, original.remaining());

                // Negative control: all four ids are present before lowering.
                assertEquals(9, entryPointWords(original).length);
            }
        }
    }

    @Test void downlevel_keepsInterfaceListAtSpirv14AndAbove() {
        ByteBuffer original = interfaceModule(LavaFlowSpirv.VERSION_1_6);
        int originalBytes = original.remaining();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer lowered = LavaFlowSpirv.downlevel(stack, original, LavaFlowSpirv.VERSION_1_5);
            assertEquals(LavaFlowSpirv.VERSION_1_5, LavaFlowSpirv.versionOf(lowered));
            int[] entryPoint = entryPointWords(lowered);
            assertNotNull(entryPoint);
            assertEquals(9, entryPoint.length, "SPIR-V 1.4+ still lists every global variable");
            assertEquals(UNIFORM_CONSTANT, entryPoint[6]);
            assertEquals(UNIFORM, entryPoint[8]);
            assertEquals(originalBytes, lowered.remaining());
        }
    }

    @Test void downlevel_toleratesMalformedInstructions() {
        // First instruction claims 2 words but only one is present.
        ByteBuffer malformed = rawModule(LavaFlowSpirv.VERSION_1_5, (2 << 16) | OP_ENTRY_POINT);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer lowered = LavaFlowSpirv.downlevel(stack, malformed, LavaFlowSpirv.VERSION_1_0);
            assertNotSame(malformed, lowered);
            assertEquals(LavaFlowSpirv.VERSION_1_0, LavaFlowSpirv.versionOf(lowered));
            assertEquals(malformed.remaining(), lowered.remaining(), "malformed module is only header-lowered");
        }
    }

    @Test void downlevel_passesThroughWhenAlreadySupported() {
        ByteBuffer supported = module(LavaFlowSpirv.VERSION_1_3);
        ByteBuffer newer = module(LavaFlowSpirv.VERSION_1_6);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            assertSame(supported, LavaFlowSpirv.downlevel(stack, supported, LavaFlowSpirv.VERSION_1_3));
            assertSame(newer, LavaFlowSpirv.downlevel(stack, newer, LavaFlowSpirv.VERSION_1_6));

            // A device below the module's version still gets a lowered copy, so the boundary is inclusive
            // on the supported side only.
            ByteBuffer lowered = LavaFlowSpirv.downlevel(stack, newer, LavaFlowSpirv.VERSION_1_0);
            assertNotSame(newer, lowered);
            assertEquals(LavaFlowSpirv.VERSION_1_0, LavaFlowSpirv.versionOf(lowered));
        }
    }

    @Test void downlevel_ignoresUnrecognisedModules() {
        ByteBuffer foreign = ByteBuffer.allocateDirect(24).order(ByteOrder.LITTLE_ENDIAN);
        foreign.putInt(0xDEADBEEF).putInt(LavaFlowSpirv.VERSION_1_5).flip();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            assertSame(foreign, LavaFlowSpirv.downlevel(stack, foreign, LavaFlowSpirv.VERSION_1_0));
        }
    }

    @Test void downlevel_honoursEscapeHatch() {
        ByteBuffer module = module(LavaFlowSpirv.VERSION_1_5);
        System.setProperty("lavaflow.noSpirvDowngrade", "true");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            assertSame(module, LavaFlowSpirv.downlevel(stack, module, LavaFlowSpirv.VERSION_1_3));
        } finally {
            System.clearProperty("lavaflow.noSpirvDowngrade");
        }
    }

    @Test void describe_rendersVersionsReadably() {
        assertEquals("1.5", LavaFlowSpirv.describe(LavaFlowSpirv.VERSION_1_5));
        assertEquals("1.3", LavaFlowSpirv.describe(LavaFlowSpirv.VERSION_1_3));
        assertEquals("unknown", LavaFlowSpirv.describe(0));
    }
}
