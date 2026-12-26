package dev.lavaflow.minecraft.vulkan;

import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/**
 * SPIR-V module compatibility for devices older than the frontend's compilation target.
 *
 * <p>Minecraft 26.3 compiles every shader on the frontend with a hard-coded
 * {@code shaderc_env_version_vulkan_1_2} target and never overrides the SPIR-V version, so shaderc emits
 * SPIR-V 1.5 modules. A Vulkan 1.1 device without {@code VK_KHR_spirv_1_4} accepts at most SPIR-V 1.3:
 * {@code vkCreateShaderModule} takes the module without complaint, but the first
 * {@code vkCreateGraphicsPipelines} that consumes it fails with {@code VK_ERROR_INITIALIZATION_FAILED}.
 *
 * <p>26.2 did not hit this because LavaFlow compiled its own shaders and pinned the target to
 * {@code vulkan_1_1} / SPIR-V 1.3. The backend cannot set shaderc options, so the only place left to
 * correct the mismatch is the module itself. Lowering the 4-byte version word to what the device accepts
 * is sound as long as the module uses no instruction introduced after the target version, which holds for
 * the GLSL the frontend feeds us — the version word reflects the target environment, not the instructions
 * the shader actually needs.
 *
 * <p>There is one format difference the version word alone does not cover. SPIR-V 1.4 changed
 * {@code OpEntryPoint}'s interface list from "Input/Output variables only" to "all global variables".
 * A 1.5 module therefore lists its Uniform, UniformConstant and PushConstant variables there; lowering
 * only the header to 1.3 or 1.0 leaves a module that violates the older rule. Drivers that ignore the
 * extra ids happened to tolerate it, but strict ones reject the pipeline. When lowering below SPIR-V 1.4
 * this class also removes the non-Input/Output ids from every {@code OpEntryPoint} interface list, which
 * is the representation those versions require.
 *
 * <p>On devices that already accept the module the bytes are passed through untouched, so capable devices
 * are unaffected.
 *
 * <p>The downgrade can be disabled with {@code -Dlavaflow.noSpirvDowngrade=true}, which is only useful
 * for bisecting a suspected downgrade problem.
 */
final class LavaFlowSpirv {
    /** SPIR-V version words: header word 1 encodes {@code 0x0001_MMmm_00}. */
    static final int VERSION_1_0 = 0x00010000;
    static final int VERSION_1_1 = 0x00010100;
    static final int VERSION_1_2 = 0x00010200;
    static final int VERSION_1_3 = 0x00010300;
    static final int VERSION_1_4 = 0x00010400;
    static final int VERSION_1_5 = 0x00010500;
    static final int VERSION_1_6 = 0x00010600;

    private static final int MAGIC = 0x07230203;
    /** Five 32-bit header words: magic, version, generator, bound, schema. */
    private static final int HEADER_BYTES = 20;
    private static final int VERSION_OFFSET = 4;

    /** OpEntryPoint = 15, OpVariable = 59 in the unified SPIR-V grammar. */
    private static final int OP_ENTRY_POINT = 15;
    private static final int OP_VARIABLE = 59;
    /** StorageClass Input = 1, Output = 3; only these belong in a pre-1.4 interface list. */
    private static final int STORAGE_CLASS_INPUT = 1;
    private static final int STORAGE_CLASS_OUTPUT = 3;

    private LavaFlowSpirv() {}

    /**
     * The SPIR-V version word of {@code module}, or {@code 0} when the buffer is not a little-endian
     * SPIR-V module (too short, or the magic does not match). Callers treat {@code 0} as "not recognised"
     * and hand the module through unchanged rather than guessing at its layout.
     */
    static int versionOf(ByteBuffer module) {
        if (module == null || module.remaining() < HEADER_BYTES) return 0;
        ByteBuffer words = module.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int start = words.position();
        if (words.getInt(start) != MAGIC) return 0;
        return words.getInt(start + VERSION_OFFSET);
    }

    /**
     * Returns a module {@code maxVersion} can consume: {@code module} itself when its version is already
     * supported (or unrecognised), otherwise a copy of it with the header version word lowered to
     * {@code maxVersion} and, below SPIR-V 1.4, its entry-point interface lists normalized to the
     * Input/Output-only form those versions require.
     *
     * <p>Every other byte is copied through unchanged, so the instructions, debug info and decorations
     * the frontend generated — including the binding and location decorations the descriptor set layout
     * and pipeline state are built from — are preserved exactly. When a copy is needed it is allocated
     * in its own confined {@link Arena} rather than from {@link org.lwjgl.system.MemoryStack}: the
     * stack has a fixed 64 KiB default budget, and large modules (SGVulkanite's {@code lod_shade} was
     * one) overflowed it with {@code OutOfMemoryError: Out of stack space}. The returned
     * {@link Downleveled} owns that copy and releases it on {@link Downleveled#close()}, so it only has
     * to stay alive for the {@code vkCreateShaderModule} call.
     */
    static Downleveled downlevel(ByteBuffer module, int maxVersion) {
        int version = versionOf(module);
        if (version == 0 || version <= maxVersion || Boolean.getBoolean("lavaflow.noSpirvDowngrade")) {
            return new Downleveled(module, null);
        }
        ByteBuffer source = module.duplicate();
        int length = source.remaining();
        Arena arena = Arena.ofConfined();
        try {
            ByteBuffer copy = arena.allocate(length).asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
            copy.put(source);
            copy.flip();
            copy.putInt(VERSION_OFFSET, maxVersion);
            if (maxVersion < VERSION_1_4) stripNonInterfaceVariables(copy);
            return new Downleveled(copy, arena);
        } catch (Throwable failure) {
            arena.close();
            throw failure;
        }
    }

