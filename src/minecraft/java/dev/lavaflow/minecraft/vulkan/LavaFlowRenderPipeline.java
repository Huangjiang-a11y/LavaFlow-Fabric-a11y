package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout.UniformDescription;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import dev.lavaflow.vulkan.VulkanException;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * LavaFlow-owned shader modules, descriptor layout, pipeline layout, and compatible graphics pipelines.
 *
 * <p>26.3 hands the backend a fully resolved {@link CompiledRenderPipeline.CreateInfo}. The frontend has
 * already compiled and reflected the SPIR-V, rewritten the shader interfaces and assigned the descriptor
 * slots, so this class only turns that description into Vulkan objects. In particular nothing here may
 * reorder the uniforms: slot {@code i} in the descriptor set layout — and therefore the index handed to
 * {@code RenderPassBackend.setUniform(int, Object)} — is exactly {@code CreateInfo.uniforms()} order.
 * 26.2 could reorder because it rewrote the SPIR-V itself through IntermediaryShaderModule; that mechanism
 * no longer exists and must not be reintroduced.
 */
final class LavaFlowRenderPipeline implements BackendRenderPipeline {
    enum EntryType { UNIFORM_BUFFER, SAMPLED_IMAGE, INPUT_ATTACHMENT, TEXEL_BUFFER }
    record Entry(EntryType type, String name, GpuFormat texelFormat) {}

    final LavaFlowDevice device;
    /**
     * Retained for the graphics pipelines that are created lazily, on the first draw that needs them.
     * Only the geometry and fixed-function accessors are read after construction: {@code shaders()} is
     * consumed while building the shader modules below, and the frontend closes those modules as soon as
     * compilation finishes, so it must never be touched again.
     */
    private final CompiledRenderPipeline.CreateInfo info;

    /** 前端的管线名，管线行与绘制行都靠它把两边对上号。 */
    String name() { return info.name(); }

    /**
     * slot 0 顶点缓冲的步长（字节）。地形顶点数据的排布在两个快照之间变过，诊断工具不能写死。
     *
     * <p>26.4-snapshot-8 的地形顶点是 28 字节一行；snapshot-10 换成了顶点拉取
     * （{@code com.mojang.blaze3d.vertex.PulledFormats}，面记录 32 字节）。把步长写死成 28，
     * 越界判定与坐标解析都会算错，正好把要找的东西藏起来。这里一律问管线要。
     */
    int vertexStride() {
        for (CompiledRenderPipeline.CreateInfo.VertexBuffer vb : info.vertexBuffers()) {
            if (vb.bufferSlot() == 0) return vb.stride();
        }
        return info.vertexBuffers().isEmpty() ? 0 : info.vertexBuffers().get(0).stride();
    }
    private final List<Entry> entries;
    private final int[] descriptorTypes;
    private final int[] sampledIndices;
    private final long[] shaderModules;
    private final int[] shaderStages;
    private final String[] shaderEntryPoints;
    private final long descriptorSetLayout;
    private final long pipelineLayout;
    // Dynamic-rendering pipelines keyed by the VkFormat of the depth attachment (VK_FORMAT_UNDEFINED = no depth).
    // Dynamic rendering requires the pipeline's depthAttachmentFormat to match the render pass, so the format
    // is part of the cache key rather than a boolean that assumes a fixed format.
    // Parallel arrays rather than a Map keyed by Integer: pipelineFor is consulted on every pipeline bind,
    // the distinct depth formats are a handful, and a boxed key would allocate for every format above the
    // Integer cache — which VK_FORMAT_D24_UNORM_S8_UINT (129) and VK_FORMAT_D32_SFLOAT_S8_UINT (130) both
    // are. Mirrors the legacyRenderPasses/legacyPipelines pair below.
    private int[] dynamicFormats = new int[4];
    private long[] dynamicPipelines = new long[4];
    private int dynamicPipelineCount;
    private long[] legacyRenderPasses = new long[4];
    private long[] legacyPipelines = new long[4];
    // 子通道也要进键：同一份 render pass 有多个子通道时（OIT：Depth Bounds 1 个颜色附件、
    // Transmittance 2 个），每个子通道要一份自己的管线变体，sp 字段在创建时就得写对，
    // 否则是"用 subpass 0 的管线去子通道 3 里画"——Mali 上直接画花，表现就是地形一闪一闪。
    private int[] legacySubpasses = new int[4];
    private int legacyPipelineCount;
    private final boolean dynamicUniforms;
    private boolean closed;

