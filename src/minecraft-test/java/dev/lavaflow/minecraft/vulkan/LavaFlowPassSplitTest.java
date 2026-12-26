package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.displayAvailable;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.exposeVulkanLoaderToLwjgl;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.restore;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.setSwitches;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.sdl.SDLInit.SDL_INIT_VIDEO;
import static org.lwjgl.sdl.SDLInit.SDL_Init;
import static org.lwjgl.sdl.SDLInit.SDL_Quit;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_glsl_fragment_shader;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_glsl_vertex_shader;

/**
 * A render pass is split — ended, its sampled textures transitioned, begun again — only when it has to be.
 *
 * <p>A barrier cannot be recorded inside a render pass, so a texture that is still in another layout when a
 * draw samples it forces the pass to be torn down and rebuilt around the transition. Blaze3D usually knows
 * which textures a pass will sample before the pass starts drawing, so the first draw of a pass never needs
 * that: the transition can be recorded before the pass begins. The split is then left to the case that
 * genuinely cannot avoid it — a pass that is already open and only then binds a texture it has not sampled
 * before.
 *
 * <p>That distinction is worth the test because the two cases look identical from the outside (a draw that
 * samples a texture that is not in the sampled layout) and differ by an end/begin pair per pass. On a tiled
 * GPU, where an end/begin pair is a tile flush and reload, paying it on the first draw of every sampling
 * pass is the most expensive per-frame command this backend can record for a handful of draws.
 *
 * <p>The second assertion is the negative control for the first: if splitting stopped happening altogether,
 * "did not split" would be satisfied by a backend that never transitioned anything — and the validation
 * layer, which is on here, would have caught the resulting layout mismatch long before this ran.
 */
class LavaFlowPassSplitTest {

    private static final int SIZE = 64;
    private static final int ATTACHMENT_USAGE =
            GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING;
    private static final String VERTEX_SOURCE =
            "#version 450\nvoid main() { gl_Position = vec4(0.0, 0.0, 0.0, 1.0); }";
    // The sampler has to be used, or shaderc drops the binding and the pipeline's layout no longer matches
    // the shader the driver was handed.
    private static final String FRAGMENT_SOURCE =
            "#version 450\n"
                    + "layout(set = 0, binding = 0) uniform sampler2D tex;\n"
                    + "layout(location = 0) out vec4 outColor;\n"
                    + "void main() { outColor = texture(tex, vec2(0.5, 0.5)); }";