    /**
     * Result of {@link #downlevel}: {@link #code()} is the module to hand to
     * {@code vkCreateShaderModule}. Must be closed afterwards so a lowered module's copy is released;
     * a module that was passed through unchanged is borrowed and closing does nothing to it.
     */
    static final class Downleveled implements AutoCloseable {
        private ByteBuffer code;
        private final Arena arena;

        private Downleveled(ByteBuffer code, Arena arena) {
            this.code = code;
            this.arena = arena;
        }

        ByteBuffer code() {
            if (code == null) throw new IllegalStateException("SPIR-V module was already released");
            return code;
        }

        @Override public void close() {
            if (code == null) return;
            code = null;
            if (arena != null) arena.close();
        }
    }

    /**
     * Rewrites every {@code OpEntryPoint} in {@code module} so its interface list only names variables
     * whose storage class is Input or Output. Operates in place on a little-endian copy; leaves the buffer
     * untouched if the instruction stream is malformed.
     */
    private static void stripNonInterfaceVariables(ByteBuffer module) {
        int length = module.limit();
        if (length < HEADER_BYTES || (length % 4) != 0) return;

        // OpVariable declarations follow OpEntryPoint in the logical layout, so collect storage classes
        // first and rewrite the entry points in a second pass.
        Map<Integer, Integer> storageById = new HashMap<>();
        int offset = HEADER_BYTES;
        while (offset + 4 <= length) {
            int first = module.getInt(offset);
            int wordCount = first >>> 16;
            if (wordCount == 0 || offset + wordCount * 4 > length) return;
            if ((first & 0xFFFF) == OP_VARIABLE && wordCount >= 4) {
                storageById.put(module.getInt(offset + 8), module.getInt(offset + 12));
            }
            offset += wordCount * 4;
        }
        if (storageById.isEmpty()) return;

        int read = HEADER_BYTES;
        int write = HEADER_BYTES;
        while (read < length) {
            int first = module.getInt(read);
            int wordCount = first >>> 16;
            int opcode = first & 0xFFFF;
            int next = read + wordCount * 4;
            if (opcode != OP_ENTRY_POINT) {
                copyWords(module, read, write, wordCount);
                write += wordCount * 4;
                read = next;
                continue;
            }
            // OpEntryPoint: Execution Model, Entry Point id, null-terminated name, interface ids.
            int cursor = read + 12;
            while (cursor < next && module.getInt(cursor) != 0) cursor += 4;
            if (cursor >= next) {
                // Malformed entry point (unterminated name): pass it through unchanged.
                copyWords(module, read, write, wordCount);
                write += wordCount * 4;
                read = next;
                continue;
            }
            int interfaceStart = cursor + 4;
            int headerWords = (interfaceStart - read) / 4;
            copyWords(module, read, write, headerWords);
            int out = write + headerWords * 4;
            int kept = 0;
            for (int p = interfaceStart; p < next; p += 4) {
                int id = module.getInt(p);
                Integer storage = storageById.get(id);
                // Unknown ids are kept: a malformed reference is safer left alone than silently dropped.
                if (storage == null || storage == STORAGE_CLASS_INPUT || storage == STORAGE_CLASS_OUTPUT) {
                    module.putInt(out, id);
                    out += 4;
                    kept++;
                }
            }
            int newWordCount = headerWords + kept;
            module.putInt(write, (newWordCount << 16) | OP_ENTRY_POINT);
            write = out;
            read = next;
        }
        module.limit(write);
    }

    /** Copies {@code words} 32-bit words from {@code source} to {@code destination}, handling overlap. */
    private static void copyWords(ByteBuffer module, int source, int destination, int words) {
        if (source == destination) return;
        for (int i = 0; i < words; i++) {
            module.putInt(destination + i * 4, module.getInt(source + i * 4));
        }
    }

    /** Renders a version word for diagnostics, e.g. {@code 0x00010500} as {@code 1.5}. */
    static String describe(int version) {
        if (version == 0) return "unknown";
        return ((version >> 16) & 0xFF) + "." + ((version >> 8) & 0xF);
    }
}