    private LavaFlowRenderPipeline(LavaFlowDevice device, CompiledRenderPipeline.CreateInfo createInfo) {
        this.device = device;
        this.info = createInfo;
        this.entries = buildEntries(createInfo);
        this.descriptorTypes = new int[entries.size()];
        for (int i = 0; i < entries.size(); i++) descriptorTypes[i] = vkDescriptorType(entries.get(i).type());
        this.sampledIndices = buildSampledIndices(entries);
        this.shaderModules = new long[createInfo.shaders().size()];
        this.shaderStages = new int[createInfo.shaders().size()];
        this.shaderEntryPoints = new String[createInfo.shaders().size()];
        int uniformCount = 0;
        for (Entry entry : entries) {
            if (entry.type() == EntryType.UNIFORM_BUFFER) uniformCount++;
        }
        // Push descriptor sets may not contain dynamic uniform buffers, so dynamic offsets are only
        // used on the descriptor-set path, and only while within the device's dynamic-buffer limit.
        this.dynamicUniforms = !device.context().pushDescriptors()
                && uniformCount <= device.context().properties().limits().maxDescriptorSetUniformBuffersDynamic();

        long createdSetLayout = 0, createdPipelineLayout = 0;
        int createdModules = 0;
        try {
            for (int i = 0; i < shaderModules.length; i++) {
                // 26.4 removed the CreateInfo.Shader wrapper: the list holds SpvModule directly, which
                // already carries the entry point alongside the SPIR-V.
                SpvModule shader = createInfo.shaders().get(i);
                shaderModules[i] = createShaderModule(shader.spv());
                createdModules = i + 1;
                shaderStages[i] = LavaFlowVk.stage(shader.type());
                shaderEntryPoints[i] = shader.entryPoint();
            }
            createdSetLayout = createDescriptorSetLayout(entries);
            createdPipelineLayout = createPipelineLayout(createdSetLayout);
        } catch (Throwable failure) {
            VkDevice vkDevice = device.context().device();
            if (createdPipelineLayout != 0) vkDestroyPipelineLayout(vkDevice, createdPipelineLayout, null);
            if (createdSetLayout != 0) vkDestroyDescriptorSetLayout(vkDevice, createdSetLayout, null);
            for (int i = 0; i < createdModules; i++) vkDestroyShaderModule(vkDevice, shaderModules[i], null);
            throw new IllegalStateException("Failed to compile LavaFlow pipeline " + createInfo.name(), failure);
        }
        descriptorSetLayout = createdSetLayout;
        pipelineLayout = createdPipelineLayout;
    }

    /**
     * Turns a frontend-resolved pipeline description into a LavaFlow pipeline.
     *
     * <p>Called from {@link LavaFlowDevice#compilePipeline}, which is where the frontend's
     * {@code Pending} contract expects the work: the SPIR-V in {@code createInfo.shaders()} is still valid
     * at this point and is released by the frontend once compilation returns.
     */
    static LavaFlowRenderPipeline compile(LavaFlowDevice device, CompiledRenderPipeline.CreateInfo createInfo) {
        if (DEBUG_PIPELINES) logPipeline(createInfo);
        return new LavaFlowRenderPipeline(device, createInfo);
    }

    /** 管线请求的深度状态，一行里放得下的写法。 */
    private static String describeDepth(DepthStencilState state) {
        if (state == null) return "(none)";
        return "test=" + state.depthTest() + " write=" + state.writeDepth()
                + " biasC=" + state.depthBiasConstant() + " biasS=" + state.depthBiasScaleFactor();
    }

