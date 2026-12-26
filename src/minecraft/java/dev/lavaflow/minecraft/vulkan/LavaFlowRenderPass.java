package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import org.joml.Vector4fc;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Objects;
import java.util.function.Supplier;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdBeginRenderingKHR;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdEndRenderingKHR;
import static org.lwjgl.vulkan.KHRPushDescriptor.vkCmdPushDescriptorSetKHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Vulkan 1.1 render-pass attachment and draw state.
 *
 * <p>Beginning the Vulkan render pass is deferred until the first draw. Recording nothing up front
 * is what allows attachment layouts to be handled lazily: a texture stays in its attachment layout
 * across passes that only render to it, and is transitioned to the sampled layout only when a later
 * pass actually binds it as a texture — which is known once that pass starts drawing. Blaze3D
 * issues many small render passes per frame over the same attachments, so the eager alternative
 * costs a round trip of image barriers per pass, each of which drains the pipeline between
 * attachment writes and shader reads. State set before the first draw is buffered and replayed when
 * the pass begins; a pass that never draws records nothing at all unless it carries clears.
 */
final class LavaFlowRenderPass implements RenderPassBackend {
    /** 每帧把通道序列打出来：标签、颜色附件数、有没有深度、绘制笔数、区域。 */
    /** 逐通道原始行只在 -Dlavaflow.logPassRaw=true 时打印；聚合进五秒汇总（见 LavaFlowFrameStats）。 */
    private static int passSeqIndex;
    private int seqDraws;
    /** 这一份通道提交的顶点数（索引绘制按 indexCount × instanceCount，非索引按 vertexCount × instanceCount）。 */
    private long seqVertices;
    /** 当前这一次真正录进命令缓冲的 render pass 实例已提交的顶点数：通道被拆开后清零。 */
    private long passVertices;
    /**
     * 单次 render pass 实例的顶点预算，{@code -Dlavaflow.maxPassVertices=N} 开启，缺省 0（不拆）。
     * Mali 的中间几何存储有每 render pass 上限（Errata 3781413 默认 180MB）；把一个高几何通道按
     * 顶点预算拆成多段、每段以 LOAD 续上附件，用来验证 32 区块急转视角的 VK_ERROR_DEVICE_LOST 是否
     * 由单通道几何尖峰触发。0 或未设置表示关闭，非正整数按关闭处理并警告。
     */
    private final long maxPassVertices;
    private static String maxPassVerticesRawCache;
    private static long maxPassVerticesCache;
    private static final java.util.concurrent.atomic.AtomicBoolean GEOMETRY_SPLIT_REPORTED =
            new java.util.concurrent.atomic.AtomicBoolean();



    private static final String LAYOUT_DEBUG = System.getProperty("lavaflow.debugLayoutChecks", "");
    // Layout of the VkMultiDrawIndexedInfoEXT records that multiDrawIndexed receives, as int indices.
    private static final int INDEXED_INFO_INTS = VkMultiDrawIndexedInfoEXT.SIZEOF / Integer.BYTES;
    private static final int INDEXED_INFO_FIRST_INDEX = VkMultiDrawIndexedInfoEXT.FIRSTINDEX / Integer.BYTES;
    private static final int INDEXED_INFO_INDEX_COUNT = VkMultiDrawIndexedInfoEXT.INDEXCOUNT / Integer.BYTES;
    private static final int INDEXED_INFO_VERTEX_OFFSET = VkMultiDrawIndexedInfoEXT.VERTEXOFFSET / Integer.BYTES;
    /**
     * 把 multiDrawIndexed 收到的一批记录包成一条 {@code vkCmdDrawIndexedIndirect}。默认关，用
     * -Dlavaflow.packMultiDraw=false 关掉做 A/B，true 强制开；且只在设备启用了 multiDrawIndirect 时才会走
     * （Mali-G76 报 false，所以那条路在它上面永远不生效——不要拿这台机器验证它）。
     *
     * <p>这台设备的驱动对一次 {@code vkCmdDrawIndexed} 收固定开销：同一份 Vulkan 基准里 draw_tiny 28.0 µs、
     * draw_uniform 31.3 µs，与画多少三角形几乎无关；而一个装下约 42 笔的多绘制批次只要 111.6 µs。
     * 失败的是条数，不是命令。真机实测（Mali-G76，密集地形）：逐条 133 fps → 打包 140 fps。
     *
     * <p>参数写进映射内存而不是 device-local：后者要一次 {@code vkCmdCopyBuffer}，而拷贝录在通道内，
     * 通道内的屏障只许命名图形阶段，唯一合法解法是拆通道——这台设备拆一次 0.67 ms，每批拆一次就把
     * 收益赔光。映射块属于本提交槽位，写入发生在提交之前，按主机写入的可见性保证无需屏障。
     */
    private static final Boolean PACK_MULTIDRAW_OVERRIDE =
            System.getProperty("lavaflow.packMultiDraw") == null ? null
                    : Boolean.valueOf(System.getProperty("lavaflow.packMultiDraw"));

    /** 设备报了 multiDrawIndirect 且上限 >1 就默认打包；没有这个能力时 count>1 是非法下发。 */
    private boolean packMultiDraw() {
        if (PACK_MULTIDRAW_OVERRIDE != null) return PACK_MULTIDRAW_OVERRIDE;
        return context.multiDrawIndirect() && context.maxDrawIndirectCount() > 1;
    }
    /** 打包参数用的直接内存，按需增长后复用。 */
    private ByteBuffer packedCommands = MemoryUtil.memAlloc(4096);

    private final LavaFlowCommandEncoder encoder;
    private final LavaFlowVulkanContext context;
    private final RenderPassDescriptor descriptor;
    private final int outputWidth;
    private final int outputHeight;
    private final long renderPass;
    private final LavaFlowGpuTextureView[] colorViews;
    private final LavaFlowGpuTextureView depthView;
    private final boolean hasClears;
    // One slot per uniform the bound pipeline was compiled with, in the same order as the frontend's
    // uniform indices: 26.3 resolves a uniform name to its slot in the frontend and hands the backend
    // (index, value) pairs. Sized in setPipeline, then filled by setUniform.
    private final ArrayList<Object> uniforms = new ArrayList<>();
    private LavaFlowRenderPipeline pipeline;

    // 诊断开关：-Dlavaflow.debugDraws=true 时记开头若干帧的间接绘制与地形绘制摘要。
    // 与 26.4 同源；日志行在一帧内有上限，不会刷屏。
    private static final boolean DEBUG_DRAWS = Boolean.getBoolean("lavaflow.debugDraws");
    private static final java.util.Set<String> SEEN_DRAW_KINDS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.Set<String> SEEN_PIPELINES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void notePipeline(String name) {
        if (!DEBUG_DRAWS) return;
        if (!SEEN_PIPELINES.add(name)) return;
        System.getLogger("LavaFlow").log(System.Logger.Level.INFO, "pass-pipeline " + name);
    }

    private void noteDrawKind(String kind) {
        if (!DEBUG_DRAWS) return;
        if (!SEEN_DRAW_KINDS.add(kind)) return;
        System.getLogger("LavaFlow").log(System.Logger.Level.INFO,
                "draw-kind " + kind + " pipeline=" + pipelineName());
    }
    private static long drawLogFrame = -1;
    private static int drawLogThisFrame = 0;
    /** 地形绘制摘要的条数上限，从第一笔地形绘制开始数。 */
    private static final int TERRAIN_DRAW_LOG_CAP = 400;
    private static int terrainDrawsLogged;

    private void logIndexedDraw(int indexCount, int firstIndex, int baseVertex) {
        String name = pipelineName();
        if (!name.contains("terrain") && !name.contains("water")) return;
        if (terrainDrawsLogged >= TERRAIN_DRAW_LOG_CAP
                && !LavaFlowDataWatch.overlapping(LavaFlowFrameStats.totalFrames())) return;
        terrainDrawsLogged++;
        StringBuilder line = new StringBuilder(192);
        line.append("terrain-draw #").append(terrainDrawsLogged)
                .append(" frame=").append(LavaFlowFrameStats.totalFrames()).append(' ').append(name)
                .append(" indexCount=").append(indexCount).append(" firstIndex=").append(firstIndex)
                .append(" baseVertex=").append(baseVertex)
                .append(" vbuf0=").append(Long.toHexString(encoder.boundVertexHandle(0)))
                .append("+").append(encoder.boundVertexOffset(0))
                .append(" ibuf=").append(Long.toHexString(encoder.boundIndexHandle()))
                .append(" itype=").append(encoder.boundIndexType());
        for (int i = 0; i < uniforms.size(); i++) {
            if (uniforms.get(i) instanceof GpuBufferSlice slice) {
                line.append(" u").append(i).append('=')
                        .append(Long.toHexString(((LavaFlowGpuBuffer) slice.buffer()).handle()))
                        .append('@').append(slice.offset());
            }
        }
        System.getLogger("LavaFlow").log(System.Logger.Level.INFO, line.toString());
    }

    private void logIndirectDraw(GpuBufferSlice buffer, int count) {
        long frame = LavaFlowFrameStats.totalFrames();
        if (frame > 240) return;
        if (frame != drawLogFrame) {
            drawLogFrame = frame;
            drawLogThisFrame = 0;
        }
        if (drawLogThisFrame >= 3) return;
        drawLogThisFrame++;
        System.getLogger("LavaFlow").log(System.Logger.Level.INFO,
                "indirect pipeline=" + pipelineName()
                        + " count=" + count + " offset=" + buffer.offset() + " frame=" + frame);
    }
    private boolean descriptorsDirty = true;
    private LavaFlowGpuBuffer watchedVertexBuffer;
    private long watchedVertexOffset;
    private LavaFlowGpuBuffer watchedIndexBuffer;
    private boolean begun;
    private boolean ended;

