package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendOp;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;

import static org.lwjgl.vulkan.VK10.*;

final class LavaFlowVk {
    /**
     * The layout sampled textures are left in: {@code SHADER_READ_ONLY_OPTIMAL}, unless
     * {@code -Dlavaflow.sampledReadOnlyLayout=false} asks for {@code GENERAL} again.
     *
     * <p>This was a default-off experiment in 0.1.7-alpha and became the default in 0.1.8-alpha, on the strength
     * of a real Mali-G76 session with the validation layer on: no findings, nothing visibly wrong, and
     * {@code pass_splits_per_frame=0.00} with {@code barriers_per_frame≈17.4} — the shape this change was expected
     * to break (a texture rendered to and sampled in the same frame, needing transitions both ways) did not
     * appear.
     *
     * <p>What has still not been measured is the same scene on the other layout: the 0.1.7 numbers came from a
     * different world at a different resolution than the 0.1.5 baseline, so the two cannot be subtracted. The
     * opt-out is the way back — one property, no rebuild — and it is also the control for that comparison: run
     * the same spot twice with {@code frameStats} on and compare {@code gpu_ms} (not fps while the framerate is
     * capped).
     *
     * <p>Any value other than "false" (including none at all) means the read-only layout; only an explicit
     * {@code false} turns it off, so a typo cannot silently change the layout.
     */
    private static final boolean SAMPLED_READ_ONLY =
            !"false".equalsIgnoreCase(System.getProperty("lavaflow.sampledReadOnlyLayout", "true"));

    /**
     * 附件一律用 GENERAL 布局（-Dlavaflow.attachmentGeneral=true，默认关，用来量布局转换的代价）。
     *
     * <p>动机：真机 8 区块那局每帧 image 屏障 9～19 条，全是被"写→采样→再写"逼出来的布局转换
     * （图集交接最常见）。GENERAL 同时是合法附件布局和合法采样布局，于是这些转换全部退化成
     * 空操作。代价是驱动可能因此关掉某些压缩路径，所以默认关、只做 A/B。
     */
    private static final boolean ATTACHMENT_GENERAL =
            !"false".equalsIgnoreCase(System.getProperty("lavaflow.attachmentGeneral", "true"));

    static boolean attachmentGeneral() { return ATTACHMENT_GENERAL; }

    /**
     * 直接在 GENERAL 里清屏/回读（默认开；-Dlavaflow.clearGen=false 退回 TDST 往返的老写法）。
     *
     * <p>来历：附件统一 GENERAL 之后，每帧还剩约 2.9 对 GEN↔TRANSFER_DST 往返（清屏老写法的
     * 两趟转换）、1 条 GEN→TSRC（回读）。vkCmdClear*Image 与 vkCmdCopyImageToBuffer 的
     * src/dstLayout 都接受 GENERAL，于是图本来就在 GENERAL 时直接原地清/读，转换消失。
     *
     * <p>这台驱动以前有过"清屏落在旧布局上就静默丢弃"的记录，所以先做过 A/B：
     * 开着跑完全程无花屏、转换计数归零，之后才默认开。要退回老写法，
     * -Dlavaflow.clearGen=false 即可，一行日志里看得见当前是哪种模式。
     */
    private static final boolean CLEAR_GEN =
            !"false".equalsIgnoreCase(System.getProperty("lavaflow.clearGen", "true"));

    static boolean clearGen() { return CLEAR_GEN; }

    static int colorAttachmentLayout() {
        return ATTACHMENT_GENERAL ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    }

    static int depthAttachmentLayout() {
        return ATTACHMENT_GENERAL ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
    }

    /**
     * 图片拷贝的目的布局。附件统一 GENERAL 时，拷贝直接写进 GENERAL，省掉 TRANSFER_DST 的来回转换。
     *
     * <p>真机数据：每帧 image 屏障 6 条，正好等于 3 次上传 × (TRANSFER_DST + 回采样) 两条。
     * GENERAL 是 vkCmdCopyBufferToImage 的合法目的布局，贴图本来也停在 GENERAL，于是整段变成空操作。
     */
    static int copyDstLayout() {
        return ATTACHMENT_GENERAL ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    }