    /**
     * snapshot-6 起管线本身不再带附件格式：格式统一由它所属 subpass 的 {@code RenderPassLayout} 声明，
     * {@code ColorTargetState} 也与 {@code DeviceLimits.maxColorAttachments} 一并去掉了格式分量。
     * 这里按 subpass 的下标把格式查回来；{@code ATTACHMENT_UNUSED} 表示该槽没有附件。
     */
    private static com.mojang.renderpearl.api.GpuFormat colorFormatOf(CompiledRenderPipeline.CreateInfo info, int slot) {
        var subpass = info.subpass();
        var layout = subpass.renderPassLayout();
        if (slot >= subpass.colorAttachments().size()) return null;
        int attachment = subpass.colorAttachments().getByte(slot);
        return attachment == com.mojang.renderpearl.api.pipeline.RenderPassLayout.ATTACHMENT_UNUSED
                ? null : layout.attachmentFormats().get(attachment);
    }

    private static com.mojang.renderpearl.api.GpuFormat depthFormatOf(CompiledRenderPipeline.CreateInfo info) {
        var subpass = info.subpass();
        var layout = subpass.renderPassLayout();
        int attachment = subpass.depthStencilAttachment();
        return attachment == com.mojang.renderpearl.api.pipeline.RenderPassLayout.ATTACHMENT_UNUSED
                ? null : layout.attachmentFormats().get(attachment);
    }

    /** 每个颜色目标的写掩码与混合，按声明顺序；水面的颜色能不能写出来全看这一串。 */
    private static String describeBlend(List<ColorTargetState> targets) {
        StringBuilder text = new StringBuilder(64);
        for (int i = 0; i < targets.size(); i++) {
            ColorTargetState target = targets.get(i);
            if (i > 0) text.append(',');
            if (target == null) {
                text.append("(null)");
                continue;
            }
            text.append("mask=0x").append(Integer.toHexString(LavaFlowVk.colorWriteMask(target)));
            target.blendFunction().ifPresent(blend -> text.append(' ').append(blend));
        }
        return text.length() == 0 ? "(none)" : text.toString();
    }

    // 顶点布局是这行的重点：binding 的 stride 和 attribute 的 offset/format 决定顶点怎么被读，
    // 布局与真正绑定的缓冲对不上，画面就是"顶点读偏"。管线懒创建且带缓存，一条只打一次，不会刷屏。
    private static final boolean DEBUG_PIPELINES = Boolean.getBoolean("lavaflow.debugPipelines");
    /** 诊断开关：强制所有管线不剔除。用来二分"翻面是绕序/cull 判据，还是深度/布局"。
     *  开启后若手臂恢复正常（变双面可见），问题在 cull 一侧；若依旧翻，问题在深度或布局。 */
    private static final boolean FORCE_NO_CULL = Boolean.getBoolean("lavaflow.noCull");
    private static final System.Logger LOGGER = System.getLogger("LavaFlow.Pipeline");

    private static void logPipeline(CompiledRenderPipeline.CreateInfo info) {
        StringBuilder line = new StringBuilder(320);
        line.append("pipeline ").append(info.name())
                .append(" topology=").append(info.primitiveTopology())
                .append(" cull=").append(info.cull())
                .append(" cullVk=").append((FORCE_NO_CULL || !info.cull()) ? "NONE" : "BACK")
                .append(" frontFace=CW")
                .append(" subpass=").append(info.subpass().index())
                .append(" depthAtt=").append(info.subpass().depthStencilAttachment())
                .append(" polygon=").append(info.polygonMode())
                .append(" pushConstants=").append(info.pushConstantsSize())
                .append(" depthFormat=").append(depthFormatOf(info))
                .append(" depth=").append(describeDepth(info.depthStencilState()))
                .append(" colorTargets=").append(info.colorTargetStates().size())
                .append(" blend=").append(describeBlend(info.colorTargetStates()))
                .append(" vbufs=[");
        for (CompiledRenderPipeline.CreateInfo.VertexBuffer vb : info.vertexBuffers()) {
            line.append("{slot=").append(vb.bufferSlot())
                    .append(",stride=").append(vb.stride())
                    .append(",stepRate=").append(vb.stepRate()).append('}');
        }
        line.append("] attrs=[");
        for (CompiledRenderPipeline.CreateInfo.AttribBinding ab : info.attribBindings()) {
            line.append("{slot=").append(ab.bufferSlot())
                    .append(",loc=").append(ab.location())
                    .append(",off=").append(ab.offset())
                    .append(",fmt=").append(ab.format()).append('}');
        }
        line.append(']');
        LOGGER.log(System.Logger.Level.INFO, line.toString());
    }