    // Fixed-function state buffered until the pass begins; recorded directly afterwards.
    private int scissorX;
    private int scissorY;
    private int scissorWidth;
    private int scissorHeight;
    private final long[] pendingVertexBuffers = new long[RenderPass.MAX_VERTEX_BUFFERS];
    private final long[] pendingVertexOffsets = new long[RenderPass.MAX_VERTEX_BUFFERS];
    // Scratch arrays for the descriptor-set path. That path runs on every descriptor change rather than
    // once per set — a set is only allocated when a binding combination has not been seen before — so the
    // garbage it used to produce was worth removing. They are sized exactly to the binding count because
    // the cache key hashes the whole array: a longer one would put its tail into the key. Safe to
    // overwrite on return — the cache copies the key it retains (see allocateAndStore).
    private long[] keyScratch = new long[0];
    private long[] resourceScratch = new long[0];
    // The legacy path rebuilds its attachment list on every pass begin. That array is read once on the
    // way into legacyFramebuffer, which copies the key it retains, so one array can serve every call and
    // is grown only when the attachment count changes — the same shape as the two above.
    private long[] attachmentScratch = new long[0];
    // Descriptor lookups reuse one key: the array it points at is the scratch above, and allocateAndStore
    // copies whatever it retains, so the probe never lands in a map. That removes the per-push Key object
    // (~15 a frame) without touching the cache's identity rules.
    private final LavaFlowDescriptorCache.Key keyProbe = new LavaFlowDescriptorCache.Key();
    // sampledTextures() runs on every descriptor push and on every pass begin, so its list is filled in
    // place rather than allocated per call. Callers that may re-enter the fill (pushDescriptors ->
    // splitForSampledTransitions) hand the filled list down instead of calling back in.
    private final List<LavaFlowGpuTexture> sampledScratch = new ArrayList<>();
    /** 采样纹理集合的代：只在"绑定变化"时自增，见 sampledTextures()。 */
    private int sampledEpoch;
    private int sampledScannedEpoch = -1;
    // The legacy path builds its format/load-op arrays once, at construction; the all-load variant used
    // when the pass is split is built once too. Both are keyed by the render pass cache, which copies
    // what it retains, so reusing one pair of arrays is safe.
    private int[] colorFormats;
    private int[] colorLoadOps;
    private long resumeRenderPass;
    /** 本通道 beginLegacy 时用的 framebuffer 句柄；通道合并的比对键。dynamic 路径不用。 */
    private long legacyFramebuffer;
    private int pendingVertexMask;
    // The slot-local index of this pass's start timestamp, or -1 when per-pass timing is off.
    private int timedPass = -1;

    /** 写入型通道收尾把 atlas/Lightmap 落回 SAMPLED；-Dlavaflow.noSampledHandoff=true 可关。 */
    private static final boolean SAMPLED_HANDOFF = !Boolean.getBoolean("lavaflow.noSampledHandoff");
    private long pendingIndexBuffer;
    private int pendingIndexType = -1;

    LavaFlowRenderPass(LavaFlowCommandEncoder encoder, RenderPassDescriptor descriptor) {
        this.encoder = encoder;
        this.context = encoder.device().context();
        this.descriptor = descriptor;
        this.maxPassVertices = maxPassVerticesSetting();

        List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colors = descriptor.colorAttachments();
        RenderPassDescriptor.Attachment<OptionalDouble> depth = descriptor.depthAttachment();
        GpuTextureView extentView = null;
        for (RenderPassDescriptor.Attachment<Optional<Vector4fc>> attachment : colors) {
            if (attachment != null) extentView = attachment.textureView();
        }
        if (extentView == null && depth != null) extentView = depth.textureView();
        if (extentView == null) throw new IllegalArgumentException("Render pass has no attachments");
        outputWidth = extentView.getWidth(0);
        outputHeight = extentView.getHeight(0);

        colorViews = new LavaFlowGpuTextureView[colors.size()];
        boolean clears = depth != null && depth.clearValue().isPresent();
        for (int i = 0; i < colors.size(); i++) {
            RenderPassDescriptor.Attachment<Optional<Vector4fc>> attachment = colors.get(i);
            if (attachment == null) continue;
            colorViews[i] = view(attachment.textureView());
            clears |= attachment.clearValue().isPresent();
        }
        depthView = depth == null ? null : view(depth.textureView());
        hasClears = clears;

        if (context.dynamicRendering()) {
            renderPass = 0;
        } else {
            colorFormats = new int[colors.size()];
            colorLoadOps = new int[colors.size()];
            for (int i = 0; i < colors.size(); i++) {
                if (colorViews[i] == null) {
                    colorFormats[i] = VK_FORMAT_UNDEFINED;
                    colorLoadOps[i] = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
                } else {
                    colorFormats[i] = LavaFlowVk.format(colorViews[i].texture().getFormat());
                    colorLoadOps[i] = colors.get(i).clearValue().isPresent()
                            ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD;
                }
            }
            int depthFormat = depthView == null ? VK_FORMAT_UNDEFINED
                    : LavaFlowVk.format(depthView.texture().getFormat());
            int depthLoadOp = depth == null || depth.clearValue().isEmpty()
                    ? VK_ATTACHMENT_LOAD_OP_LOAD : VK_ATTACHMENT_LOAD_OP_CLEAR;
            // 有推迟到通道内的深度清屏时载入没有意义；但只有 ensureBegun 真会就地清
            // （渲染区域覆盖整张深度图）时才能降成 DONT_CARE。部分覆盖时 ensureBegun
            // 会退回通道外 clearDepthImmediate，这里保持 LOAD 才能载入清后的深度
            // （按深度图自己的尺寸判断，与 ensureBegun 同源）。
            if (depthView != null && depthLoadOp == VK_ATTACHMENT_LOAD_OP_LOAD
                    && encoder.hasPendingDepthClear(depthView.texture())) {
                RenderPass.RenderArea area = descriptor.renderArea();
                boolean fullArea = area.x() == 0 && area.y() == 0
                        && area.width() == depthView.texture().getWidth(0)
                        && area.height() == depthView.texture().getHeight(0);
                if (fullArea) depthLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
            }
            renderPass = context.legacyRenderPass(colorFormats, colorLoadOps, depthFormat, depthLoadOp);
        }

        RenderPass.RenderArea area = descriptor.renderArea();
        scissorX = area.x();
        scissorY = area.y();
        scissorWidth = area.width();
        scissorHeight = area.height();
    }

    /**
     * Records everything the first draw depends on: layout transitions, the render pass begin, and
     * the state calls buffered so far. Layout transitions must precede the begin, which is why the
     * begin waits for the first draw — only then is it known which bound textures still need to
     * leave their attachment layout.
     */
    void ensureBegun() {
        if (begun) return;
        begun = true;
        // 这些转换位置相同（都在同一个 vkCmdBeginRenderPass 之前）且互不依赖，交一批发：
        // 每条各发一次全图转换就是多次 tile 冲刷，合起来只发几条按阶段对分组的屏障。
        encoder.flushPendingBarriersOut();
        // 有推迟下来的深度清屏时，先判断这个通道能不能就地清：要求渲染区域覆盖整张深度图，
        // 否则被裁掉的部分会留下旧内容——那种情况退回"进通道前先转 TRANSFER_DST 清掉"。
        // 按深度图自己的尺寸判断，不是颜色附件的：两者分辨率不同（半分辨率深度、mip 链）时，
        // 用 output 尺寸会把"只覆盖一部分"误判成整张覆盖，剩下那块留旧值。
        if (depthView != null && encoder.hasPendingDepthClear(depthView.texture())) {
            RenderPass.RenderArea area = descriptor.renderArea();
            boolean fullArea = area.x() == 0 && area.y() == 0
                    && area.width() == depthView.texture().getWidth(0)
                    && area.height() == depthView.texture().getHeight(0);
            if (!fullArea) encoder.flushPendingDepthClear(depthView.texture());
        }
        for (LavaFlowGpuTexture sampled : sampledTextures()) {
            // 这张图上还挂着一笔推迟的深度清屏，而它现在要被当采样输入读：先在通道外
            // 把它清掉，否则读到的就是清之前的内容。深度附件本身由上面的整图/退回逻辑处理。
            if (sampled != (depthView == null ? null : depthView.texture())
                    && encoder.hasPendingDepthClear(sampled)) {
                encoder.flushPendingDepthClear(sampled);
            }
        }
        encoder.transitionBatchBegin();
        try {
            for (LavaFlowGpuTexture sampled : sampledTextures()) {
                int layout = LavaFlowVk.sampledLayout();
                if (sampled.layout() != layout) {
                    encoder.transition(sampled, layout);
                }
            }
            for (LavaFlowGpuTextureView view : colorViews) {
                if (view != null) encoder.transition(view.texture(), LavaFlowVk.colorAttachmentLayout());
            }
            if (depthView != null) {
                encoder.transition(depthView.texture(), LavaFlowVk.depthAttachmentLayout());
            }
        } finally {
            encoder.transitionBatchEnd();
        }
        if (!LAYOUT_DEBUG.isEmpty()) debugValidateLayouts();
        // Outside the render pass on purpose: the timestamps bracket begin..end, and recording them inside
        // would put pipeline work between the tile load and the tile store this is meant to measure.
        try (MemoryStack stack = stackPush()) {
            // 计时槽要在 begin 之后取：beginLegacy 若续画进挂起的通道，这里拿到的就是那份通道尚未写
            // 时间戳的同一槽；若续画失败，endPassNow 已把挂起通道的时间戳写掉并推进计数，这里才拿到
            // 下一个空槽。反过来先取槽再 begin，会把新通道的标签写进挂起通道的槽，续画失败时同一槽
            // 被写两次时间戳、多出一个从没写过的查询。
            if (context.dynamicRendering()) beginDynamic(stack, false);
            else beginLegacy(stack, false);
            timedPass = encoder.beginTimedPass(this::passLabel);
            setViewport(stack);
            setScissor(stack, scissorX, scissorY, scissorWidth, scissorHeight);
        }
        if (pipeline != null) recordPipelineBind();
        if (pendingVertexMask != 0) {
            try (MemoryStack stack = stackPush()) {
                for (int slot = 0; slot < pendingVertexBuffers.length; slot++) {
                    if ((pendingVertexMask & (1 << slot)) == 0) continue;
                    LavaFlowFrameStats.vertexBufferBindRecorded();
                    vkCmdBindVertexBuffers(encoder.commandBuffer(), slot,
                            stack.longs(pendingVertexBuffers[slot]), stack.longs(pendingVertexOffsets[slot]));
                    encoder.recordVertexBound(slot, pendingVertexBuffers[slot], pendingVertexOffsets[slot]);
                }
            }
            pendingVertexMask = 0;
        }
        if (pendingIndexType >= 0) {
            LavaFlowFrameStats.indexBufferBindRecorded();
            vkCmdBindIndexBuffer(encoder.commandBuffer(), pendingIndexBuffer, 0, pendingIndexType);
            encoder.recordIndexBound(pendingIndexBuffer, pendingIndexType);
            pendingIndexType = -1;
        }
    }