    @Test
    void onlyAFirstDrawThatCannotAvoidItSplitsThePass() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言会空过；"
                        + "属性只能设在 minecraftTest 任务上（见 build.gradle.kts）");
        Map<String, String> saved = setSwitches(Map.of("lavaflow.validation", "true"));
        LavaFlowDevice device = null;
        LavaFlowGpuTexture color = null;
        LavaFlowGpuTexture depth = null;
        LavaFlowGpuTexture firstSampled = null;
        LavaFlowGpuTexture secondSampled = null;
        LavaFlowGpuSampler sampler = null;
        LavaFlowRenderPipeline pipeline = null;
        GpuTextureView colorView = null;
        GpuTextureView depthView = null;
        GpuTextureView firstSampledView = null;
        GpuTextureView secondSampledView = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();
            CommandEncoderBackend encoder = device.createCommandEncoder();
            color = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "pass split test color",
                    GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            // The backend turns depth testing on unconditionally, so the pass needs a depth
            // attachment for the validation layer to accept the draw.
            depth = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "pass split test depth",
                    GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            // Both are created fresh, which leaves them in VK_IMAGE_LAYOUT_UNDEFINED: exactly the
            // "sampled texture that still sits in another layout" the transition — and the split — exists for.
            firstSampled = new LavaFlowGpuTexture(device, GpuTexture.USAGE_TEXTURE_BINDING,
                    "pass split test sampled one", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            secondSampled = new LavaFlowGpuTexture(device, GpuTexture.USAGE_TEXTURE_BINDING,
                    "pass split test sampled two", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            sampler = (LavaFlowGpuSampler) device.createSampler(
                    AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                    FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
            pipeline = (LavaFlowRenderPipeline) device.compilePipeline(createInfo()).finishCompile();

            RenderPassLayout passLayout = RenderPassLayout.simple("lavaflow test", GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT);
            RenderPassDescriptor.Builder passBuilder = RenderPassDescriptor.builder(() -> "pass split test pass", passLayout);
            passBuilder.withAttachment(colorView = device.createTextureView(color, 0, 1), new Vector4f(0, 0, 0, 1));
            passBuilder.withAttachment(depthView = device.createTextureView(depth, 0, 1), 1.0f);
            RenderPassDescriptor descriptor = passBuilder.build(new RenderPass.RenderArea(0, 0, SIZE, SIZE));
            RenderPassBackend pass = encoder.createRenderPass(descriptor);

            long splitsBefore = LavaFlowFrameStats.passSplitsTotal();

            // First draw of the pass, sampling a texture that is not in the sampled layout yet. The pass has
            // not begun, so the transition goes in before it starts and the pass never has to be split.
            pass.setPipeline(pipeline);
            firstSampledView = device.createTextureView(firstSampled, 0, 1);
            pass.setUniform(0, new TextureViewAndSampler(firstSampledView, sampler));
            pass.draw(3, 1, 0, 0);
            assertEquals(0, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "本趟的第一个 draw 不必拆通道：通道还没开，采样纹理的布局转换录在 begin 之前就行");

            // Second draw, now sampling a texture the pass has not seen. The pass is already open, so this one
            // really does have to be split — and that keeps the assertion above from passing vacuously.
            secondSampledView = device.createTextureView(secondSampled, 0, 1);
            pass.setUniform(0, new TextureViewAndSampler(secondSampledView, sampler));
            pass.draw(3, 1, 0, 0);
            assertEquals(1, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "通道已开、又绑了一张没采样过的纹理，这一趟只能拆：负面对照，说明上面那条不是恒真");
            encoder.submitRenderPass();

            device.completePending();
            pipeline.close(); pipeline = null;
            firstSampledView.close(); firstSampledView = null;
            secondSampledView.close(); secondSampledView = null;
            firstSampled.close(); firstSampled = null;
            secondSampled.close(); secondSampled = null;
            sampler.close(); sampler = null;
            colorView.close(); colorView = null;
            depthView.close(); depthView = null;
            color.close(); color = null;
            depth.close(); depth = null;
            device.completePending();
            device.close(); device = null;

            // 断言放在设备销毁之后：Object Tracking 的泄漏消息只在 vkDestroyDevice 那一刻冒出来，
            // 写在整个回收阶段之前的话，对后面的归还全是瞎的。验证层缺席时这条守卫让用例跳过，
            // 由 CI 的"跑了而非跳过"步骤揪出来（那一步在层装齐的环境里断言 skipped=0）。
            assumeTrue(context.validationEnabled(),
                    "验证层没装上：回收阶段没人看，这条断言没有意义，跳过（CI 指名断言会揪出跳过）");
            assertTrue(context.validationMessages().isEmpty(),
                    () -> "采样贴图分割通道路径（含回收全程）产生了验证层告警： "
                            + context.validationMessages());

        } finally {
            if (pipeline != null) pipeline.close();
            if (sampler != null) sampler.close();
            if (firstSampled != null) firstSampled.close();
            if (secondSampled != null) secondSampled.close();
            if (color != null) color.close();
            if (depth != null) depth.close();
            if (device != null) {
                device.completePending();
                device.close();
            }
            restore(saved);
            SDL_Quit();
        }
    }

    /**
     * 单通道顶点预算（lavaflow.maxPassVertices）的正负对照：开 7 时三笔各 3 顶点，第三笔进来前
     * 累计 6 会超过 7，于是且仅于是这一次拆通道；关掉（换成 1000）同样三笔、每笔 2 实例共 18 顶点，
     * 一次都不拆，顶点计数照样按 实例数×顶点数 入账。
     */
    @Test
    void geometryBudgetSplitsOnlyWhenEnabledAndThresholdExceeded() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言会空过；"
                        + "属性只能设在 minecraftTest 任务上（见 build.gradle.kts）");
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.validation", "true",
                "lavaflow.maxPassVertices", "7"));
        LavaFlowDevice device = null;
        LavaFlowGpuTexture color = null;
        LavaFlowGpuTexture depth = null;
        LavaFlowGpuTexture sampled = null;
        LavaFlowGpuSampler sampler = null;
        LavaFlowRenderPipeline pipeline = null;
        GpuTextureView colorView = null;
        GpuTextureView depthView = null;
        GpuTextureView sampledView = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();
            CommandEncoderBackend encoder = device.createCommandEncoder();
            color = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "geometry budget test color",
                    GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            depth = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "geometry budget test depth",
                    GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            sampled = new LavaFlowGpuTexture(device, GpuTexture.USAGE_TEXTURE_BINDING,
                    "geometry budget test sampled", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            sampledView = device.createTextureView(sampled, 0, 1);
            sampler = (LavaFlowGpuSampler) device.createSampler(
                    AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                    FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
            pipeline = (LavaFlowRenderPipeline) device.compilePipeline(createInfo()).finishCompile();
            colorView = device.createTextureView(color, 0, 1);
            depthView = device.createTextureView(depth, 0, 1);
            RenderPassLayout passLayout = RenderPassLayout.simple("lavaflow test",
                    GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT);
            RenderPassDescriptor.Builder builder = RenderPassDescriptor.builder(
                    () -> "geometry budget positive", passLayout);
            builder.withAttachment(colorView, new Vector4f(0, 0, 0, 1));
            builder.withAttachment(depthView, 1.0f);
            RenderPassDescriptor descriptor = builder.build(new RenderPass.RenderArea(0, 0, SIZE, SIZE));
            RenderPassBackend pass = encoder.createRenderPass(descriptor);
            pass.setPipeline(pipeline);
            pass.setUniform(0, new TextureViewAndSampler(sampledView, sampler));

            long splitsBefore = LavaFlowFrameStats.passSplitsTotal();
            long geometryBefore = LavaFlowFrameStats.passGeometrySplitsTotal();
            long verticesBefore = LavaFlowFrameStats.passVerticesTotal();
            pass.draw(3, 1, 0, 0);
            pass.draw(3, 1, 0, 0);
            assertEquals(0, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "6 个顶点还没超过预算 7，前两笔不拆");
            pass.draw(3, 1, 0, 0);
            assertEquals(1, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "第三笔进来前累计 6、再加 3 超过 7，这一笔之前必须拆一次");
            assertEquals(1, LavaFlowFrameStats.passGeometrySplitsTotal() - geometryBefore,
                    "这笔拆分要记在几何预算账上，不能和采样转换拆分混成同一笔");
            // 顶点数在 submitRenderPass -> pass.end() 时入账，所以要在关闭通道之后再看。
            encoder.submitRenderPass();
            assertEquals(9, LavaFlowFrameStats.passVerticesTotal() - verticesBefore,
                    "三笔各 3 顶点，顶点统计不受拆通道影响");

            // 负面对照：把阈值调高到 1000，同样三笔、每笔 2 实例共 18 顶点，一次都不该拆。
            System.setProperty("lavaflow.maxPassVertices", "1000");
            RenderPassDescriptor.Builder controlBuilder = RenderPassDescriptor.builder(
                    () -> "geometry budget negative", passLayout);
            controlBuilder.withAttachment(colorView, new Vector4f(0, 0, 0, 1));
            controlBuilder.withAttachment(depthView, 1.0f);
            RenderPassDescriptor controlDescriptor =
                    controlBuilder.build(new RenderPass.RenderArea(0, 0, SIZE, SIZE));
            RenderPassBackend control = encoder.createRenderPass(controlDescriptor);
            control.setPipeline(pipeline);
            control.setUniform(0, new TextureViewAndSampler(sampledView, sampler));
            long controlSplitsBefore = LavaFlowFrameStats.passSplitsTotal();
            long controlGeometryBefore = LavaFlowFrameStats.passGeometrySplitsTotal();
            long controlVerticesBefore = LavaFlowFrameStats.passVerticesTotal();
            control.draw(3, 2, 0, 0);
            control.draw(3, 2, 0, 0);
            control.draw(3, 2, 0, 0);
            assertEquals(0, LavaFlowFrameStats.passSplitsTotal() - controlSplitsBefore,
                    "负面对照：18 顶点低于阈值 1000，不应拆通道");
            assertEquals(0, LavaFlowFrameStats.passGeometrySplitsTotal() - controlGeometryBefore,
                    "负面对照：几何预算计数也不应增加");
            encoder.submitRenderPass();
            assertEquals(18, LavaFlowFrameStats.passVerticesTotal() - controlVerticesBefore,
                    "2 实例的 3 顶点绘制要按 6 顶点计，三笔共 18");

            device.completePending();
            pipeline.close(); pipeline = null;
            sampledView.close(); sampledView = null;
            colorView.close(); colorView = null;
            depthView.close(); depthView = null;
            sampled.close(); sampled = null;
            sampler.close(); sampler = null;
            color.close(); color = null;
            depth.close(); depth = null;
            device.completePending();
            device.close(); device = null;

            assumeTrue(context.validationEnabled(),
                    "验证层没装上：回收阶段没人看，这条断言没有意义，跳过（CI 指名断言会揪出跳过）");
            assertTrue(context.validationMessages().isEmpty(),
                    () -> "几何预算拆通道路径（含回收全程）产生了验证层告警： "
                            + context.validationMessages());
        } finally {
            if (pipeline != null) pipeline.close();
            if (sampler != null) sampler.close();
            if (sampledView != null) sampledView.close();
            if (colorView != null) colorView.close();
            if (depthView != null) depthView.close();
            if (sampled != null) sampled.close();
            if (color != null) color.close();
            if (depth != null) depth.close();
            if (device != null) {
                device.completePending();
                device.close();
            }
            restore(saved);
            SDL_Quit();
        }
    }

    private static CompiledRenderPipeline.CreateInfo createInfo() {
        return new CompiledRenderPipeline.CreateInfo(
                "pass split test",
                List.of(
                        new CompiledShader("vertex", "main", 
                                        LavaFlowShaderc.compile(VERTEX_SOURCE,
                                                shaderc_glsl_vertex_shader, "pass-split-v"),
                                        ShaderType.VERTEX),
                        new CompiledShader("fragment", "main", 
                                        LavaFlowShaderc.compile(FRAGMENT_SOURCE,
                                                shaderc_glsl_fragment_shader, "pass-split-f"),
                                        ShaderType.FRAGMENT)),
                List.of(),   // no vertex buffers: the shaders read no attributes
                List.of(),   // no attribute bindings
                List.of(new CompiledRenderPipeline.CreateInfo.Uniform("tex", -1, 0, UniformType.COMBINED_IMAGE_SAMPLER, null)),
                0,           // push constants size
                DepthStencilState.DEFAULT,
                PolygonMode.FILL,
                false,       // cull
                List.of(new ColorTargetState(Optional.empty(),
                        ColorTargetState.WRITE_ALL)),
                PrimitiveTopology.TRIANGLES, RenderPassLayout.simple("lavaflow test", GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT).subpass(0));
    }
}
