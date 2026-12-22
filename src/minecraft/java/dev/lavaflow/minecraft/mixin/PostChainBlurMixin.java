package dev.lavaflow.minecraft.mixin;

import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.RenderTargetDescriptor;
import com.mojang.blaze3d.resource.ResourceHandle;
import dev.lavaflow.minecraft.blur.BlurPassScale;
import dev.lavaflow.minecraft.blur.LavaFlowBlur;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.client.renderer.PostChainConfig;
import net.minecraft.client.renderer.PostPass;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把 {@code minecraft:blur} 的 6 个后处理通道改为半分辨率执行，最后一通道写回全分辨率 {@code main}。
 *
 * <p>原版链：main → swap → main → swap → main → swap → main（H/V 交替 3 轮）。
 * 这里改为：main → halfA → halfB → halfA → halfB → halfA → main。中间 5 份通道的像素量降到
 * 1/4，只有第 0 份（读全尺寸 main、写半尺寸）与第 6 份（读半尺寸、写回全尺寸 main）涉及全尺寸附件。
 * 帧图本身仍按原版 {@code PostPass.addToFrame} 记录读/写版本链：只是把 {@code swap} 换成半尺寸
 * 内部目标，并在第一次写 {@code main} 的中间通道前把 {@code main} 映射到另一个半尺寸内部目标，
 * 最后一通道再指回真正的外部 main 句柄。
 *
 * <p>只对原版形状生效：id、通道名、顺序、内部/外部目标有任何一处对不上就原样走原版。
 * mixin 配置插件负责开关与其他模组注入时的退让，见 {@code LavaFlowBlurMixinPlugin}。
 */
@Mixin(PostChain.class)
abstract class PostChainBlurMixin {
    @Unique private boolean lavaflow$blurShapeChecked;
    @Unique private boolean lavaflow$blurShapeValid;
    @Shadow private List<PostPass> passes;
    @Shadow private Map<Identifier, PostChainConfig.InternalTarget> internalTargets;
    @Shadow private Set<Identifier> externalTargets;
    @Shadow private Projection projection;
    @Shadow private ProjectionMatrixBuffer projectionMatrixBuffer;

    @Inject(method = "addToFrame", at = @At("HEAD"), cancellable = true)
    private void lavaflow$halfResBlur(FrameGraphBuilder graph, int width, int height,
                                      PostChain.TargetBundle targets, CallbackInfo callback) {
        if (!LavaFlowBlur.usableSize(width, height)) return;
        if (!lavaflow$blurShapeChecked) {
            lavaflow$blurShapeChecked = true;
            lavaflow$blurShapeValid = lavaflow$vanillaBlurShape();
            if (!lavaflow$blurShapeValid && LavaFlowBlur.noteShapeFallback()) {
                LavaFlowBlur.setStatus("关（minecraft:blur 链结构与原版不同）");
                dev.lavaflow.minecraft.vulkan.LavaFlowLog.warn("blur",
                        "minecraft:blur 链结构与原版不同，半分辨率界面模糊对它保持关闭（按原分辨率执行）");
            }
        }
        if (!lavaflow$blurShapeValid) return;
        int count = passes.size();

        projection.setSize(width, height);
        // GpuBufferSlice 的包名在 26.2（blaze3d）与 26.3/26.4（renderpearl）不同，用 var 避免各分支分叉。
        var projectionSlice = projectionMatrixBuffer.getBuffer(projection);
        Identifier mainId = PostChain.MAIN_TARGET_ID;
        Identifier swapId = internalTargets.keySet().iterator().next();
        ResourceHandle<RenderTarget> mainHandle = targets.getOrThrow(mainId);
        HashMap<Identifier, ResourceHandle<RenderTarget>> routed = new HashMap<>();
        routed.put(mainId, mainHandle);
        int halfWidth = LavaFlowBlur.half(width);
        int halfHeight = LavaFlowBlur.half(height);
        // 只分配颜色附件、不清屏也不带深度：每个模糊通道都会覆盖整张目标，shader 也不读写深度。
        // clearColor 为空、depth 为空时 RenderTargetDescriptor.prepare() 不做清除，allocate() 不建深度纹理。
        RenderTargetDescriptor descriptor = new RenderTargetDescriptor(halfWidth, halfHeight,
                new RenderTargetDescriptor.TextureProperties(null,
                        com.mojang.renderpearl.api.GpuFormat.RGBA8_UNORM),
                null);
        routed.put(swapId, graph.createInternal("lavaflow:blur_swap_half", descriptor));
        ResourceHandle<RenderTarget> mainHalf = null;
        int last = count - 1;
        for (int i = 0; i < count; i++) {
            PostPass pass = passes.get(i);
            // 从第 1 份起输入都是半尺寸目标：把 InSize 报成 2 倍，采样步长回到 1 屏幕像素，
            // 模糊半径与原版一致（见 PostPassBlurMixin）。
            ((BlurPassScale) pass).lavaflow$setScaleInSize(LavaFlowBlur.scaleInSize(i));
            Identifier output = ((PostPassBlurAccessor) pass).lavaflow$outputTargetId();
            if (mainId.equals(output)) {
                if (i == last) {
                    // 最后一通道写回真正的外部目标，供 GUI after blur 采样。
                    routed.put(mainId, mainHandle);
                } else if (mainHalf == null) {
                    // 中间的 main 写入改到第二个半尺寸目标；之后各轮沿用版本链里的句柄，不能再重置。
                    mainHalf = graph.createInternal("lavaflow:blur_main_half", descriptor);
                    routed.put(mainId, mainHalf);
                }
            }
            pass.addToFrame(graph, routed, projectionSlice);
        }
        for (Identifier id : externalTargets) {
            targets.replace(id, routed.get(id));
        }
        callback.cancel();
    }

    /** 只校验一次链结构：PostChain 加载后 passes 与目标表不再变化，避免每帧分配临时数组和字符串。 */
    @Unique
    private boolean lavaflow$vanillaBlurShape() {
        int count = passes.size();
        String[] names = new String[count];
        String[] inputs = new String[count];
        String[] outputs = new String[count];
        for (int i = 0; i < count; i++) {
            PostPass pass = passes.get(i);
            PostPassBlurAccessor accessor = (PostPassBlurAccessor) pass;
            names[i] = accessor.lavaflow$name();
            outputs[i] = String.valueOf(accessor.lavaflow$outputTargetId());
            List<PostPass.Input> list = accessor.lavaflow$inputs();
            // 只认"唯一输入且是名为 In 的双线性非深度目标输入"；有纹理输入、多输入或改名的链都不碰。
            if (list != null && list.size() == 1 && list.get(0) instanceof PostPass.TargetInput input
                    && "In".equals(input.samplerName()) && input.bilinear() && !input.depthBuffer()) {
                inputs[i] = String.valueOf(input.targetId());
            }
        }
        String internal = null;
        if (internalTargets.size() == 1) {
            Map.Entry<Identifier, PostChainConfig.InternalTarget> entry =
                    internalTargets.entrySet().iterator().next();
            PostChainConfig.InternalTarget target = entry.getValue();
            if (target.width().isEmpty() && target.height().isEmpty() && !target.persistent()) {
                internal = entry.getKey().toString();
            }
        }
        String[] externals = new String[externalTargets.size()];
        int externalIndex = 0;
        for (Identifier id : externalTargets) externals[externalIndex++] = id.toString();
        return LavaFlowBlur.vanillaBlurShape(count, names, inputs, outputs, internal, externals);
    }
}