    /**
     * 26.3 的 legacyRenderPass 对颜色/深度附件恒 STORE（见 LavaFlowVulkanContext.legacyRenderPass），
     * 没有 26.4 那种按附件 store() 逐个查的余地：legacy 即全存，dynamic 不参与合并直接否。
     */
    private boolean allAttachmentsStored() {
        return !context.dynamicRendering();
    }

    /**
     * Ends the pass. A pass that never began but carries clears is begun and ended empty so its
     * load-op clears still happen; one with neither draws nor clears records nothing.
     */
    void end() {
        if (ended) return;
        ended = true;
        if (!begun) {
            if (!hasClears) return;
            ensureBegun();
        }
        // 通道序列不再逐条打印：一份通道一帧里可能出现好几次，一启动就是几万行。只记进五秒汇总
        // （按通道名聚合出份数和平均绘制数），要看原始行加 -Dlavaflow.logPassRaw=true。
        if (LavaFlowFrameStats.enabled()) {
            int colors = 0;
            for (LavaFlowGpuTextureView v : colorViews) if (v != null) colors++;
            LavaFlowFrameStats.passRecorded(passLabel(), colors, seqDraws, seqVertices);
            if (LavaFlowLog.PASS_RAW) {
                LavaFlowLog.info("pass", "#" + (++passSeqIndex) + " " + passLabel() + " color=" + colors
                        + (depthView == null ? " depth=none" : " depth=present")
                        + " draws=" + seqDraws + " v=" + seqVertices
                        + " area=" + scissorWidth + "x" + scissorHeight);
            }
        }
        seqDraws = 0;
        seqVertices = 0;
        RenderPass.RenderArea endArea = descriptor.renderArea();
        boolean deferred = encoder.closePassForMerge(context.dynamicRendering(), renderPass, legacyFramebuffer,
                endArea.x(), endArea.y(), endArea.width(), endArea.height(), allAttachmentsStored(), passLabel());
        if (!deferred) {
            if (context.dynamicRendering()) cmdEndRendering(encoder.commandBuffer());
            else vkCmdEndRenderPass(encoder.commandBuffer());
        }
        // 推迟结束时不能写时间戳（只许在通道外），交给 endPassNow 在真正结束后补。
        if (deferred) encoder.deferTimedPass(timedPass);
        else encoder.endTimedPass(timedPass);
        timedPass = -1;
        // 写入型通道（贴图动画/光照）把一张图写完就结束，附件停在 COLOR_ATTACHMENT；下一份
        // 地形/实体通道采样同一张图时布局对不上，只能中途拆通道（Mali 上是一整屏 tile 的
        // 存回+LOAD）。此时通道已逻辑关闭，直接把写过的附件落回 SAMPLED。
        // 判据后来扩了一条：附件名字里含 atlas 也算。原判据只看通道名前缀，漏掉了往图集里画的
        // 离屏通道——真机每帧稳定一次 [split] ... -> UI items atlas (want=5)，拆一次 0.67 ms。
        if (SAMPLED_HANDOFF && !deferred && !encoder.renderPassOpen() && colorViews != null
                && (passLabel().startsWith("Animate") || passLabel().startsWith("Update light")
                || writesSharedAtlas())) {
            int want = LavaFlowVk.sampledLayout();
            for (LavaFlowGpuTextureView view : colorViews) {
                if (view != null && !view.texture().isClosed() && view.texture().layout() != want) {
                    encoder.transition(view.texture(), want);
                }
            }
        }
    }

    /**
     * 本通道是否把某张 atlas 当颜色附件写。图集跨通道共享：这一份写完，下一份就要采样它，所以结束时
     * 必须交回采样布局，否则下游只能拆通道来转。
     */
    private boolean writesSharedAtlas() {
        if (colorViews == null) return false;
        for (LavaFlowGpuTextureView view : colorViews) {
            if (view == null || view.texture().isClosed()) continue;
            String label = view.texture().getLabel();
            if (label != null && label.toLowerCase(java.util.Locale.ROOT).contains("atlas")) return true;
        }
        return false;
    }

    /** The frontend's name for this pass, used as the key of the per-pass GPU breakdown. */
    /** 核心 1.3 与扩展 1.1 是两个入口名；实例按 1.1 创建时核心名字不会被导出，函数指针是 null。 */
    private void cmdBeginRendering(VkCommandBuffer commandBuffer, VkRenderingInfo info) {
        if (context.core13()) org.lwjgl.vulkan.VK13.vkCmdBeginRendering(commandBuffer, info);
        else vkCmdBeginRenderingKHR(commandBuffer, info);
    }

    private void cmdEndRendering(VkCommandBuffer commandBuffer) {
        if (context.core13()) org.lwjgl.vulkan.VK13.vkCmdEndRendering(commandBuffer);
        else vkCmdEndRenderingKHR(commandBuffer);
    }

    private String passLabel() {
        var label = descriptor.label();
        String value = label == null ? null : label.get();
        return value == null || value.isEmpty() ? "unnamed" : value;
    }