    static int sampledLayout() {
        if (ATTACHMENT_GENERAL) return VK_IMAGE_LAYOUT_GENERAL;
        return SAMPLED_READ_ONLY ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL;
    }

    /** Layout for input attachment descriptors (subpassLoad). Input attachments are read
     *  in the same render pass where they're written as color attachments, so the layout
     *  at the point of subpassLoad is COLOR_ATTACHMENT_OPTIMAL. GENERAL also works but
     *  some drivers validate the layout more strictly for input attachments. */
    /**
     * 输入附件（subpassLoad）在描述符里声明的布局。
     *
     * <p>必须与建渲染通道时 {@code VkAttachmentReference.layout} 写给同一张图的值一致，
     * 否则描述符说的和驱动实际摆放的布局不符——规范上是未定义行为，Mali 不会报错，
     * 只会在 subpassLoad 时读到脏数据。
     *
     * <p>历史上这里取过 GENERAL（任何访问都合法，多数驱动能容忍），后被 85fbbf4 改成
     * COLOR_ATTACHMENT_OPTIMAL 去修手臂空洞——方向错了：COLOR_ATTACHMENT_OPTIMAL 不能用作
     * 输入附件的 reference 布局（只能是 SHADER_READ_ONLY_OPTIMAL 或 GENERAL），于是描述符
     * 与渲染通道那侧（一直写 SHADER_READ_ONLY_OPTIMAL）互相矛盾。现在两侧共用这一个值。
     */
    static int attachmentLayout() { return VK_IMAGE_LAYOUT_GENERAL; }


    private static final int[] FORMATS = {
            9, 10, 16, 17, 23, 24, 37, 38, 70, 71, 77, 78, 84, 85, 91, 92,
            13, 14, 20, 21, 27, 28, 41, 42, 74, 75, 81, 82, 88, 89, 95, 96,
            98, 99, 101, 102, 104, 105, 107, 108, 76, 83, 90, 97, 100, 103,
            106, 109, 64, 68, 122, 126, 130, 129, 124, 127
    };

    private LavaFlowVk() {}

    static int format(GpuFormat format) {
        return FORMATS[format.ordinal()];
    }

    static int aspect(GpuFormat format) {
        int mask = 0;
        if (format.hasColorAspect()) mask |= VK_IMAGE_ASPECT_COLOR_BIT;
        if (format.hasDepthAspect()) mask |= VK_IMAGE_ASPECT_DEPTH_BIT;
        if (format.hasStencilAspect()) mask |= VK_IMAGE_ASPECT_STENCIL_BIT;
        return mask;
    }

    static int textureUsage(int usage, GpuFormat format) {
        int flags = 0;
        if ((usage & 8) != 0) {
            if (format.hasColorAspect()) flags |= VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
            if (format.hasDepthAspect() || format.hasStencilAspect()) flags |= VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
        }
        if ((usage & 4) != 0) flags |= VK_IMAGE_USAGE_SAMPLED_BIT;
        if ((usage & 1) != 0) flags |= VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        if ((usage & 2) != 0) flags |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
        return flags;
    }

    static int bufferUsage(int usage) {
        int flags = 0;
        if ((usage & 8) != 0) flags |= VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        if ((usage & 16) != 0) flags |= VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
        if ((usage & 32) != 0) flags |= VK_BUFFER_USAGE_VERTEX_BUFFER_BIT;
        if ((usage & 64) != 0) flags |= VK_BUFFER_USAGE_INDEX_BUFFER_BIT;
        if ((usage & 128) != 0) flags |= VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
        if ((usage & 256) != 0) flags |= VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT;
        if ((usage & 512) != 0) flags |= VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT;
        return flags == 0 ? VK_BUFFER_USAGE_TRANSFER_SRC_BIT : flags;
    }

    static int addressMode(AddressMode mode) {
        return mode == AddressMode.REPEAT ? VK_SAMPLER_ADDRESS_MODE_REPEAT : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    }

    static int filter(FilterMode mode) {
        return mode == FilterMode.NEAREST ? VK_FILTER_NEAREST : VK_FILTER_LINEAR;
    }