    /**
     * One entry per {@code createInfo.uniforms()}, in that exact order.
     *
     * <p>No grouping, no deduplication and no reordering: the frontend derived this order from the SPIR-V
     * reflection and uses the same indices to address uniforms, so a different order here would bind
     * descriptors to the wrong slots.
     */
    private static List<Entry> buildEntries(CompiledRenderPipeline.CreateInfo createInfo) {
        // 26.4's uniforms carry an explicit binding; LavaFlow addresses uniforms by position, so the
        // order is kept and only the extra field is dropped. See the class note on why nothing reorders.
        List<UniformDescription> uniforms = createInfo.uniforms().stream()
                .map(uniform -> new UniformDescription(uniform.name(), uniform.type(), uniform.gpuFormat()))
                .toList();
        List<Entry> result = new ArrayList<>(uniforms.size());
        for (UniformDescription uniform : uniforms) {
            EntryType type = switch (uniform.type()) {
                case UNIFORM_BUFFER -> EntryType.UNIFORM_BUFFER;
                case COMBINED_IMAGE_SAMPLER -> EntryType.SAMPLED_IMAGE;
                case TEXEL_BUFFER -> EntryType.TEXEL_BUFFER;
                // subpass 的 input attachment（片元着色器里按 subpass input 采样）。
                //
                // 这里以前把它降级成 SAMPLED_IMAGE 并告警"未实现"，代价是双向的：描述符类型不对
                // （采样图而不是输入附件），而且它会被当成被采样的纹理，在通道开始前被转成
                // SHADER_READ_ONLY——可它同时是这张通道的颜色附件，两边对布局的约定就分叉了。
                // 真机上 OIT 的 Transmittance/Accumulate/Composite 读的正是这些输入附件，
                // 对不上就是透明面闪烁、深度界剔错。写路径（buildWrites）本来就有
                // INPUT_ATTACHMENT 分支，按 LavaFlowVk.attachmentLayout() 写，所以直接保留类型即可。
                case INPUT_ATTACHMENT -> EntryType.INPUT_ATTACHMENT;
            };
            result.add(new Entry(type, uniform.name(), uniform.gpuFormat()));
        }
        return List.copyOf(result);
    }