    private void beginDynamic(MemoryStack stack, boolean resume) {
        // 拆通道后重开的是新的一次 render pass 实例，几何预算从零重新计。
        if (resume) passVertices = 0;
        List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colors = descriptor.colorAttachments();
        RenderPassDescriptor.Attachment<OptionalDouble> depth = descriptor.depthAttachment();
        VkRenderingAttachmentInfo.Buffer colorAttachments = VkRenderingAttachmentInfo.calloc(colors.size(), stack);
        for (int i = 0; i < colors.size(); i++) {
            RenderPassDescriptor.Attachment<Optional<Vector4fc>> attachment = colors.get(i);
            VkRenderingAttachmentInfo renderingAttachment = colorAttachments.get(i).sType$Default();
            if (attachment == null) {
                renderingAttachment.imageView(0).imageLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).storeOp(VK_ATTACHMENT_STORE_OP_DONT_CARE);
                continue;
            }
            boolean clear = !resume && attachment.clearValue().isPresent();
            renderingAttachment.imageView(colorViews[i].handle())
                    .imageLayout(LavaFlowVk.colorAttachmentLayout())
                    .loadOp(clear ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
            if (clear) {
                Vector4fc value = attachment.clearValue().get();
                renderingAttachment.clearValue().color()
                        .float32(stack.floats(value.x(), value.y(), value.z(), value.w()));
            }
        }
        VkRenderingAttachmentInfo depthAttachment = null;
        if (depthView != null) {
            boolean clear = !resume && depth.clearValue().isPresent();
            depthAttachment = VkRenderingAttachmentInfo.calloc(stack).sType$Default()
                    .imageView(depthView.handle()).imageLayout(LavaFlowVk.depthAttachmentLayout())
                    .loadOp(clear ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
            if (clear) depthAttachment.clearValue().depthStencil()
                    .depth((float) depth.clearValue().getAsDouble()).stencil(0);
        }
        RenderPass.RenderArea area = descriptor.renderArea();
        VkRenderingInfo rendering = VkRenderingInfo.calloc(stack).sType$Default()
                .layerCount(1).viewMask(0).pColorAttachments(colorAttachments);
        rendering.renderArea().offset().set(area.x(), area.y());
        rendering.renderArea().extent().set(area.width(), area.height());
        if (depthAttachment != null) rendering.pDepthAttachment(depthAttachment);
        cmdBeginRendering(encoder.commandBuffer(), rendering);
    }

    private void beginLegacy(MemoryStack stack, boolean resume) {
        // 拆通道后重开的是新的一次 render pass 实例，几何预算从零重新计。
        if (resume) passVertices = 0;
        List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colors = descriptor.colorAttachments();
        RenderPassDescriptor.Attachment<OptionalDouble> depth = descriptor.depthAttachment();
        int attachmentCount = depthView == null ? 0 : 1;
        for (LavaFlowGpuTextureView view : colorViews) if (view != null) attachmentCount++;
        if (attachmentScratch.length != attachmentCount) attachmentScratch = new long[attachmentCount];
        long[] views = attachmentScratch;
        VkClearValue.Buffer clearValues = VkClearValue.calloc(attachmentCount, stack);
        int attachmentIndex = 0;
        for (int i = 0; i < colorViews.length; i++) {
            LavaFlowGpuTextureView view = colorViews[i];
            if (view == null) continue;
            views[attachmentIndex] = view.handle();
            Optional<Vector4fc> clear = resume ? Optional.empty() : colors.get(i).clearValue();
            if (clear.isPresent()) {
                Vector4fc value = clear.get();
                clearValues.get(attachmentIndex).color()
                        .float32(stack.floats(value.x(), value.y(), value.z(), value.w()));
            }
            attachmentIndex++;
        }
        if (depthView != null) {
            views[attachmentIndex] = depthView.handle();
            if (!resume && depth.clearValue().isPresent()) clearValues.get(attachmentIndex).depthStencil()
                    .depth((float) depth.clearValue().getAsDouble()).stencil(0);
        }
        long beginRenderPass = resume ? resumeRenderPass() : renderPass;
        long framebuffer = context.legacyFramebuffer(beginRenderPass, views, outputWidth, outputHeight);
        RenderPass.RenderArea area = descriptor.renderArea();
        if (!resume) {
            legacyFramebuffer = framebuffer;
            if (encoder.resumeIntoPass(false, beginRenderPass, framebuffer,
                    area.x(), area.y(), area.width(), area.height(), passLabel(), hasClears)) {
                return;
            }
            encoder.noteMergeCandidate(false, beginRenderPass, framebuffer,
                    area.x(), area.y(), area.width(), area.height(), passLabel(), hasClears);
        }
        VkRenderPassBeginInfo begin = VkRenderPassBeginInfo.calloc(stack).sType$Default()
                .renderPass(beginRenderPass).framebuffer(framebuffer).pClearValues(clearValues);
        begin.renderArea().offset().set(area.x(), area.y());
        begin.renderArea().extent().set(area.width(), area.height());
        // 没有深度附件时记 0：留旧句柄会让"挂起通道里清深度"和推迟清屏判到上一份通道的图上。
        // 记的是深度**纹理**的句柄，不是视图：clearDepthTexture 拿到的是纹理，两边比的是同一个东西。
        // 原来记的是视图句柄，texture.handle() == lastDepthAttachment 永远不成立，通道内清屏与推迟清屏都失效。
        encoder.noteDepthAttachment(depthView != null ? depthView.texture().handle() : 0L);
        vkCmdBeginRenderPass(encoder.commandBuffer(), begin, VK_SUBPASS_CONTENTS_INLINE);
        if (!resume && depthView != null) {
            Double pendingDepth = encoder.takePendingDepthClear(depthView.texture());
            if (pendingDepth != null) {
                encoder.depthDebug("begin " + passLabel() + " pending=" + pendingDepth
                        + " appliedInline=" + !depth.clearValue().isPresent());
            }
            if (pendingDepth != null && !depth.clearValue().isPresent()) {
                try (MemoryStack clearStack = stackPush()) {
                    VkClearAttachment.Buffer attachments = VkClearAttachment.calloc(1, clearStack);
                    attachments.get(0).aspectMask(LavaFlowVk.aspect(depthView.texture().getFormat()))
                            .colorAttachment(0);
                    attachments.get(0).clearValue().depthStencil().depth((float) (double) pendingDepth).stencil(0);
                    VkClearRect.Buffer rect = VkClearRect.calloc(1, clearStack);
                    rect.get(0).rect().offset().set(area.x(), area.y());
                    rect.get(0).rect().extent().set(area.width(), area.height());
                    rect.get(0).baseArrayLayer(0).layerCount(1);
                    vkCmdClearAttachments(encoder.commandBuffer(), attachments, rect);
                }
            }
        }
    }

    /**
     * The all-load variant of this pass's render pass, used when the pass is split mid-way. Load ops
     * do not affect render-pass compatibility, so pipelines built against the original stay valid.
     */
    private long resumeRenderPass() {
        if (resumeRenderPass != 0) return resumeRenderPass;
        // Formats are the ones built at construction; only the load ops differ (all LOAD so the split
        // does not lose the first half of the pass).
        for (int i = 0; i < colorLoadOps.length; i++) {
            if (colorViews[i] != null) colorLoadOps[i] = VK_ATTACHMENT_LOAD_OP_LOAD;
        }
        int depthFormat = depthView == null ? VK_FORMAT_UNDEFINED
                : LavaFlowVk.format(depthView.texture().getFormat());
        resumeRenderPass = context.legacyRenderPass(colorFormats, colorLoadOps, depthFormat,
                VK_ATTACHMENT_LOAD_OP_LOAD);
        return resumeRenderPass;
    }

    /**
     * 读 {@code -Dlavaflow.maxPassVertices=N}，按原始字符串缓存：测试会在同一 JVM 里改开关，
     * 所以每个新通道构造时都重新查一次；非正整数与无法解析的值按 0（关闭）处理并警告一次。
     */
    private static long maxPassVerticesSetting() {
        String raw = System.getProperty("lavaflow.maxPassVertices");
        if (raw == null || raw.isBlank()) {
            maxPassVerticesRawCache = null;
            maxPassVerticesCache = 0L;
            return 0L;
        }
        raw = raw.trim();
        if (raw.equals(maxPassVerticesRawCache)) return maxPassVerticesCache;
        long parsed = 0L;
        try {
            long value = Long.parseLong(raw);
            if (value > 0L) parsed = value;
            else if (value != 0L) {
                LavaFlowLog.warn("config", "lavaflow.maxPassVertices=\"" + raw + "\" 不是正整数，按关闭(0)处理");
            }
        } catch (NumberFormatException ignored) {
            LavaFlowLog.warn("config", "lavaflow.maxPassVertices=\"" + raw + "\" 不是正整数，按关闭(0)处理");
        }
        maxPassVerticesRawCache = raw;
        maxPassVerticesCache = parsed;
        return parsed;
    }

    /** 一笔绘制会提交的顶点数；非正数按 0 计，避免负数或溢出污染预算。 */
    private static long verticesOf(int count, int instances) {
        if (count <= 0 || instances <= 0) return 0L;
        return (long) count * instances;
    }

    /**
     * 在录制这一笔绘制之前检查本通道实例的顶点预算，超了就把通道拆开、以 LOAD 续上附件再画。
     * 本段一笔都还没画时不拆——一笔绘制本身无法再分。
     */
    private void maybeSplitForGeometryBudget(long incomingVertices) {
        if (maxPassVertices <= 0L || incomingVertices <= 0L) return;
        if (!begun || ended || passVertices == 0L) return;
        if (passVertices + incomingVertices <= maxPassVertices) return;
        splitPassForGeometryBudget();
    }

    private void splitPassForGeometryBudget() {
        LavaFlowFrameStats.passSplit();
        LavaFlowFrameStats.passGeometrySplit();
        if (GEOMETRY_SPLIT_REPORTED.compareAndSet(false, true)) {
            LavaFlowLog.info("pass", "[split] geometry budget engaged: maxPassVertices=" + maxPassVertices
                    + " pass=\"" + passLabel() + "\"");
        }
        if (context.dynamicRendering()) cmdEndRendering(encoder.commandBuffer());
        else vkCmdEndRenderPass(encoder.commandBuffer());
        encoder.markRenderPassClosed();
        try (MemoryStack stack = stackPush()) {
            if (context.dynamicRendering()) beginDynamic(stack, true);
            else beginLegacy(stack, true);
        }
        encoder.markRenderPassOpen();
        passVertices = 0L;
    }

    /** 记一笔已录制的顶点数：seq 供五秒汇总按通道聚合，pass 供单通道几何预算判断。 */
    private void noteDrawVertices(long vertices) {
        if (vertices <= 0L) return;
        seqVertices += vertices;
        passVertices += vertices;
    }

    /**
     * 绘制前把"缓冲写对后续读取可见"这件事结掉。
     *
     * <p>通道外直接发一条全局屏障。通道内则必须先把通道拆开再发：屏障在通道里只许命名图形阶段
     * （VUID-vkCmdPipelineBarrier-None-07892），而写缓冲区的是 vkCmdCopyBuffer，属于 TRANSFER 阶段，
     * 图形阶段覆盖不到它的写。等通道结束也不行 —— 同一通道里后面那个绘制读的就是刚写过的顶点/索引
     * 缓冲，读的时候屏障还没到，真机表现就是个别的三角形被拉得极远。
     */
    private void flushPendingBufferBarrier() {
        if (!encoder.bufferWriteBarrierPending() && !encoder.inPassBufferWritePending()) return;
        if (begun && !ended && encoder.inPassBufferWritePending()) {
            splitPassForBufferBarrier();
            return;
        }
        encoder.flushBufferWriteBarrier();
    }

    /**
     * 结束通道，在通道外把缓冲写屏障发掉，再带着载入操作重开。
     *
     * <p>管线、顶点/索引绑定、描述符、动态状态都是命令缓冲状态，跨边界保持，不需要重绑。
     */
    private void splitPassForBufferBarrier() {
        LavaFlowFrameStats.passSplit();
        if (context.dynamicRendering()) cmdEndRendering(encoder.commandBuffer());
        else vkCmdEndRenderPass(encoder.commandBuffer());
        // 先标记关闭：记到通道外那一侧，flushBufferWriteBarrier 才会用 ALL_COMMANDS 而不是通道内那套。
        encoder.markRenderPassClosed();
        try (MemoryStack stack = stackPush()) {
            encoder.moveInPassBufferWriteBarriersOut();
            encoder.flushBufferWriteBarrier();
            if (context.dynamicRendering()) beginDynamic(stack, true);
            else beginLegacy(stack, true);
        }
        encoder.markRenderPassOpen();
    }

    /**
     * Ends the running pass, transitions every bound texture to the sampled layout, and resumes the
     * pass with load ops so no contents are lost.
     *
     * <p>Needed when a texture is bound for sampling after the pass has begun while still in an
     * attachment layout: barriers cannot be recorded inside a render pass. Dynamic state, the bound
     * pipeline, and descriptor bindings are command-buffer state and survive the boundary untouched.
     */
    private void splitForSampledTransitions(List<LavaFlowGpuTexture> sampled) {
        LavaFlowFrameStats.passSplit();
        if (context.dynamicRendering()) cmdEndRendering(encoder.commandBuffer());
        else vkCmdEndRenderPass(encoder.commandBuffer());
        encoder.transitionBatchBegin();
        try {
            for (LavaFlowGpuTexture texture : sampled) {
                int layout = LavaFlowVk.sampledLayout();
                if (texture.layout() != layout) {
                    encoder.transition(texture, layout);
                }
            }
        } finally {
            encoder.transitionBatchEnd();
        }
        try (MemoryStack stack = stackPush()) {
            if (context.dynamicRendering()) beginDynamic(stack, true);
            else beginLegacy(stack, true);
        }
    }

    /**
     * Layout precondition checks for render-pass begin. Mali enforces the Vulkan spec far more
     * strictly than desktop drivers: an attachment or sampled texture left in an incompatible layout
     * surfaces as texture corruption/tearing rather than a validation error. With
     * -Dlavaflow.debugLayoutChecks=throw this throws (with the offending texture identity and its
     * raw layout value) so the exact violation can be pinpointed on-device; with the flag set to any
     * other non-empty value it only warns.
     */
    private void debugValidateLayouts() {
        for (LavaFlowGpuTexture t : sampledTextures()) {
            int l = t.layout();
            if (l != VK_IMAGE_LAYOUT_GENERAL && l != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
                report("Sampled texture " + System.identityHashCode(t) + " has pre-begin layout " + l
                        + " (expected GENERAL or SHADER_READ_ONLY_OPTIMAL)");
            }
        }
        for (LavaFlowGpuTextureView view : colorViews) {
            if (view == null) continue;
            int l = view.texture().layout();
            if (l != VK_IMAGE_LAYOUT_GENERAL && l != VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL) {
                report("Color attachment " + System.identityHashCode(view.texture()) + " has pre-begin layout " + l
                        + " (expected GENERAL or COLOR_ATTACHMENT_OPTIMAL)");
            }
        }
        if (depthView != null) {
            int l = depthView.texture().layout();
            if (l != VK_IMAGE_LAYOUT_GENERAL && l != VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL) {
                report("Depth attachment " + System.identityHashCode(depthView.texture()) + " has pre-begin layout " + l
                        + " (expected GENERAL or DEPTH_STENCIL_ATTACHMENT_OPTIMAL)");
            }
        }
    }

    private static void report(String message) {
        if (LAYOUT_DEBUG.equals("throw")) throw new IllegalStateException("[lavaflow:layout] " + message);
        LavaFlowLog.warn("layout", message);
    }

    private void setViewport(MemoryStack stack) {
        VkViewport.Buffer viewport = VkViewport.calloc(1, stack).x(0).y(0)
                .width(outputWidth).height(outputHeight).minDepth(0).maxDepth(1);
        vkCmdSetViewport(encoder.commandBuffer(), 0, viewport);
    }

    private void setScissor(MemoryStack stack, int x, int y, int width, int height) {
        VkRect2D.Buffer scissor = VkRect2D.calloc(1, stack);
        scissor.offset().set(x, y);
        scissor.extent().set(width, height);
        vkCmdSetScissor(encoder.commandBuffer(), 0, scissor);
    }

    private void recordPipelineBind() {
        LavaFlowFrameStats.pipelineBindRecorded();
        int depthVkFormat = depthView == null ? VK_FORMAT_UNDEFINED
                : LavaFlowVk.format(depthView.texture().getFormat());
        vkCmdBindPipeline(encoder.commandBuffer(), VK_PIPELINE_BIND_POINT_GRAPHICS,
                pipeline.pipelineFor(depthVkFormat, renderPass));
    }

    boolean hasDepth() { return descriptor.depthAttachment() != null; }


    @Override public void pushDebugGroup(Supplier<String> label) {}
    @Override public void popDebugGroup() {}
    @Override public void setPipeline(BackendRenderPipeline pipeline) {
        if (!(pipeline instanceof LavaFlowRenderPipeline lavaPipeline)) {
            throw new IllegalArgumentException("Pipeline must be a LavaFlowRenderPipeline");
        }
        if (LavaFlowElision.PIPELINE && this.pipeline == lavaPipeline) {
            // Elided here is only the vkCmdBindPipeline recording, not the accounting: the counters
            // describe what the frontend does, and hiding repeat calls would paint rebind_ratio as 0.
            LavaFlowFrameStats.pipelineBind(true);
            return;
        }
        LavaFlowFrameStats.pipelineBind(false);
        this.pipeline = lavaPipeline;
        notePipeline(lavaPipeline.name());
        // One slot per compiled uniform; the frontend replays the uniforms it already holds right after
        // this call, and 26.3 resolves names to slots there rather than here.
        int uniformCount = lavaPipeline.entries().size();
        uniforms.clear();
        // Capacity is kept between passes, so only the first pass allocates; the fill avoids the
        // nCopies wrapper and its iterator that the clear-and-addAll form produced on every pass.
        uniforms.ensureCapacity(uniformCount);
        for (int i = 0; i < uniformCount; i++) uniforms.add(null);
        if (begun) recordPipelineBind();
        descriptorsDirty = true;
        sampledEpoch++;
    }
    @Override public void setUniform(int index, Object value) {
        if (index < 0 || index >= uniforms.size()) {
            throw new IllegalStateException("Uniform index " + index + " is outside the bound pipeline's "
                    + uniforms.size() + " uniforms");
        }
        if (LavaFlowElision.UNIFORM && Objects.equals(uniforms.get(index), value)) {
            return;
        }
        uniforms.set(index, value);
        LavaFlowFrameStats.uniformChanged();
        descriptorsDirty = true;
        // 缓冲切片不影响采样纹理集合；纹理型 uniform 才会。
        if (!(value instanceof GpuBufferSlice)) sampledEpoch++;
    }
    @Override public void pushConstants(ByteBuffer value) {
        if (pipeline == null) throw new IllegalStateException("Must bind a pipeline before pushing constants");
        vkCmdPushConstants(encoder.commandBuffer(), pipeline.pipelineLayout(), Integer.MAX_VALUE, 0, value);
    }
    @Override public void enableScissor(int x, int y, int width, int height) {
        if (begun) {
            try (MemoryStack stack = stackPush()) { setScissor(stack, x, y, width, height); }
        } else {
            scissorX = x;
            scissorY = y;
            scissorWidth = width;
            scissorHeight = height;
        }
    }
    @Override public void disableScissor() {
        RenderPass.RenderArea area = descriptor.renderArea();
        enableScissor(area.x(), area.y(), area.width(), area.height());
    }
    @Override public void setVertexBuffer(int slot, GpuBufferSlice buffer) {
        if (buffer == null) {
            // The frontend means "leave this binding alone", not "bind nothing": Minecraft's own Vulkan and GL
            // backends both return here without recording a thing. Passing VK_NULL_HANDLE through is legal by
            // the letter of the spec (VUID-vkCmdBindVertexBuffers-pBuffers-parameter allows null elements, and
            // an attribute bound to a null binding reads as zero), but a Vivo PD2284 (Mali-G610 MC6, driver
            // 32.1.0) took SIGSEGV inside libGLES_mali.so+0x1664004 while recording exactly this call —
            // si_addr=0x20 with R1=0, the driver dereferencing the null handle it was handed. The vanilla cloud
            // renderer asks for it once per frame: CloudRenderer.render calls setVertexBuffer(0, null) and reads
            // its geometry out of the CloudFaces/CloudInfo storage buffers, so without this the first clouds
            // draw of a world kills the process on that GPU. Sodium replaces that path, which is why only the
            // Sodium-free device hit it.
            return;
        }
        long handle = ((LavaFlowGpuBuffer) buffer.buffer()).handle();
        encoder.noteBufferTouched(handle);
        long offset = buffer.offset();
        if (slot == 0) {
            watchedVertexBuffer = (LavaFlowGpuBuffer) buffer.buffer();
            watchedVertexOffset = offset;
        }
        // A device run measured 92.8 recorded vertex binds per frame against 92.8 draws: the frontend asks for
        // the same slot over and over, and each request that matches what is already bound would change
        // nothing. The same bargain as setPipeline and setUniform — the request is counted either way, only the
        // command is dropped — but the question has to be asked against the encoder's record rather than the
        // pass's, because a binding outlives the pass it was recorded in.
        boolean repeated = LavaFlowElision.VERTEX && encoder.vertexBound(slot, handle, offset);
        LavaFlowFrameStats.vertexBufferBindCalled(repeated);
        if (repeated) return;
        if (begun) {
            try (MemoryStack stack = stackPush()) {
                LavaFlowFrameStats.vertexBufferBindRecorded();
                vkCmdBindVertexBuffers(encoder.commandBuffer(), slot, stack.longs(handle), stack.longs(offset));
            }
            encoder.recordVertexBound(slot, handle, offset);
        } else {
            pendingVertexBuffers[slot] = handle;
            pendingVertexOffsets[slot] = offset;
            pendingVertexMask |= 1 << slot;
        }
    }
    @Override public void setIndexBuffer(GpuBuffer buffer, IndexType type) {
        long handle = ((LavaFlowGpuBuffer) buffer).handle();
        encoder.noteBufferTouched(handle);
        watchedIndexBuffer = (LavaFlowGpuBuffer) buffer;
        int vkType = type == IndexType.SHORT ? VK_INDEX_TYPE_UINT16 : VK_INDEX_TYPE_UINT32;
        // Same bargain as setVertexBuffer: the request is not hidden from the frontend's counters, only
        // the redundant vkCmdBindIndexBuffer is dropped. The binding outlives the pass it was recorded
        // in, so the question goes to the encoder.
        boolean repeated = LavaFlowElision.INDEX && encoder.indexBound(handle, vkType);
        LavaFlowFrameStats.indexBufferBindCalled(repeated);
        if (repeated) return;
        if (begun) {
            LavaFlowFrameStats.indexBufferBindRecorded();
            vkCmdBindIndexBuffer(encoder.commandBuffer(), handle, 0, vkType);
            encoder.recordIndexBound(handle, vkType);
        } else {
            pendingIndexBuffer = handle;
            pendingIndexType = vkType;
        }
    }
    /**
     * 把这一笔绘制正在用的顶点/索引缓冲登记给上传哨兵。
     *
     * <p>哨兵不认识地形用的缓冲，只能跟着绘制学：登记过之后，它盯的就只是这几个句柄的上传，
     * 于是菜单、GUI、贴图的上传既不会占用它的行数预算，也不会被它按 28 字节一行误读。
     */
    /** 当前管线的名字，未绑定时为空串；名字缺失也一律回落成空串（后端不保证非空）。 */
    private String pipelineName() {
        if (pipeline == null) return "";
        String name = pipeline.name();
        return name == null ? "" : name;
    }

    private void noteTerrainHandles() {
        String name = pipelineName();
        if (!name.contains("terrain") && !name.contains("water")) return;
        LavaFlowDataWatch.watchDraw(encoder.boundVertexHandle(0), encoder.boundIndexHandle());
    }

    @Override public void drawIndexed(int indexCount, int instanceCount, int firstIndex, int baseVertex, int firstInstance) {
        long vertices = verticesOf(indexCount, instanceCount);
        seqDraws++;
        flushPendingBufferBarrier();
        maybeSplitForGeometryBudget(vertices);
        pushDescriptors();
        noteDrawKind("drawIndexed");
        if (DEBUG_DRAWS) logIndexedDraw(indexCount, firstIndex, baseVertex);
        if (LavaFlowDrawCheck.ENABLED) {
            LavaFlowDrawCheck.check(LavaFlowFrameStats.totalFrames(), pipelineName(),
                    watchedVertexBuffer, watchedVertexOffset, baseVertex, watchedIndexBuffer,
                    encoder.boundIndexType() == VK_INDEX_TYPE_UINT16 ? 2 : 4, firstIndex, indexCount);
        }
        if (LavaFlowDataWatch.ENABLED) noteTerrainHandles();
        noteDrawVertices(vertices);
        vkCmdDrawIndexed(encoder.commandBuffer(), indexCount, instanceCount, firstIndex, baseVertex, firstInstance);
    }
    /**
     * Records interleaved indexed draws packed as {@code VkMultiDrawIndexedInfoEXT} records.
     *
     * <p>Emulated with one {@code vkCmdDrawIndexed} per record. LavaFlow targets Vulkan 1.1 devices
     * that do not expose {@code VK_EXT_multi_draw}, so there is no single-command form to use. The
     * emulation still avoids the indirect-parameter buffer a caller would otherwise need, which is
     * host-visible memory the GPU has to read back per draw.
     */
    @Override public void multiDrawIndexed(IntBuffer indexInfo, int instanceCount, int firstInstance, int drawCount) {
        flushPendingBufferBarrier();
        if (drawCount <= 0) return;
        pushDescriptors();
        VkCommandBuffer commandBuffer = encoder.commandBuffer();
        // 只有设备真的启用了 multiDrawIndirect 才打包：未启用时 count>1 的 vkCmdDrawIndexedIndirect
        // 按规范是非法的（drawCount 必须为 1），驱动"照做"是幸运而不是保证。Mali-G76 上这个核心
        // 特性报的是 false（见真机日志 "device core features: multiDrawIndirect=false"）。
        if (packMultiDraw() && drawCount > 1 && instanceCount > 0 && context.multiDrawIndirect()) {
            packAndDrawIndirect(commandBuffer, indexInfo, instanceCount, firstInstance, drawCount);
            return;
        }
        if (indexInfo.isDirect()) {
            int requiredInts = drawCount * (VkMultiDrawIndexedInfoEXT.SIZEOF / Integer.BYTES);
            if (requiredInts > indexInfo.remaining()) {
                throw new IllegalArgumentException("drawCount " + drawCount + " requires " + requiredInts
                        + " ints but indexInfo has only " + indexInfo.remaining() + " remaining");
            }
            long record = MemoryUtil.memAddress(indexInfo);
            for (int draw = 0; draw < drawCount; draw++) {
                int arrayIndexCount = MemoryUtil.memGetInt(record + VkMultiDrawIndexedInfoEXT.INDEXCOUNT);
                long vertices = verticesOf(arrayIndexCount, instanceCount);
                maybeSplitForGeometryBudget(vertices);
                vkCmdDrawIndexed(commandBuffer,
                        arrayIndexCount,
                        instanceCount,
                        MemoryUtil.memGetInt(record + VkMultiDrawIndexedInfoEXT.FIRSTINDEX),
                        MemoryUtil.memGetInt(record + VkMultiDrawIndexedInfoEXT.VERTEXOFFSET),
                        firstInstance);
                noteDrawVertices(vertices);
                record += VkMultiDrawIndexedInfoEXT.SIZEOF;
                LavaFlowFrameStats.multiDrawEmulated(1);
            }
            return;
        }
        int base = indexInfo.position();
        for (int draw = 0; draw < drawCount; draw++) {
            int record = base + draw * INDEXED_INFO_INTS;
            int firstIndex = indexInfo.get(record + INDEXED_INFO_FIRST_INDEX);
            int indexCount = indexInfo.get(record + INDEXED_INFO_INDEX_COUNT);
            int vertexOffset = indexInfo.get(record + INDEXED_INFO_VERTEX_OFFSET);
            long vertices = verticesOf(indexCount, instanceCount);
            maybeSplitForGeometryBudget(vertices);
            vkCmdDrawIndexed(commandBuffer, indexCount, instanceCount, firstIndex, vertexOffset, firstInstance);
            noteDrawVertices(vertices);
            LavaFlowFrameStats.multiDrawEmulated(1);
        }
    }
    /**
     * 把这批记录转成 {@link VkDrawIndexedIndirectCommand} 数组写进映射内存，只发一条间接绘制。
     *
     * <p>indexCount / firstIndex / vertexOffset 逐条不同，instanceCount / firstInstance 整批共用，
     * 间接命令的五个字段无损装下。参数缓冲是槽位私有的，提交前写入即对设备可见。
     */
    private void packAndDrawIndirect(VkCommandBuffer commandBuffer, IntBuffer indexInfo, int instanceCount,
                                     int firstInstance, int drawCount) {
        boolean direct = indexInfo.isDirect();
        if (direct) {
            int requiredInts = drawCount * INDEXED_INFO_INTS;
            if (requiredInts > indexInfo.remaining()) {
                throw new IllegalArgumentException("drawCount " + drawCount + " requires " + requiredInts
                        + " ints but indexInfo has only " + indexInfo.remaining() + " remaining");
            }
        }
        long baseAddress = direct ? MemoryUtil.memAddress(indexInfo) : 0L;
        int basePosition = direct ? 0 : indexInfo.position();
        int required = drawCount * VkDrawIndexedIndirectCommand.SIZEOF;
        if (packedCommands.capacity() < required) {
            MemoryUtil.memFree(packedCommands);
            packedCommands = MemoryUtil.memAlloc(required);
        }
        packedCommands.clear();
        int packed = 0;
        long packedVertices = 0L;
        for (int draw = 0; draw < drawCount; draw++) {
            int indexCount;
            int firstIndex;
            int vertexOffset;
            if (direct) {
                long record = baseAddress + (long) draw * VkMultiDrawIndexedInfoEXT.SIZEOF;
                indexCount = MemoryUtil.memGetInt(record + VkMultiDrawIndexedInfoEXT.INDEXCOUNT);
                firstIndex = MemoryUtil.memGetInt(record + VkMultiDrawIndexedInfoEXT.FIRSTINDEX);
                vertexOffset = MemoryUtil.memGetInt(record + VkMultiDrawIndexedInfoEXT.VERTEXOFFSET);
            } else {
                int record = basePosition + draw * INDEXED_INFO_INTS;
                indexCount = indexInfo.get(record + INDEXED_INFO_INDEX_COUNT);
                firstIndex = indexInfo.get(record + INDEXED_INFO_FIRST_INDEX);
                vertexOffset = indexInfo.get(record + INDEXED_INFO_VERTEX_OFFSET);
            }
            if (indexCount <= 0) {
                LavaFlowFrameStats.multiDrawSkipped(1);
                continue;
            }
            packedCommands.putInt(indexCount).putInt(instanceCount)
                    .putInt(firstIndex).putInt(vertexOffset).putInt(firstInstance);
            packed++;
            packedVertices += verticesOf(indexCount, instanceCount);
        }
        if (packed == 0) return;
        packedCommands.flip();
        GpuBufferSlice.MappedView parameters = encoder.transientMemory().allocateStaging(
                packedCommands.remaining(), Integer.BYTES, GpuBuffer.USAGE_INDIRECT_PARAMETERS, 0L, 0L);
        MemoryUtil.memCopy(MemoryUtil.memAddress(packedCommands), MemoryUtil.memAddress(parameters.data()),
                packedCommands.remaining());
        GpuBufferSlice slice = parameters.slice();
        maybeSplitForGeometryBudget(packedVertices);
        noteDrawVertices(packedVertices);
        vkCmdDrawIndexedIndirectClamped(commandBuffer, ((LavaFlowGpuBuffer) slice.buffer()).handle(),
                slice.offset(), packed);
        LavaFlowFrameStats.indirectNative(packed);
    }

    @Override public void multiDrawIndexed(PointerBuffer buffers, IntBuffer counts, IntBuffer baseVertices, int instanceCount) { unsupported(); }
    /** 按 limits.maxDrawIndirectCount 把一次 indirect 切成若干条合法下发（超限是非法调用）。 */
    private void vkCmdDrawIndexedIndirectClamped(VkCommandBuffer commandBuffer, long handle,
                                                 long offset, int count) {
        int maxBatch = Math.max(1, context.maxDrawIndirectCount());
        if (count <= maxBatch) {
            vkCmdDrawIndexedIndirect(commandBuffer, handle, offset, count,
                    VkDrawIndexedIndirectCommand.SIZEOF);
            return;
        }
        int emitted = 0;
        while (emitted < count) {
            int chunk = Math.min(count - emitted, maxBatch);
            vkCmdDrawIndexedIndirect(commandBuffer, handle,
                    offset + (long) emitted * VkDrawIndexedIndirectCommand.SIZEOF,
                    chunk, VkDrawIndexedIndirectCommand.SIZEOF);
            emitted += chunk;
        }
    }

    /** 非索引版的同一件事。 */
    private void vkCmdDrawIndirectClamped(VkCommandBuffer commandBuffer, long handle,
                                          long offset, int count) {
        int maxBatch = Math.max(1, context.maxDrawIndirectCount());
        if (count <= maxBatch) {
            vkCmdDrawIndirect(commandBuffer, handle, offset, count, VkDrawIndirectCommand.SIZEOF);
            return;
        }
        int emitted = 0;
        while (emitted < count) {
            int chunk = Math.min(count - emitted, maxBatch);
            vkCmdDrawIndirect(commandBuffer, handle,
                    offset + (long) emitted * VkDrawIndirectCommand.SIZEOF,
                    chunk, VkDrawIndirectCommand.SIZEOF);
            emitted += chunk;
        }
    }

    @Override public void drawIndexedIndirect(GpuBufferSlice buffer, int count) {
        seqDraws++;
        flushPendingBufferBarrier();
        pushDescriptors();
        noteDrawKind("drawIndexedIndirect");
        if (DEBUG_DRAWS) logIndirectDraw(buffer, count);
        LavaFlowGpuBuffer parameters = (LavaFlowGpuBuffer) buffer.buffer();
        encoder.noteBufferTouched(parameters.handle());
        if (count <= 1 || context.multiDrawIndirect()) {
            // drawCount 上限是 limits.maxDrawIndirectCount，multiDrawIndirect 只说明它可以大于 1。
            // 参数主机可读时顺手核对本批顶点数，供 per-pass 几何统计与预算拆通道；不可读就只能记条数。
            long vertices = readIndirectVertices(parameters, buffer.offset(), count, true);
            if (vertices >= 0L) maybeSplitForGeometryBudget(vertices);
            if (vertices > 0L) noteDrawVertices(vertices);
            vkCmdDrawIndexedIndirectClamped(encoder.commandBuffer(), parameters.handle(),
                    buffer.offset(), count);
            LavaFlowFrameStats.indirectNative(count);
            return;
        }
        // Without multiDrawIndirect the batch has to be split. Issuing one indirect command per draw makes the
        // driver re-validate the parameter buffer every time, which costs far more than the draw itself. When
        // the parameters can be read from host memory, read them here and record plain indexed draws instead:
        // the same command count on a cheaper path. The read needs the host copy to be authoritative as well
        // (no device-side copy since the last CPU write), or it would expand commands the GPU has not written
        // yet — that is the bug fixed in 4b877f6, and it stays a precondition here.
        long hostBase = parameters.mappedPhysicalBase;
        boolean readable = parameters.hostAuthoritative()
                && LavaFlowGpuBuffer.canReadParameters(hostBase, parameters.hostVisible());
        if (LavaFlowDevice.DEBUG_BUFFERS) {
            LavaFlowDevice.recordDebug("indirect h=" + Long.toHexString(parameters.handle())
                    + " hostBase=" + hostBase + " readable=" + readable
                    + " f=" + LavaFlowFrameStats.totalFrames());
        }
        if (forceIndirectSplit() || !readable) {
            if (!forceIndirectSplit()) {
                parameters.reportUnreadableOnce(buffer.offset(), count * VkDrawIndexedIndirectCommand.SIZEOF);
            }
            for (int draw = 0; draw < count; draw++) {
                vkCmdDrawIndexedIndirect(encoder.commandBuffer(), parameters.handle(),
                        buffer.offset() + (long) draw * VkDrawIndexedIndirectCommand.SIZEOF,
                        1, VkDrawIndexedIndirectCommand.SIZEOF);
            }
            LavaFlowFrameStats.indirectSplit(count);
            return;
        }
        VkCommandBuffer commandBuffer = encoder.commandBuffer();
        // Copy the range out in one sequential pass before reading fields from it. The allocation asks
        // for host-cached memory, but that is a preference: where the device offers only uncached host
        // memory this keeps the cost of reading it to one streaming copy instead of many narrow reads.
        // tryReadBack prefers a mapping the caller already opened and otherwise opens one for the copy,
        // which is the case this path actually meets: a ring buffer's mapping is closed long before its
        // draw arrives.
        int bytes = count * VkDrawIndexedIndirectCommand.SIZEOF;
        long base = encoder.readbackScratch(bytes);
        if (!parameters.tryReadBack(buffer.offset(), bytes, base)) {
            for (int draw = 0; draw < count; draw++) {
                vkCmdDrawIndexedIndirect(encoder.commandBuffer(), parameters.handle(),
                        buffer.offset() + (long) draw * VkDrawIndexedIndirectCommand.SIZEOF,
                        1, VkDrawIndexedIndirectCommand.SIZEOF);
            }
            LavaFlowFrameStats.indirectSplit(count);
            return;
        }
        for (int draw = 0; draw < count; draw++) {
            long command = base + (long) draw * VkDrawIndexedIndirectCommand.SIZEOF;
            int indexCount = MemoryUtil.memGetInt(command + VkDrawIndexedIndirectCommand.INDEXCOUNT);
            int instances = MemoryUtil.memGetInt(command + VkDrawIndexedIndirectCommand.INSTANCECOUNT);
            if (drawsNothing(indexCount, instances)) {
                LavaFlowFrameStats.indirectSkipped(1);
                continue;
            }
            long vertices = verticesOf(indexCount, instances);
            maybeSplitForGeometryBudget(vertices);
            vkCmdDrawIndexed(commandBuffer, indexCount, instances,
                    MemoryUtil.memGetInt(command + VkDrawIndexedIndirectCommand.FIRSTINDEX),
                    MemoryUtil.memGetInt(command + VkDrawIndexedIndirectCommand.VERTEXOFFSET),
                    MemoryUtil.memGetInt(command + VkDrawIndexedIndirectCommand.FIRSTINSTANCE));
            noteDrawVertices(vertices);
            LavaFlowFrameStats.indirectExpanded(1);
        }
    }

    /**
     * 主机可读时数一份 indirect 参数里的顶点总数；不可读返回 -1（表示未知，不当作 0 顶点）。
     * 只在参数缓冲内容由主机写就（hostAuthoritative）时读，避免把 GPU 还没写完的旧值当准。
     * 统计/预算都没开时直接返回 -1，不给原生 indirect 路径增加额外读取。
     */
    private long readIndirectVertices(LavaFlowGpuBuffer parameters, long offset, int count,
                                      boolean indexed) {
        if (count <= 0) return 0L;
        if (maxPassVertices <= 0L && !LavaFlowFrameStats.enabled()) return -1L;
        long hostBase = parameters.mappedPhysicalBase;
        if (!parameters.hostAuthoritative()
                || !LavaFlowGpuBuffer.canReadParameters(hostBase, parameters.hostVisible())) {
            return -1L;
        }
        int stride = indexed ? VkDrawIndexedIndirectCommand.SIZEOF : VkDrawIndirectCommand.SIZEOF;
        int bytes = count * stride;
        long base = encoder.readbackScratch(bytes);
        if (!parameters.tryReadBack(offset, bytes, base)) return -1L;
        long vertices = 0L;
        for (int draw = 0; draw < count; draw++) {
            long command = base + (long) draw * stride;
            if (indexed) {
                int indexCount = MemoryUtil.memGetInt(command + VkDrawIndexedIndirectCommand.INDEXCOUNT);
                int instances = MemoryUtil.memGetInt(command + VkDrawIndexedIndirectCommand.INSTANCECOUNT);
                vertices += verticesOf(indexCount, instances);
            } else {
                int vertexCount = MemoryUtil.memGetInt(command + VkDrawIndirectCommand.VERTEXCOUNT);
                int instances = MemoryUtil.memGetInt(command + VkDrawIndirectCommand.INSTANCECOUNT);
                vertices += verticesOf(vertexCount, instances);
            }
        }
        return vertices;
    }
    // drawMultipleIndexed is frontend work in 26.3 -- FrontendRenderPass walks the draws itself and
    // drives setVertexBuffer / setIndexBuffer / drawIndexed, so RenderPassBackend no longer has it.
    @Override public void draw(int vertexCount, int instanceCount, int firstVertex, int firstInstance) {
        long vertices = verticesOf(vertexCount, instanceCount);
        seqDraws++;
        flushPendingBufferBarrier();
        maybeSplitForGeometryBudget(vertices);
        pushDescriptors();
        noteDrawKind("draw");
        noteDrawVertices(vertices);
        vkCmdDraw(encoder.commandBuffer(), vertexCount, instanceCount, firstVertex, firstInstance);
    }
    @Override public void multiDraw(IntBuffer counts, int firstInstance, int instanceCount, int firstVertex) { unsupported(); }
    @Override public void multiDraw(IntBuffer counts, IntBuffer firstVertices, int instanceCount) { unsupported(); }
    @Override public void drawIndirect(GpuBufferSlice buffer, int count) {
        flushPendingBufferBarrier();
        pushDescriptors();
        noteDrawKind("drawIndirect");
        LavaFlowGpuBuffer parameters = (LavaFlowGpuBuffer) buffer.buffer();
        encoder.noteBufferTouched(parameters.handle());
        if (count <= 1 || context.multiDrawIndirect()) {
            long vertices = readIndirectVertices(parameters, buffer.offset(), count, false);
            if (vertices >= 0L) maybeSplitForGeometryBudget(vertices);
            if (vertices > 0L) noteDrawVertices(vertices);
            vkCmdDrawIndirectClamped(encoder.commandBuffer(), parameters.handle(), buffer.offset(), count);
            LavaFlowFrameStats.indirectNative(count);
            return;
        }
        // Same split-versus-expand choice as drawIndexedIndirect; see the comment there for why the host copy
        // has to be authoritative before it can be read.
        long hostBase = parameters.mappedPhysicalBase;
        boolean readable = parameters.hostAuthoritative()
                && LavaFlowGpuBuffer.canReadParameters(hostBase, parameters.hostVisible());
        if (forceIndirectSplit() || !readable) {
            if (!forceIndirectSplit()) {
                parameters.reportUnreadableOnce(buffer.offset(), count * VkDrawIndirectCommand.SIZEOF);
            }
            for (int draw = 0; draw < count; draw++) {
                vkCmdDrawIndirect(encoder.commandBuffer(), parameters.handle(),
                        buffer.offset() + (long) draw * VkDrawIndirectCommand.SIZEOF,
                        1, VkDrawIndirectCommand.SIZEOF);
            }
            LavaFlowFrameStats.indirectSplit(count);
            return;
        }
        int bytes = count * VkDrawIndirectCommand.SIZEOF;
        long base = encoder.readbackScratch(bytes);
        if (!parameters.tryReadBack(buffer.offset(), bytes, base)) {
            for (int draw = 0; draw < count; draw++) {
                vkCmdDrawIndirect(encoder.commandBuffer(), parameters.handle(),
                        buffer.offset() + (long) draw * VkDrawIndirectCommand.SIZEOF,
                        1, VkDrawIndirectCommand.SIZEOF);
            }
            LavaFlowFrameStats.indirectSplit(count);
            return;
        }
        for (int draw = 0; draw < count; draw++) {
            long command = base + (long) draw * VkDrawIndirectCommand.SIZEOF;
            int vertexCount = MemoryUtil.memGetInt(command + VkDrawIndirectCommand.VERTEXCOUNT);
            int instances = MemoryUtil.memGetInt(command + VkDrawIndirectCommand.INSTANCECOUNT);
            if (drawsNothing(vertexCount, instances)) {
                LavaFlowFrameStats.indirectSkipped(1);
                continue;
            }
            long vertices = verticesOf(vertexCount, instances);
            maybeSplitForGeometryBudget(vertices);
            vkCmdDraw(encoder.commandBuffer(), vertexCount, instances,
                    MemoryUtil.memGetInt(command + VkDrawIndirectCommand.FIRSTVERTEX),
                    MemoryUtil.memGetInt(command + VkDrawIndirectCommand.FIRSTINSTANCE));
            noteDrawVertices(vertices);
            LavaFlowFrameStats.indirectExpanded(1);
        }
    }

    /** -Dlavaflow.forceIndirectSplit=true: always one indirect command per draw, the comparison path. */
    private static boolean forceIndirectSplit() {
        return Boolean.getBoolean("lavaflow.forceIndirectSplit");
    }

    /** A command that draws nothing: the CPU expansion drops it instead of recording a no-op. */
    private static boolean drawsNothing(int count, int instances) {
        return count <= 0 || instances <= 0;
    }
    @Override public void writeTimestamp(GpuQueryPool pool, int index) { encoder.writeTimestamp(pool, index); }

    private static LavaFlowGpuTextureView view(GpuTextureView view) { return (LavaFlowGpuTextureView) view; }

    private void pushDescriptors() {
        if (pipeline == null) throw new IllegalStateException("No graphics pipeline is bound");
        ensureBegun();
        if (LavaFlowElision.DESCRIPTORS && !descriptorsDirty) return;
        List<LavaFlowRenderPipeline.Entry> entries = pipeline.entries();
        if (entries.isEmpty()) {
            descriptorsDirty = false;
            return;
        }
        List<LavaFlowGpuTexture> sampled = sampledTextures();
        for (int i = 0; i < sampled.size(); i++) {
            if (sampled.get(i).layout() != LavaFlowVk.sampledLayout()) {
                splitForSampledTransitions(sampled);
                break;
            }
        }
        LavaFlowFrameStats.descriptorPushed();
        if (context.pushDescriptors()) {
            try (MemoryStack stack = stackPush()) {
                vkCmdPushDescriptorSetKHR(encoder.commandBuffer(), VK_PIPELINE_BIND_POINT_GRAPHICS,
                        pipeline.pipelineLayout(), 0, buildWrites(stack, entries, 0, false));
            }
            descriptorsDirty = false;
            return;
        }
        // Descriptor-set path. Uniform buffer offsets are passed at bind time as dynamic offsets, so
        // the cached set's identity — and the set itself — is independent of where in a buffer each
        // draw reads. A set is allocated and written only when these bindings name a resource
        // combination that has not been seen before.
        boolean dynamic = pipeline.dynamicUniforms();
        int entryCount = entries.size();
        if (keyScratch.length != entryCount * 3) keyScratch = new long[entryCount * 3];
        if (resourceScratch.length != entryCount * 2) resourceScratch = new long[entryCount * 2];
        long[] keyValues = keyScratch;
        long[] resourceHandles = resourceScratch;
        // Every slot is written below; a sampled image fills only two of its three slots and clears the
        // third, so a value left by an earlier push cannot leak into this key. The array is reallocated
        // whenever the entry count changes, and a fresh array is zeroed, which is why no full fill is
        // needed here.
        int handleCount = 0;
        int dynamicCount = 0;
        for (int i = 0; i < entryCount; i++) {
            LavaFlowRenderPipeline.Entry entry = entries.get(i);
            int at = i * 3;
            switch (entry.type()) {
                case UNIFORM_BUFFER -> {
                    GpuBufferSlice slice = requireAt(entry, i, GpuBufferSlice.class);
                    keyValues[at] = ((LavaFlowGpuBuffer) slice.buffer()).handle();
                    keyValues[at + 1] = dynamic ? 0 : slice.offset();
                    keyValues[at + 2] = slice.length();
                    encoder.noteBufferTouched(keyValues[at]);
                    resourceHandles[handleCount++] = keyValues[at];
                    if (dynamic) dynamicCount++;
                }
                case TEXEL_BUFFER -> {
                    GpuBufferSlice slice = requireAt(entry, i, GpuBufferSlice.class);
                    keyValues[at] = ((LavaFlowGpuBuffer) slice.buffer()).handle();
                    keyValues[at + 1] = slice.offset();
                    keyValues[at + 2] = slice.length();
                    encoder.noteBufferTouched(keyValues[at]);
                    resourceHandles[handleCount++] = keyValues[at];
                }
                case SAMPLED_IMAGE -> {
                    TextureViewAndSampler binding = requireAt(entry, i, TextureViewAndSampler.class);
                    keyValues[at] = ((LavaFlowGpuTextureView) binding.view()).handle();
                    keyValues[at + 1] = ((LavaFlowGpuSampler) binding.sampler()).handle();
                    keyValues[at + 2] = 0;
                    resourceHandles[handleCount++] = keyValues[at];
                    resourceHandles[handleCount++] = keyValues[at + 1];
                }
            }
        }
        LavaFlowDescriptorCache cache = encoder.device().descriptorCache();
        LavaFlowDescriptorCache.Key key = keyProbe.reset(pipeline.descriptorSetLayout(), keyValues);
        long descriptorSet = cache.lookup(key);
        boolean reused = descriptorSet != 0;
        if (reused) LavaFlowFrameStats.descriptorSetReused();
        try (MemoryStack stack = stackPush()) {
            if (!reused) {
                descriptorSet = cache.allocateAndStore(key, pipeline.descriptorSetLayout(),
                        java.util.Arrays.copyOf(resourceHandles, handleCount));
                vkUpdateDescriptorSets(context.device(), buildWrites(stack, entries, descriptorSet, dynamic), null);
            }
            IntBuffer dynamicOffsets = null;
            if (dynamicCount > 0) {
                dynamicOffsets = stack.mallocInt(dynamicCount);
                for (int i = 0; i < entryCount; i++) {
                    LavaFlowRenderPipeline.Entry entry = entries.get(i);
                    if (entry.type() != LavaFlowRenderPipeline.EntryType.UNIFORM_BUFFER) continue;
                    dynamicOffsets.put((int) requireAt(entry, i, GpuBufferSlice.class).offset());
                }
                dynamicOffsets.flip();
            }
            vkCmdBindDescriptorSets(encoder.commandBuffer(), VK_PIPELINE_BIND_POINT_GRAPHICS,
                    pipeline.pipelineLayout(), 0, stack.longs(descriptorSet), dynamicOffsets);
        }
        descriptorsDirty = false;
    }

    /**
     * Fills descriptor writes for these bindings. With {@code descriptorSet} zero the writes are for
     * a push-descriptor recording; with {@code dynamicUniforms} the uniform writes carry offset zero
     * because the actual offset arrives at bind time.
     */
    private VkWriteDescriptorSet.Buffer buildWrites(MemoryStack stack, List<LavaFlowRenderPipeline.Entry> entries,
                                                    long descriptorSet, boolean dynamicUniforms) {
        LavaFlowDescriptorCache cache = encoder.device().descriptorCache();
        LavaFlowDescriptorCache.WriteScratch scratch = cache.writes();
        VkWriteDescriptorSet.Buffer writes = scratch.writes(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            LavaFlowRenderPipeline.Entry entry = entries.get(i);
            // Reused structures, so every union member an earlier push could have left behind is cleared:
            // only the member matching this entry's type carries meaning.
            VkWriteDescriptorSet write = scratch.write(i).sType$Default().dstBinding(i)
                    .dstArrayElement(0).descriptorCount(1).dstSet(descriptorSet)
                    .descriptorType(pipeline.descriptorType(i))
                    .pBufferInfo(null).pImageInfo(null).pTexelBufferView(null);
            switch (entry.type()) {
                case UNIFORM_BUFFER -> {
                    GpuBufferSlice slice = requireAt(entry, i, GpuBufferSlice.class);
                    long bufferHandle = ((LavaFlowGpuBuffer) slice.buffer()).handle();
                    encoder.noteBufferTouched(bufferHandle);
                    write.pBufferInfo(scratch.bufferInfo(i)
                            .buffer(bufferHandle)
                            .offset(dynamicUniforms ? 0 : slice.offset()).range(slice.length()));
                }
                case SAMPLED_IMAGE -> {
                    TextureViewAndSampler binding = requireAt(entry, i, TextureViewAndSampler.class);
                    LavaFlowGpuTextureView view = (LavaFlowGpuTextureView) binding.view();
                    LavaFlowGpuTexture sampledTexture = view.texture();
                    if (sampledTexture.layout() != LavaFlowVk.sampledLayout()) {
                        throw new IllegalStateException("Sampled image " + entry.name() + " is not shader-readable (layout " + sampledTexture.layout() + ")");
                    }
                    write.pImageInfo(scratch.imageInfo(i)
                            .sampler(((LavaFlowGpuSampler) binding.sampler()).handle()).imageView(view.handle())
                            .imageLayout(LavaFlowVk.sampledLayout()));
                }
                case TEXEL_BUFFER -> {
                    GpuBufferSlice slice = requireAt(entry, i, GpuBufferSlice.class);
                    long bufferHandle = ((LavaFlowGpuBuffer) slice.buffer()).handle();
                    encoder.noteBufferTouched(bufferHandle);
                    long bufferView = cache.bufferView(bufferHandle,
                            LavaFlowVk.format(entry.texelFormat()), slice.offset(), slice.length());
                    write.pTexelBufferView(stack.longs(bufferView));
                }
            }
        }
        return writes;
    }

    /**
     * The value bound to one uniform slot. Fails loudly rather than asserting: a wrong type or a
     * missing value here means the frontend and this backend disagree about the pipeline's uniform
     * layout, which would otherwise show up as a wrong or unread descriptor.
     */
    private <T> T requireAt(int index, Class<T> type) {
        return requireAt(pipeline.entries().get(index), index, type);
    }

    private <T> T requireAt(LavaFlowRenderPipeline.Entry entry, int index, Class<T> type) {
        Object value = index < uniforms.size() ? uniforms.get(index) : null;
        if (value == null) throw new IllegalStateException("Missing uniform " + entry.name() + " (slot " + index + ")");
        if (!type.isInstance(value)) {
            throw new IllegalStateException("Uniform " + entry.name() + " (slot " + index + ") is a "
                    + value.getClass().getName() + ", expected " + type.getSimpleName());
        }
        if (value instanceof GpuBufferSlice slice && slice.buffer().isClosed()) {
            throw new IllegalStateException("Uniform buffer is closed: " + entry.name());
        }
        return type.cast(value);
    }

    /** Textures behind the sampled-image uniforms currently bound, in slot order. */
    private List<LavaFlowGpuTexture> sampledTextures() {
        // 只在"绑定了哪张纹理"变化时重建：换管线、换某个槽的内容。缓冲切片偏移每笔 draw 都会变，
        // 但它们不是采样纹理，不该触发重建。26.4 上同样的缓存把每帧几千笔全量扫描削成了复用。
        if (sampledEpoch != sampledScannedEpoch) {
            sampledScratch.clear();
            if (pipeline != null) {
                for (int index : pipeline.sampledIndices()) {
                    if (index < uniforms.size() && uniforms.get(index) instanceof TextureViewAndSampler binding) {
                        sampledScratch.add(((LavaFlowGpuTextureView) binding.view()).texture());
                    }
                }
            }
            sampledScannedEpoch = sampledEpoch;
        }
        return sampledScratch;
    }

    private static void unsupported() { throw new UnsupportedOperationException("LavaFlow graphics pipeline binding is not initialized"); }
}