    static int blendFactor(BlendFactor factor) {
        return switch (factor) {
            case CONSTANT_ALPHA -> VK_BLEND_FACTOR_CONSTANT_ALPHA;
            case CONSTANT_COLOR -> VK_BLEND_FACTOR_CONSTANT_COLOR;
            case DST_ALPHA -> VK_BLEND_FACTOR_DST_ALPHA;
            case DST_COLOR -> VK_BLEND_FACTOR_DST_COLOR;
            case ONE -> VK_BLEND_FACTOR_ONE;
            case ONE_MINUS_CONSTANT_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_ALPHA;
            case ONE_MINUS_CONSTANT_COLOR -> VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_COLOR;
            case ONE_MINUS_DST_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
            case ONE_MINUS_DST_COLOR -> VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
            case ONE_MINUS_SRC_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            case ONE_MINUS_SRC_COLOR -> VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
            case SRC_ALPHA -> VK_BLEND_FACTOR_SRC_ALPHA;
            case SRC_ALPHA_SATURATE -> VK_BLEND_FACTOR_SRC_ALPHA_SATURATE;
            case SRC_COLOR -> VK_BLEND_FACTOR_SRC_COLOR;
            case ZERO -> VK_BLEND_FACTOR_ZERO;
        };
    }

    static int blendOp(BlendOp op) {
        return switch (op) {
            case ADD -> VK_BLEND_OP_ADD;
            case SUBTRACT -> VK_BLEND_OP_SUBTRACT;
            case REVERSE_SUBTRACT -> VK_BLEND_OP_REVERSE_SUBTRACT;
            case MIN -> VK_BLEND_OP_MIN;
            case MAX -> VK_BLEND_OP_MAX;
        };
    }

    static int compareOp(CompareOp op) {
        return switch (op) {
            case ALWAYS_PASS -> VK_COMPARE_OP_ALWAYS;
            case LESS_THAN -> VK_COMPARE_OP_LESS;
            case LESS_THAN_OR_EQUAL -> VK_COMPARE_OP_LESS_OR_EQUAL;
            case EQUAL -> VK_COMPARE_OP_EQUAL;
            case NOT_EQUAL -> VK_COMPARE_OP_NOT_EQUAL;
            case GREATER_THAN_OR_EQUAL -> VK_COMPARE_OP_GREATER_OR_EQUAL;
            case GREATER_THAN -> VK_COMPARE_OP_GREATER;
            case NEVER_PASS -> VK_COMPARE_OP_NEVER;
        };
    }

    static int polygonMode(PolygonMode mode) {
        return mode == PolygonMode.WIREFRAME ? VK_POLYGON_MODE_LINE : VK_POLYGON_MODE_FILL;
    }

    static int topology(PrimitiveTopology topology) {
        return switch (topology) {
            case LINES, TRIANGLES, QUADS -> topology == PrimitiveTopology.LINES
                    ? VK_PRIMITIVE_TOPOLOGY_LINE_LIST : VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
            case DEBUG_LINES -> VK_PRIMITIVE_TOPOLOGY_LINE_LIST;
            case DEBUG_LINE_STRIP -> VK_PRIMITIVE_TOPOLOGY_LINE_STRIP;
            case POINTS -> VK_PRIMITIVE_TOPOLOGY_POINT_LIST;
            case TRIANGLE_STRIP -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
            case TRIANGLE_FAN -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_FAN;
        };
    }

    /** Shader stage bit for {@code type}; the same mapping vanilla's VulkanConst.toVk(ShaderType) uses. */
    static int stage(ShaderType type) {
        return switch (type) {
            case VERTEX -> VK_SHADER_STAGE_VERTEX_BIT;
            case FRAGMENT -> VK_SHADER_STAGE_FRAGMENT_BIT;
        };
    }

    static int colorWriteMask(ColorTargetState state) {
        int result = 0;
        if (state.writeRed()) result |= VK_COLOR_COMPONENT_R_BIT;
        if (state.writeGreen()) result |= VK_COLOR_COMPONENT_G_BIT;
        if (state.writeBlue()) result |= VK_COLOR_COMPONENT_B_BIT;
        if (state.writeAlpha()) result |= VK_COLOR_COMPONENT_A_BIT;
        return result;
    }
}