    private static int[] buildSampledIndices(List<Entry> entries) {
        int count = 0;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).type() == EntryType.SAMPLED_IMAGE) count++;
        }
        int[] indices = new int[count];
        int at = 0;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).type() == EntryType.SAMPLED_IMAGE) indices[at++] = i;
        }
        return indices;
    }

    private long createShaderModule(ByteBuffer spirv) {
        try (MemoryStack stack = stackPush();
             LavaFlowSpirv.Downleveled downleveled = LavaFlowSpirv.downlevel(spirv, device.context().maxSpirvVersion())) {
            // The frontend compiles for Vulkan 1.2 regardless of the device in use, so a 1.1 device is
            // handed SPIR-V modules it cannot consume. See LavaFlowSpirv for why the header is the only
            // place this can be corrected; the buffer is returned unchanged when the device accepts it.
            ByteBuffer code = downleveled.code();
            VkShaderModuleCreateInfo create = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateShaderModule(device.context().device(), create, null, out), "vkCreateShaderModule");
            return out.get(0);
        }
    }

    private long createDescriptorSetLayout(List<Entry> entries) {
        try (MemoryStack stack = stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(entries.size(), stack);
            for (int i = 0; i < entries.size(); i++) {
                bindings.get(i).binding(i).descriptorCount(1).descriptorType(vkDescriptorType(entries.get(i).type))
                        .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
            }
            VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(device.context().pushDescriptors()
                            ? VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR : 0);
            if (!entries.isEmpty()) info.pBindings(bindings);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateDescriptorSetLayout(device.context().device(), info, null, out), "vkCreateDescriptorSetLayout");
            return out.get(0);
        }
    }

    private long createPipelineLayout(long setLayout) {
        try (MemoryStack stack = stackPush()) {
            VkPipelineLayoutCreateInfo info = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(setLayout));
            // 26.3 resolves this on the frontend from the pipeline's declared size and validates it
            // against the shader's own push_constant reflection, so the backend never has to work it out
            // from the shader source (which is how the pre-26.3 backend did it, via a Sodium-installed
            // provider that no longer exists).
            int pushConstantSize = this.info.pushConstantsSize();
            if (pushConstantSize > 0) {
                int maxPushConstantSize = device.context().properties().limits().maxPushConstantsSize();
                if (pushConstantSize > maxPushConstantSize) {
                    throw new IllegalStateException("Pipeline " + this.info.name() + " needs "
                            + pushConstantSize + " push-constant bytes but the device allows only "
                            + maxPushConstantSize);
                }
                info.pPushConstantRanges(VkPushConstantRange.calloc(1, stack)
                        .offset(0).size(pushConstantSize).stageFlags(VK_SHADER_STAGE_ALL));
            }
            LongBuffer out = stack.mallocLong(1);
            check(vkCreatePipelineLayout(device.context().device(), info, null, out), "vkCreatePipelineLayout");
            return out.get(0);
        }
    }

    /**
     * Returns the pipeline to use for a draw in the given render pass.
     *
     * @param depthVkFormat the VkFormat of the depth attachment, or {@code VK_FORMAT_UNDEFINED} (0)
     *                      when the pass has no depth attachment. For dynamic rendering this is part
     *                      of the pipeline's compile-time state, so it must match the actual attachment
     *                      format the render pass uses.
     * @param renderPass    the legacy render pass handle, or {@code 0} for dynamic rendering.
     */
    long pipelineFor(int depthVkFormat, long renderPass, int passColorTargets, int subpass) {
        if (closed) throw new IllegalStateException("Pipeline is closed");
        if (device.context().dynamicRendering()) {
            long cached = lookupDynamicPipeline(depthVkFormat);
            return cached != 0 ? cached : createDynamicPipeline(depthVkFormat);
        }
        for (int i = 0; i < legacyPipelineCount; i++) {
            if (legacyRenderPasses[i] == renderPass && legacySubpasses[i] == subpass) {
                return legacyPipelines[i];
            }
        }
        return createLegacyPipeline(depthVkFormat != 0, renderPass, passColorTargets, subpass);
    }

    private synchronized long createDynamicPipeline(int depthVkFormat) {
        long cached = lookupDynamicPipeline(depthVkFormat);
        if (cached != 0) return cached;
        long pipeline = createGraphicsPipeline(depthVkFormat, 0, 0, 0);
        if (dynamicPipelineCount == dynamicPipelines.length) {
            int grown = Math.max(4, dynamicPipelineCount * 2);
            dynamicFormats = Arrays.copyOf(dynamicFormats, grown);
            dynamicPipelines = Arrays.copyOf(dynamicPipelines, grown);
        }
        dynamicFormats[dynamicPipelineCount] = depthVkFormat;
        dynamicPipelines[dynamicPipelineCount] = pipeline;
        dynamicPipelineCount++;
        return pipeline;
    }

    private long lookupDynamicPipeline(int depthVkFormat) {
        for (int i = 0; i < dynamicPipelineCount; i++) {
            if (dynamicFormats[i] == depthVkFormat) return dynamicPipelines[i];
        }
        return 0;
    }

    /** The colour attachments this pipeline declares, which a legacy render pass has to match. */
    int colorTargetCount() {
        return info.colorTargetStates().size();
    }

    private synchronized long createLegacyPipeline(boolean hasDepth, long renderPass, int passColorTargets,
            int subpass) {
        for (int i = 0; i < legacyPipelineCount; i++) {
            if (legacyRenderPasses[i] == renderPass && legacySubpasses[i] == subpass) {
                return legacyPipelines[i];
            }
        }
        // For legacy render passes, depth is a binary yes/no encoded in the render pass object itself;
        // the actual format is implicit in the render pass handle used as the key.
        long pipeline = createGraphicsPipeline(hasDepth ? 1 : 0, renderPass, passColorTargets, subpass);
        if (legacyPipelineCount == legacyRenderPasses.length) {
            legacyRenderPasses = Arrays.copyOf(legacyRenderPasses, legacyPipelineCount * 2);
            legacyPipelines = Arrays.copyOf(legacyPipelines, legacyPipelineCount * 2);
            legacySubpasses = Arrays.copyOf(legacySubpasses, legacyPipelineCount * 2);
        }
        legacyRenderPasses[legacyPipelineCount] = renderPass;
        legacyPipelines[legacyPipelineCount] = pipeline;
        legacySubpasses[legacyPipelineCount] = subpass;
        legacyPipelineCount++;
        return pipeline;
    }

    /**
     * Creates one graphics pipeline.
     *
     * @param depthVkFormat for dynamic rendering: the VkFormat of the depth attachment, or
     *                      {@code VK_FORMAT_UNDEFINED} (0) for no depth. For legacy render passes:
     *                      {@code 0} for no depth, any non-zero sentinel for "has depth" (the actual
     *                      format is already encoded in the render pass object).
     * @param renderPass    legacy render pass handle, or {@code 0} for dynamic rendering.
     * @param subpass       subpass index the pipeline is created for (legacy only); multi-subpass
     *                      pass layouts need one variant per subpass.
     */
    private long createGraphicsPipeline(int depthVkFormat, long renderPass, int passColorTargets,
            int subpass) {
        try (MemoryStack stack = stackPush()) {
            List<CompiledRenderPipeline.CreateInfo.VertexBuffer> vertexBufferDescs = info.vertexBuffers();
            List<CompiledRenderPipeline.CreateInfo.AttribBinding> attribDescs = info.attribBindings();
            VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(shaderModules.length, stack);
            for (int i = 0; i < shaderModules.length; i++) {
                stages.get(i).sType$Default().stage(shaderStages[i]).module(shaderModules[i])
                        .pName(stack.UTF8(shaderEntryPoints[i]));
            }
            VkVertexInputBindingDescription.Buffer bindings = VkVertexInputBindingDescription.calloc(vertexBufferDescs.size(), stack);
            int divisorCount = 0;
            if (device.context().vertexAttributeDivisor()) {
                for (CompiledRenderPipeline.CreateInfo.VertexBuffer vertexBuffer : vertexBufferDescs) {
                    if (vertexBuffer.stepRate() > 1) divisorCount++;
                }
            }
            VkVertexInputBindingDivisorDescriptionEXT.Buffer divisors =
                    VkVertexInputBindingDivisorDescriptionEXT.calloc(divisorCount, stack);
            int divisorPosition = 0;
            for (int i = 0; i < vertexBufferDescs.size(); i++) {
                CompiledRenderPipeline.CreateInfo.VertexBuffer vertexBuffer = vertexBufferDescs.get(i);
                bindings.get(i).binding(vertexBuffer.bufferSlot()).stride(vertexBuffer.stride())
                        .inputRate(vertexBuffer.stepRate() > 0 ? VK_VERTEX_INPUT_RATE_INSTANCE : VK_VERTEX_INPUT_RATE_VERTEX);
                // A step rate of 1 is the instancing default, so only a larger rate needs a divisor.
                if (vertexBuffer.stepRate() > 1 && device.context().vertexAttributeDivisor()) {
                    divisors.get(divisorPosition++).binding(vertexBuffer.bufferSlot()).divisor(vertexBuffer.stepRate());
                }
            }
            VkVertexInputAttributeDescription.Buffer attributes = VkVertexInputAttributeDescription.calloc(attribDescs.size(), stack);
            for (int i = 0; i < attribDescs.size(); i++) {
                CompiledRenderPipeline.CreateInfo.AttribBinding attrib = attribDescs.get(i);
                attributes.get(i).location(attrib.location()).binding(attrib.bufferSlot())
                        .format(LavaFlowVk.format(attrib.format())).offset(attrib.offset());
            }
            VkPipelineVertexInputStateCreateInfo vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();
            if (!vertexBufferDescs.isEmpty()) vertexInput.pVertexBindingDescriptions(bindings);
            if (!attribDescs.isEmpty()) vertexInput.pVertexAttributeDescriptions(attributes);
            if (divisorCount != 0) {
                VkPipelineVertexInputDivisorStateCreateInfoEXT divisorState =
                        VkPipelineVertexInputDivisorStateCreateInfoEXT.calloc(stack).sType$Default()
                                .pVertexBindingDivisors(divisors);
                vertexInput.pNext(divisorState.address());
            }
            VkPipelineInputAssemblyStateCreateInfo assembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack).sType$Default()
                    .topology(LavaFlowVk.topology(info.primitiveTopology())).primitiveRestartEnable(false);
            int polygonMode = LavaFlowVk.polygonMode(info.polygonMode());
            if (polygonMode != VK_POLYGON_MODE_FILL && !device.context().fillModeNonSolid()) {
                polygonMode = VK_POLYGON_MODE_FILL;
            }
            VkPipelineRasterizationStateCreateInfo raster = VkPipelineRasterizationStateCreateInfo.calloc(stack).sType$Default()
                    .polygonMode(polygonMode)
                    .cullMode((FORCE_NO_CULL || !info.cull()) ? VK_CULL_MODE_NONE : VK_CULL_MODE_BACK_BIT)
                    .frontFace(VK_FRONT_FACE_CLOCKWISE).lineWidth(1.0f);

            VkPipelineDepthStencilStateCreateInfo depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default();
            DepthStencilState depthState = info.depthStencilState();
            if (depthVkFormat != 0 && depthState != null) {
                depth.depthTestEnable(true).depthWriteEnable(depthState.writeDepth())
                        .depthCompareOp(LavaFlowVk.compareOp(depthState.depthTest()));
                boolean bias = depthState.depthBiasConstant() != 0 || depthState.depthBiasScaleFactor() != 0;
                raster.depthBiasEnable(bias).depthBiasConstantFactor(depthState.depthBiasConstant())
                        .depthBiasSlopeFactor(depthState.depthBiasScaleFactor());
            }

            List<ColorTargetState> targets = info.colorTargetStates();
            // A legacy render pass fixes how many colour attachments its subpass has, and
            // VkPipelineColorBlendStateCreateInfo has to name exactly that many. Handing a driver a
            // smaller count used to be something it was trusted to reject: Mali dereferences a null
            // instead and takes the process down, which a shadow pass with one written target and a
            // pass with two did on a Mali-G76. The extra entries are left as calloc wrote them, which
            // writes no channel and blends nothing; a pipeline that names more targets than the pass
            // has keeps its own count, since that is the side the pass cache cannot invent.
            int blendCount = Math.max(targets.size(), passColorTargets);
            VkPipelineColorBlendAttachmentState.Buffer blendAttachments =
                    VkPipelineColorBlendAttachmentState.calloc(blendCount, stack);
            for (int i = 0; i < blendCount; i++) {
                ColorTargetState target = i < targets.size() ? targets.get(i) : null;
                if (target == null) continue;
                VkPipelineColorBlendAttachmentState attachment = blendAttachments.get(i)
                        .colorWriteMask(LavaFlowVk.colorWriteMask(target));
                target.blendFunction().ifPresent(blend -> applyBlend(attachment, blend));
            }
            VkPipelineColorBlendStateCreateInfo blend = VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default();
            if (!targets.isEmpty()) blend.pAttachments(blendAttachments);
            VkPipelineViewportStateCreateInfo viewport = VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default()
                    .viewportCount(1).scissorCount(1);
            VkPipelineMultisampleStateCreateInfo multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default()
                    .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
            VkPipelineDynamicStateCreateInfo dynamic = VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default()
                    .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
            IntBuffer colorFormats = stack.mallocInt(targets.size());
            for (int i = 0; i < targets.size(); i++) {
                colorFormats.put(i, targets.get(i) == null ? VK_FORMAT_UNDEFINED
                        : LavaFlowVk.format(colorFormatOf(info, i)));
            }
            VkGraphicsPipelineCreateInfo.Buffer create = VkGraphicsPipelineCreateInfo.calloc(1, stack).sType$Default()
                    .pStages(stages).pVertexInputState(vertexInput).pInputAssemblyState(assembly)
                    .pRasterizationState(raster).pDepthStencilState(depth).pColorBlendState(blend)
                    .pViewportState(viewport).pMultisampleState(multisample).pDynamicState(dynamic)
                    .layout(pipelineLayout);
            if (device.context().dynamicRendering()) {
                VkPipelineRenderingCreateInfoKHR rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack)
                        .sType$Default().pColorAttachmentFormats(colorFormats)
                        .depthAttachmentFormat(depthVkFormat);
                create.pNext(rendering);
            } else {
                // 旧路径按子通道建：动态渲染没有子通道，用 create info 里的那个；
                // 传统渲染通道必须用调用方给的子通道下标，否则管线只对 subpass 0 合法。
                create.renderPass(renderPass).subpass(renderPass == 0 ? info.subpass().index() : subpass);
            }
            LongBuffer out = stack.mallocLong(1);
            long pipelineStarted = System.nanoTime();
            check(vkCreateGraphicsPipelines(device.context().device(), device.context().pipelineCache(),
                            create, null, out),
                    "vkCreateGraphicsPipelines for " + info.name()
                            + " (renderPass=" + renderPass + ", depthVkFormat=" + depthVkFormat
                            + ", colorTargets=" + targets.size() + ", shaders=" + shaderModules.length + ")");
            LavaFlowFrameStats.pipelineCreated(info.name(), System.nanoTime() - pipelineStarted);
            return out.get(0);
        }
    }

    private static void applyBlend(VkPipelineColorBlendAttachmentState attachment, BlendFunction blend) {
        attachment.blendEnable(true)
                .srcColorBlendFactor(LavaFlowVk.blendFactor(blend.color().sourceFactor()))
                .dstColorBlendFactor(LavaFlowVk.blendFactor(blend.color().destFactor()))
                .colorBlendOp(LavaFlowVk.blendOp(blend.color().op()))
                .srcAlphaBlendFactor(LavaFlowVk.blendFactor(blend.alpha().sourceFactor()))
                .dstAlphaBlendFactor(LavaFlowVk.blendFactor(blend.alpha().destFactor()))
                .alphaBlendOp(LavaFlowVk.blendOp(blend.alpha().op()));
    }

    /**
     * The Vulkan descriptor type backing {@code type} in this pipeline's layout.
     *
     * <p>On the descriptor-set path uniform buffers are dynamic: their byte offset is supplied at
     * bind time instead of being written into the set, so a set stays reusable across draws that
     * only move within a buffer — which is how Blaze3D delivers per-draw uniforms.
     */
    int vkDescriptorType(EntryType type) {
        return switch (type) {
            case UNIFORM_BUFFER -> dynamicUniforms
                    ? VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC : VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
            case SAMPLED_IMAGE -> VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
            case INPUT_ATTACHMENT -> VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT;
            case TEXEL_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
        };
    }

    boolean dynamicUniforms() { return dynamicUniforms; }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(VulkanException.describe(operation, result));
    }

    List<Entry> entries() { return entries; }

    /** 管线在 create info 里声明的子通道下标（多子通道 layout 用它区分变体）。 */
    int declaredSubpass() { return info.subpass().index(); }
    int descriptorType(int index) { return descriptorTypes[index]; }
    int[] sampledIndices() { return sampledIndices; }
    long descriptorSetLayout() { return descriptorSetLayout; }
    long pipelineLayout() { return pipelineLayout; }
    @Override public boolean isClosed() { return closed; }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        VkDevice vkDevice = device.context().device();
        // Cached descriptor sets are keyed on this layout's handle, so they must be retired along with
        // it. A pipeline compiled later can be handed the same handle, and an entry left behind would
        // answer a lookup for a layout it was never built for instead of missing the cache.
        device.invalidateDescriptorCache(descriptorSetLayout);
        long[] nativeDynamicPipelines = Arrays.copyOf(dynamicPipelines, dynamicPipelineCount);
        dynamicPipelineCount = 0;
        long[] nativeLegacyPipelines = Arrays.copyOf(legacyPipelines, legacyPipelineCount);
        legacyPipelineCount = 0;
        device.defer(() -> {
            for (long pipeline : nativeDynamicPipelines) vkDestroyPipeline(vkDevice, pipeline, null);
            for (long pipeline : nativeLegacyPipelines) vkDestroyPipeline(vkDevice, pipeline, null);
            vkDestroyPipelineLayout(vkDevice, pipelineLayout, null);
            vkDestroyDescriptorSetLayout(vkDevice, descriptorSetLayout, null);
            for (long module : shaderModules) vkDestroyShaderModule(vkDevice, module, null);
        });
    }
}
