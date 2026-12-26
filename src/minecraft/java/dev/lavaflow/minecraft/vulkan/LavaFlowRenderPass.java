package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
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

    private static final String LAYOUT_DEBUG = System.getProperty("lavaflow.debugLayoutChecks", "");
    // Layout of the VkMultiDrawIndexedInfoEXT records that multiDrawIndexed receives, as int indices.
    private static final int INDEXED_INFO_INTS = VkMultiDrawIndexedInfoEXT.SIZEOF / Integer.BYTES;
    private static final int INDEXED_INFO_FIRST_INDEX = VkMultiDrawIndexedInfoEXT.FIRSTINDEX / Integer.BYTES;
    private static final int INDEXED_INFO_INDEX_COUNT = VkMultiDrawIndexedInfoEXT.INDEXCOUNT / Integer.BYTES;
    private static final int INDEXED_INFO_VERTEX_OFFSET = VkMultiDrawIndexedInfoEXT.VERTEXOFFSET / Integer.BYTES;

    private final LavaFlowCommandEncoder encoder;
    private final LavaFlowVulkanContext context;
    // 这些每帧随描述符变化，pass 对象被复用（见 LavaFlowCommandEncoder 的 passPool），所以不能是 final。
    private RenderPassDescriptor descriptor;
    private int outputWidth;
    private int outputHeight;
    private long renderPass;
    /**
     * 写入型通道收尾把 atlas/Lightmap 落回 SAMPLED。默认开；真机若出现贴图闪烁或布局错乱，
     * 用 {@code -Dlavaflow.noSampledHandoff=true} 关掉，行为退回"等下次采样再拆通道"。
     */
    private static final boolean SAMPLED_HANDOFF = !Boolean.getBoolean("lavaflow.noSampledHandoff");
    /**
     * 打包开关：设备报了 multiDrawIndirect 就默认开（扩展能力就是"能用就用"），
     * {@code -Dlavaflow.packMultiDraw=false} 可单独关掉做 A/B，true 可强制开。
     *
     * <p>真机实测（Mali-G76，驱动 19.0.0）：该设备 {@code limits.maxDrawIndirectCount=1}，强制下发
     * count>1 时只执行第一批，地形大面积缺块（日志 {@code multiDraw pack ENGAGED: first batch 14
     * records -> 1 command}）。所以这条路在这类移动 GPU 上不存在，不要试图绕过特性检查。
     *
     * <p>这台设备（Mali-G76）上的驱动对一次 {@code vkCmdDrawIndexed} 收固定开销：同一份 Vulkan
     * 基准里 draw_tiny 28.0 µs、draw_uniform 31.3 µs，与画多少三角形几乎无关；而一个装下约 42 笔
     * 绘制的多绘制批次只要 111.6 µs，批内每笔 2.66 µs。也就是说失败的是"条数"，不是"命令"。
     *
     * <p>为什么不直接把能力位翻成 VK_INDIRECT 交给 Sodium：那会换掉它整套批处理实现，届时快慢分不清
     * 是谁的功劳；这里只换发送方式，记录格式仍是调用方给的 CPU 数组。参数缓冲走 device-local
     * （见 {@code TransientMemory.uploadGpu}），不是映射内存——后者才是"GPU 每条跨总线读一次"的来源。
     */
    private static final Boolean PACK_MULTIDRAW_OVERRIDE =
            System.getProperty("lavaflow.packMultiDraw") == null ? null
                    : Boolean.valueOf(System.getProperty("lavaflow.packMultiDraw"));
    /** 打包路径是否走过，以及走过多少：没有这条日志，"地形没坏"可能只是这条路径没被调用。 */
    private static volatile boolean PACK_LOGGED;

    /** 设备支持就打包；没有这个能力时打包本身是非法下发的。 */
    private boolean packMultiDraw() {
        if (PACK_MULTIDRAW_OVERRIDE != null) return PACK_MULTIDRAW_OVERRIDE;
        return context.multiDrawIndirect() && context.maxDrawIndirectCount() > 1;
    }
    static long PACK_BATCHES;
    static long PACK_RECORDS;
    /** 打包参数用的直接内存，按需增长后复用：一帧里可能被几批分别用到。 */
    private ByteBuffer packedCommands = MemoryUtil.memAlloc(4096);
    LavaFlowGpuTextureView[] colorViews;
    private LavaFlowGpuTextureView depthView;
    private boolean hasClears;
    // One slot per uniform the bound pipeline was compiled with, in the same order as the frontend's
    // uniform indices: 26.3 resolves a uniform name to its slot in the frontend and hands the backend
    // (index, value) pairs. Sized in setPipeline, then filled by setUniform.
    private final ArrayList<Object> uniforms = new ArrayList<>();
    private LavaFlowRenderPipeline pipeline;

    // 诊断开关：-Dlavaflow.debugDraws=true 时，开头若干帧里每次间接绘制记一行——当时绑定的管线名、
    // 命令条数、参数缓冲偏移。配合 -Dlavaflow.debugPipelines 打出的声明行，就能把"水面那批用的是
    // 哪条管线、参数从哪个偏移开始"对上号。只在开头若干帧记录，避免刷屏。
    private static final boolean DEBUG_DRAWS = Boolean.getBoolean("lavaflow.debugDraws");
    /** 每帧把通道序列打出来：标签、颜色附件数/写回数、深度、绘制笔数。 */
    /** 逐通道原始行只在 -Dlavaflow.logPassRaw=true 时打印；聚合进五秒汇总。 */
    /**
     * 通道构成一次性报告：每个标签第一次建通道时打一行，说明它的颜色/深度附件到底是谁。
     *
     * <p>手臂那个通道的特别之处是"颜色来自主目标、深度来自别处"（26.4 的 hud_3d_depth）。
     * 只要这一行能看出它拿到的深度是不是 hud_3d_depth、以及是不是根本没有深度，就不必再猜。
     */
    private static final java.util.Set<String> PASS_REPORTED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static int passSeqIndex;
    private int seqDraws;
    /** 这一份通道提交的顶点数（索引绘制按 indexCount × instanceCount，非索引按 vertexCount × instanceCount）。 */
    private long seqVertices;
    /** 当前这一次真正录进命令缓冲的 render pass 实例已提交的顶点数：通道被拆开后清零。 */
    private long passVertices;
    /**
     * 单次 render pass 实例的顶点预算，{@code -Dlavaflow.maxPassVertices=N} 开启，缺省 0（不拆）。
     *
     * <p>Mali 的中间几何存储有每 render pass 上限（Errata 3781413 给 Midgard/Bifrost/Valhall 的默认值
     * 是 180MB）。把一个高几何通道按顶点预算拆成多段、每段以 LOAD 续上附件，是验证"32 区块急转视角
     * 的 VK_ERROR_DEVICE_LOST 是否由单通道几何尖峰撑爆中间几何池"的实验开关；它不改变画面语义，
     * 只多付拆通道的 tile 存回/载入。0 或未设置表示关闭，非正整数按未设置处理并警告。
     */
    private long maxPassVertices;
    private static String maxPassVerticesRawCache;
    private static long maxPassVerticesCache;
    private static final java.util.concurrent.atomic.AtomicBoolean GEOMETRY_SPLIT_REPORTED =
            new java.util.concurrent.atomic.AtomicBoolean();

    // 每种绘制入口第一次被调用时打一行，用来确定地形究竟走哪个方法——上一轮把记录器挂在
    // drawIndexedIndirect 和 drawIndexed 上都没出东西，说明猜入口不如让入口自己报名。
    private static final java.util.Set<String> SEEN_DRAW_KINDS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    // 每条被设进 pass 的管线第一次出现时报一次到。报名行只证明了 gui 与一个 blit 走过绘制入口，
    // 地形一条都没有；这一步用来确认地形管线到底有没有进过 LavaFlow 的 pass。
    private static final java.util.Set<String> SEEN_PIPELINES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void notePipeline(String name) {
        if (!DEBUG_DRAWS) return;
        if (!SEEN_PIPELINES.add(name)) return;
        System.getLogger("LavaFlow").log(System.Logger.Level.INFO, "pass-pipeline " + name);
    }

    /** 记一笔"哪个子通道、哪条管线画了"，只服务 debugSubpasses 那个开关。 */
    private void noteSubpassDraw() {
        if (!LavaFlowLog.DEBUG_SUBPASSES) return;
        if (descriptor.layout().subpasses().size() <= 1) return;
        if (subpassDraws == null) subpassDraws = new java.util.LinkedHashMap<>();
        String name = pipeline == null ? "(no pipeline)" : pipeline.name();
        subpassDraws.computeIfAbsent(activeSubpass, k -> new java.util.LinkedHashMap<>())
                .merge(name, 1, Integer::sum);
    }

    /**
     * 通道结束时把子通道绘制统计打一行。多子通道通道里"某个子通道一笔都没画"和"画了但结果发黑"
     * 在画面上一样，只有这张表能分开。
     */
    private void reportSubpassDraws() {
        if (!LavaFlowLog.DEBUG_SUBPASSES || subpassDraws == null || subpassDraws.isEmpty()) return;
        int subpasses = descriptor.layout().subpasses().size();
        String label = passLabel();
        if (!SUBPASS_REPORTED.add(label)) return;
        StringBuilder sb = new StringBuilder("[subpass] ").append(label)
                .append(" subpasses=").append(subpasses).append(" drawn=").append(subpassDraws.size());
        for (int sp = 0; sp < subpasses; sp++) {
            sb.append(" | sp").append(sp).append(':');
            java.util.Map<String, Integer> byPipeline = subpassDraws.get(sp);
            if (byPipeline == null || byPipeline.isEmpty()) {
                sb.append(" (empty)");
                continue;
            }
            boolean first = true;
            for (var e : byPipeline.entrySet()) {
                sb.append(first ? " " : ", ").append(e.getValue()).append('x').append(e.getKey());
                first = false;
            }
        }
        LavaFlowLog.info("subpass", sb.toString());
    }

    private void noteDrawKind(String kind) {
        noteSubpassDraw();
        if (!DEBUG_DRAWS) return;
        if (!SEEN_DRAW_KINDS.add(kind)) return;
        System.getLogger("LavaFlow").log(System.Logger.Level.INFO,
                "draw-kind " + kind + " pipeline=" + (pipeline == null ? "(none)" : pipeline.name()));
    }
    private static long drawLogFrame = -1;
    private static int drawLogThisFrame = 0;

    // 逐条索引绘制的摘要。只记名字里含 terrain 或 water 的管线——地形与水面都在这两类里，
    // 而 GUI、实体、粒子会把这行淹掉。要看的正是这批 drawIndexed 的实际参数：indexCount、
    // firstIndex、baseVertex。"顶点读偏"最终都落在这三个数的组合上。
    /** 地形绘制摘要的条数上限，从第一笔地形绘制开始数。 */
    private static final int TERRAIN_DRAW_LOG_CAP = 400;
    private static int terrainDrawsLogged;

    /**
     * 一笔地形绘制的全部读数：管线、索引参数、顶点/索引缓冲句柄，以及本次绘制时各 uniform 槽的
     * 缓冲与偏移。上一版把窗口挂在全局帧号上，而进世界发生在第 3000 帧之后，窗口早就关了；这里
     * 改成从第一笔地形绘制开始数，进世界多久都能记上。uniform 偏移是每段区块的位置数据，哪几笔
     * 绘制共用了同一段，一眼就能看出来。
     */
    private void logIndexedDraw(int indexCount, int firstIndex, int baseVertex) {
        String name = pipeline == null ? "(none)" : pipeline.name();
        if (!name.contains("terrain") && !name.contains("water")) return;
        // 前 TERRAIN_DRAW_LOG_CAP 笔照旧记；此后只在"出现过索引写入重叠"的帧附近再记，
        // 这样重叠那几帧的参数一定在日志里，而不会被前面的几千笔挤掉。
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
                "indirect pipeline=" + (pipeline == null ? "(none)" : pipeline.name())
                        + " count=" + count + " offset=" + buffer.offset() + " frame=" + frame);
    }

    // 通道的颜色附件数与管线声明的数量不一致这件事只说一次：真出问题时驱动可能把进程带走，
    // 每个 draw 一行也没机会落盘。
    private boolean colorTargetMismatchReported;
    /** 多子通道通道落到动态渲染上的告警只说一次。 */
    private static boolean dynamicSubpassReported;
    /** 多子通道通道因附件缺视图退回单子通道的告警只说一次。 */
    private static boolean noViewWarned;
    /** 管线绑定诊断：每条管线名只打一次。 */
    private static final java.util.Set<String> BIND_REPORTED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 子通道绘制统计：子通道号 -> (管线名 -> 笔数)。只有开着 debugSubpasses 时才记。 */
    private java.util.Map<Integer, java.util.Map<String, Integer>> subpassDraws;
    /** 每个通道标签只报一次子通道统计。 */
    private static final java.util.Set<String> SUBPASS_REPORTED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    // 诊断用：当前绑在 slot 0 的顶点缓冲、以及当前的索引缓冲的"对象本身"——哨兵要拿它们的大小
    // 和主机映射来核对这一笔绘制到底在读什么。句柄记录里没有这些。
    private LavaFlowGpuBuffer watchedVertexBuffer;
    private LavaFlowGpuBuffer watchedIndexBuffer;
    /** slot 0 的绑定偏移：顶点字节的地址要在缓冲基址上加它。 */
    private long watchedVertexOffset;
    private boolean descriptorsDirty = true;
    private boolean begun;
    private boolean ended;
    /** 当前子通道下标：nextSubpass() 推进，begin 时归零。 */
    private int activeSubpass;
    /** 通道 begin 之前收到的子通道推进请求数，begin 后补发。 */
    private int pendingSubpassAdvances;

    // Fixed-function state buffered until the pass begins; recorded directly afterwards.
    private int scissorX;
    private int scissorY;
    private int scissorWidth;
    private int scissorHeight;

    // 26.4-snapshot-7 起视口由前端显式下发（RenderPassBackend.setViewport）。没下发时保持旧行为：
    // 整块输出区域。数值原样透传、不做 y 翻转——官方 Vulkan 后端同样原样透传，GL 后端直接
    // glViewport(x, y, w, h)，三边一致。
    private int viewportX;
    private int viewportY;
    private int viewportWidth;
    private int viewportHeight;
    private final long[] pendingVertexBuffers = new long[CompiledRenderPipeline.CreateInfo.MAX_VERTEX_BUFFERS];
    private final long[] pendingVertexOffsets = new long[CompiledRenderPipeline.CreateInfo.MAX_VERTEX_BUFFERS];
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
    /** 附件纹理集合：每个通道开始时清空复用，避免每通道再分配一个 HashSet（约 7 次/帧）。 */
    private final java.util.Set<LavaFlowGpuTexture> colorAttachmentScratch = new java.util.HashSet<>();
    /** 采样纹理集合的代：只在"绑定变化"时自增，见 {@link #sampledTextures()}。 */
    private int sampledEpoch;
    private int sampledScannedEpoch = -1;
    // The legacy path builds its format/load-op arrays once, at construction; the all-load variant used
    // when the pass is split is built once too. Both are keyed by the render pass cache, which copies
    // what it retains, so reusing one pair of arrays is safe.
    private int[] colorFormats;
    private int[] colorLoadOps;
    private boolean[] colorStores;
    private long resumeRenderPass;
    private long clearDepthRenderPass;
    /** 多子通道通道：按 layout 顺序排的附件视图、格式与加载操作，以及深度附件的 layout 下标。 */
    private long[] layoutViews;
    private int[] layoutFormats;
    private int[] layoutLoadOps;
    private boolean[] layoutStoreFlags;
    private boolean depthStore;
    private int depthLayoutIndex = -1;
    private int pendingVertexMask;
    // The slot-local index of this pass's start timestamp, or -1 when per-pass timing is off.
    private int timedPass = -1;
    // 本通道是否要在 begin 之后用 vkCmdClearAttachments 清一次深度（见 ensureBegun）。
    private boolean pendingDepthClearInline;
    private long pendingIndexBuffer;
    private int pendingIndexType = -1;

    LavaFlowRenderPass(LavaFlowCommandEncoder encoder, RenderPassDescriptor descriptor) {
        this.encoder = encoder;
        this.context = encoder.device().context();
        reset(descriptor);
    }

    /**
     * 复用这个 pass 对象来处理一份新的描述符：先把上一次留下的全部可变状态清干净，再按新描述符
     * 重新初始化。每帧有几十个渲染通道，复用省下的只是几十个小对象的分配，收益很小——但代价也
     * 只是这一处必须把状态清全，所以清哪些写在这里集中列出来，免得下次加字段时漏掉一个。
     */
    LavaFlowRenderPass reset(RenderPassDescriptor descriptor) {
        this.descriptor = descriptor;
        seqDraws = 0;
        seqVertices = 0;
        passVertices = 0;
        maxPassVertices = maxPassVerticesSetting();
        uniforms.clear();
        pipeline = null;
        begun = false;
        ended = false;
        descriptorsDirty = true;
        sampledEpoch++;
        pendingVertexMask = 0;
        pendingIndexBuffer = 0;
        pendingIndexType = -1;
        watchedVertexBuffer = null;
        watchedIndexBuffer = null;
        watchedVertexOffset = 0;
        colorTargetMismatchReported = false;
        timedPass = -1;
        resumeRenderPass = 0;
        clearDepthRenderPass = 0;
        pendingDepthClearInline = false;

        int colorSlots = colorSlotCount();
        RenderPassDescriptor.Attachment depth = depthAttachment();
        GpuTextureView extentView = null;
        for (int slot = 0; slot < colorSlots; slot++) {
            RenderPassDescriptor.Attachment attachment = colorAttachment(slot);
            if (attachment != null) extentView = attachment.textureView();
        }
        if (extentView == null && depth != null) extentView = depth.textureView();
        if (extentView == null) throw new IllegalArgumentException("Render pass has no attachments");
        outputWidth = extentView.getWidth(0);
        outputHeight = extentView.getHeight(0);
        viewportX = 0;
        viewportY = 0;
        viewportWidth = outputWidth;
        viewportHeight = outputHeight;

        if (colorViews == null || colorViews.length != colorSlots) {
            colorViews = new LavaFlowGpuTextureView[colorSlots];
        } else {
            java.util.Arrays.fill(colorViews, null);
        }
        boolean clearAny = clears(depth, false);
        for (int slot = 0; slot < colorSlots; slot++) {
            RenderPassDescriptor.Attachment attachment = colorAttachment(slot);
            if (attachment == null) continue;
            colorViews[slot] = view(attachment.textureView());
            clearAny |= clears(attachment, false);
        }
        depthView = depth == null ? null : view(depth.textureView());
        hasClears = clearAny;

        // 动态渲染没有子通道的概念：vkCmdNextSubpass 在没有 render pass 时是非法调用，
        // 多子通道通道（OIT 五个子通道）放进去只会整个散掉——所有子通道塌成一个，
        // 前端按子通道绑的管线变体和输入附件全部错位。所以这类通道一律走 legacy。
        boolean multiSubpass = descriptor.layout().subpasses().size() > 1;
        if (context.dynamicRendering() && !multiSubpass) {
            renderPass = 0;
        } else {
            if (colorFormats == null || colorFormats.length != colorSlots) {
                colorFormats = new int[colorSlots];
                colorLoadOps = new int[colorSlots];
                colorStores = new boolean[colorSlots];
            }
            for (int slot = 0; slot < colorSlots; slot++) {
                RenderPassDescriptor.Attachment attachment = colorAttachment(slot);
                if (colorViews[slot] == null) {
                    colorFormats[slot] = VK_FORMAT_UNDEFINED;
                    colorLoadOps[slot] = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
                    colorStores[slot] = false;
                } else {
                    colorFormats[slot] = LavaFlowVk.format(colorViews[slot].texture().getFormat());
                    colorLoadOps[slot] = loadOp(attachment, false);
                    colorStores[slot] = attachment.store();
                }
            }
            int depthFormat = depthView == null ? VK_FORMAT_UNDEFINED
                    : LavaFlowVk.format(depthView.texture().getFormat());
            int depthLoadOp = depth == null ? VK_ATTACHMENT_LOAD_OP_DONT_CARE : loadOp(depth, false);
            // 多子通道，或者带 DONT_STORE 瞬时附件的通道，都必须走 layout 构建器：
            // 前者要真的建出子通道，后者要真的别存。其余通道保持原来的单子通道构建，回归面最小。
            // 子通道统计每轮都要清零：通道对象从池子里复用，上一轮的计数与管线名不能带过来，
            // 否则单子通道的通道也会顶着 OIT 的管线名和几十笔计数上报。放在分支之外，
            // 走 layout 路径（多子通道）与走老路径都得清。
            subpassDraws = null;
            if (descriptor.layout().subpasses().size() > 1 && !attachmentsHaveViews() && !noViewWarned) {
                // 多子通道通道的附件必须都有视图，否则只能退回单子通道通道：前端按子通道绑的
                // 管线与输入附件会全部错位，画面上是随机的东西。不留一句证词，事后只能靠猜。
                noViewWarned = true;
                LavaFlowLog.warn("pass", "多子通道通道有附件缺视图，退回单子通道；通道 \""
                        + passLabel() + "\" 子通道数=" + descriptor.layout().subpasses().size());
            }
            if ((descriptor.layout().subpasses().size() > 1 || hasTransientAttachment()) && attachmentsHaveViews()) {
                layoutRenderPass(depthLoadOp);
            } else {
                // pass 对象会被复用：上一轮若走过多子通道路径，layoutViews 必须清掉，
                // 否则 beginLegacy 会拿废数组去建帧缓冲。
                layoutViews = null;
                layoutFormats = null;
                layoutLoadOps = null;
                layoutStoreFlags = null;
        boolean depthStoreFlag = depth == null || depth.store();
                renderPass = context.legacyRenderPass(colorFormats, colorLoadOps, colorStores,
                        depthFormat, depthLoadOp, depthStoreFlag);
            }
        }

        RenderPass.RenderArea area = descriptor.renderArea();
        scissorX = area.x();
        scissorY = area.y();
        scissorWidth = area.width();
        scissorHeight = area.height();
        reportPassShape();
        return this;
    }

    /** 每个标签只打一次，避免每帧几十行。 */
    private void reportPassShape() {
        String label = passLabel();
        if (!PASS_REPORTED.add(label)) return;
        StringBuilder sb = new StringBuilder("[pass] \"").append(label).append("\" ");
        sb.append("colors=").append(colorViews.length).append('[');
        for (int slot = 0; slot < colorViews.length; slot++) {
            if (slot > 0) sb.append(", ");
            LavaFlowGpuTextureView view = colorViews[slot];
            if (view == null) { sb.append('-'); continue; }
            RenderPassDescriptor.Attachment attachment = colorAttachment(slot);
            sb.append(view.texture().label()).append(' ')
                    .append(loadOpName(attachment == null ? VK_ATTACHMENT_LOAD_OP_DONT_CARE : loadOp(attachment, false)))
                    .append(attachment != null && attachment.store() ? "/store" : "/drop");
        }
        sb.append("] depth=");
        if (depthView == null) {
            sb.append("none");
        } else {
            RenderPassDescriptor.Attachment attachment = depthAttachment();
            sb.append(depthView.texture().label()).append(' ')
                    .append(loadOpName(attachment == null ? VK_ATTACHMENT_LOAD_OP_DONT_CARE : loadOp(attachment, false)))
                    .append(attachment != null && attachment.store() ? "/store" : "/drop");
        }
        // 多子通道通道把附件表整个打出来一次：哪个下标是什么纹理、什么格式、怎么载入——
        // 帧缓冲顺序、颜色/输入附件的索引与清屏值只要有一处对不上，画面就是"水变绿"这种
        // 错位而不是报错，不打出这张表根本没法核对。
        if (layoutFormats != null) {
            java.util.List<RenderPassDescriptor.Attachment> all = descriptor.attachments();
            for (int i = 0; i < all.size(); i++) {
                RenderPassDescriptor.Attachment attachment = all.get(i);
                LavaFlowGpuTextureView view = view(attachment.textureView());
                sb.append(" a").append(i).append('=')
                        .append(view.texture().label()).append('/').append(layoutFormats[i])
                        .append('/').append(loadOpName(layoutLoadOps[i]))
                        .append(layoutStoreFlags[i] ? "/store" : "/drop");
            }
            sb.append(" subpasses=").append(descriptor.layout().subpasses().size());
            for (int s = 0; s < descriptor.layout().subpasses().size(); s++) {
                com.mojang.renderpearl.api.pipeline.RenderPassLayout.Subpass sp =
                        descriptor.layout().subpass(s);
                sb.append(" s").append(s).append(":c=[");
                for (int i = 0; i < sp.colorAttachments().size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(sp.colorAttachments().getByte(i));
                }
                sb.append("] i=[");
                for (int i = 0; i < sp.inputAttachments().size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(sp.inputAttachments().getByte(i));
                }
                sb.append("] d=").append(sp.depthStencilAttachment());
            }
            sb.append(" fb=[");
            for (int i = 0; i < layoutViews.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(Long.toHexString(layoutViews[i]));
            }
            sb.append(']');
        }
        sb.append(" extent=").append(outputWidth).append('x').append(outputHeight);
        System.getLogger("LavaFlow").log(System.Logger.Level.INFO, sb.toString());
    }

    private static String loadOpName(int op) {
        if (op == VK_ATTACHMENT_LOAD_OP_CLEAR) return "clear";
        if (op == VK_ATTACHMENT_LOAD_OP_LOAD) return "load";
        return "dontcare";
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
        activeSubpass = 0;
        // 这里绝不能清 pendingSubpassAdvances：它记的正是"通道开始之前，前端已经推进过的
        // 子通道数"。清了就等于没记，begin 之后所有子通道都落后一格——真机证据：
        //   blit_depth_bounds declaredSubpass=1 activeSubpass=0
        //   oit_transmittance_... declaredSubpass=2 activeSubpass=1
        // 表现就是水面/半透明变成一大块绿色乱数据（管线往 1 个颜色附件的子通道里写 2 个附件）。
        // 归属清零放在 end() 里，那是真正"这一轮结束"的位置。
        if (LavaFlowFrameStats.tracingPasses()) LavaFlowFrameStats.notePass(passLabel());
        // 有推迟下来的深度清屏时，先判断这个通道能不能就地清：要求渲染区域覆盖整张深度图，
        // 否则被裁掉的部分会留下旧内容——那种情况退回"进通道前先转 TRANSFER_DST 清掉"。
        //
        // 有推迟下来的深度清屏时，先判断这个通道能不能就地清：要求渲染区域覆盖整张深度图，
        // 否则被裁掉的部分会留下旧内容——那种情况退回"进通道前先转 TRANSFER_DST 清掉"。
        //
        // 多子通道通道也能就地清：clearDepthRenderPass() 会给它建一个"深度附件 DONT_CARE 载入、
        // 其余附件载入方式不变"的变体。这条路径比在通道外清更省——通道外清是一次全屏
        // TRANSFER_DST 写外加两条布局转换，而 DONT_CARE 载入让 tile 直接就地清，不产生总线写。
        if (depthView != null && encoder.hasPendingDepthClear(depthView.texture())) {
            RenderPass.RenderArea area = descriptor.renderArea();
            // 按深度图自己的尺寸判断，不是颜色附件的：两者分辨率不同（半分辨率深度、
            // mip 链）时，用 output 尺寸会把"只覆盖一部分"误判成整张覆盖，剩下那块留旧值。
            boolean fullArea = area.x() == 0 && area.y() == 0
                    && area.width() == depthView.texture().getWidth(0)
                    && area.height() == depthView.texture().getHeight(0);
            if (fullArea) pendingDepthClearInline = true;
            else encoder.flushPendingDepthClear(depthView.texture());
        }
        // Collect color attachment textures to avoid double-transition
        java.util.Set<LavaFlowGpuTexture> colorAttachmentTextures = colorAttachmentScratch;
        colorAttachmentTextures.clear();
        for (LavaFlowGpuTextureView view : colorViews) {
            if (view != null) colorAttachmentTextures.add(view.texture());
        }
        if (depthView != null) colorAttachmentTextures.add(depthView.texture());

        for (LavaFlowGpuTexture sampled : sampledTextures()) {
            // Skip if this texture is also a color/depth attachment in this pass
            // The render pass will handle its layout, avoiding ping-pong between
            // SAMPLED and COLOR_ATTACHMENT_OPTIMAL
            if (colorAttachmentTextures.contains(sampled)) continue;
            // 这张图上还挂着一笔推迟的深度清屏，而它现在要被当采样输入读：先在通道外
            // 把它清掉，否则读到的就是清之前的内容。（endPassNow 此时无事可做，
            // pendingPassEnd 为 false。）
            if (encoder.hasPendingDepthClear(sampled)) encoder.flushPendingDepthClear(sampled);
            int layout = LavaFlowVk.sampledLayout();
            if (sampled.layout() != layout) {
                encoder.transitionTo(sampled, layout);
            }
        }
        if (layoutViews != null) {
            // 多子通道通道：所有非深度附件都转进 GENERAL，和 legacyRenderPassLayout 里写的
            // initialLayout 对齐。这些附件的下标分散在各个子通道里（colorViews 只覆盖当前
            // 子通道的颜色槽），所以必须按 layoutViews 全量转，否则没被转到的那几张会以
            // 未知布局进通道。
            for (int i = 0; i < layoutViews.length; i++) {
                if (i == depthLayoutIndex) continue;
                LavaFlowGpuTexture texture = viewOfLayoutIndex(i);
                // 与 legacyRenderPassLayout 的判据一致：只有跨子通道被当输入读（或当颜色写超过
                // 一次）的附件才进 GENERAL，其余保持 COLOR_ATTACHMENT_OPTIMAL。
                int want = (layoutUsesGeneral(i) || LavaFlowVk.attachmentGeneral())
                        ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                if (texture != null && texture.layout() != want) {
                    encoder.transitionTo(texture, want);
                }
            }
        } else {
            for (int i = 0; i < colorViews.length; i++) {
                LavaFlowGpuTextureView view = colorViews[i];
                if (view != null) {
                    // For dynamic rendering, skip swap chain (slot 0) - the render pass handles its layout
                    if (!(context.dynamicRendering() && i == 0)) {
                        encoder.transitionTo(view.texture(), LavaFlowVk.colorAttachmentLayout());
                    }
                }
            }
        }
        if (depthView != null) {
            encoder.transitionTo(depthView.texture(), LavaFlowVk.depthAttachmentLayout());
        }
        if (!LAYOUT_DEBUG.isEmpty()) debugValidateLayouts();
        // Outside the render pass on purpose: the timestamps bracket begin..end, and recording them inside
        // would put pipeline work between the tile load and the tile store this is meant to measure.
        // 合并挂起时判断"这次深度清能不能在本通道里做"要用它；没有深度附件时记 0，别留旧句柄。
        // 记的是深度**纹理**的句柄，不是视图：clearDepthTexture 拿到的是纹理，两边比的是同一个东西。
        // 原来记的是视图句柄，texture.handle() == lastDepthAttachment 永远不成立，通道内清屏与推迟清屏都失效。
        encoder.noteDepthAttachment(depthView == null ? 0L : depthView.texture().handle());
        try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            // 计时槽要在 begin 之后取：beginLegacy 若续画进挂起的通道，这里拿到的就是那份通道尚未写
            // 时间戳的同一槽；若续画失败，endPassNow 已把挂起通道的时间戳写掉并推进计数，这里才拿到
            // 下一个空槽。反过来先取槽再 begin，会把新通道的标签写进挂起通道的槽，续画失败时同一槽
            // 被写两次时间戳、多出一个从没写过的查询。
            if (context.dynamicRendering() && renderPass == 0) beginDynamic(stack, false);
            else beginLegacy(stack, false);
            timedPass = encoder.beginTimedPass(this::passLabel);
            applyViewport(stack);
            setScissor(stack, scissorX, scissorY, scissorWidth, scissorHeight);
        }
        for (; pendingSubpassAdvances > 0; pendingSubpassAdvances--) {
            vkCmdNextSubpass(encoder.commandBuffer(), VK_SUBPASS_CONTENTS_INLINE);
            activeSubpass++;
        }
        if (pendingDepthClearInline) {
            recordPendingDepthClear();
            // 补发之后深度附件仍属于每个子通道，就地清在这里做没有问题。
            pendingDepthClearInline = false;
        }
        if (pipeline != null) recordPipelineBind();
        if (pendingVertexMask != 0) {
            try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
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
     * Ends the pass. A pass that never began but carries clears is begun and ended empty so its
     * load-op clears still happen; one with neither draws nor clears records nothing.
     */
    void end() {
        if (ended) return;
        ended = true;
        pendingSubpassAdvances = 0;
        try {
            if (!begun) {
                if (!hasClears) return;
                ensureBegun();
            }
            RenderPass.RenderArea endArea = descriptor.renderArea();
            boolean deferred = encoder.closePassForMerge(context.dynamicRendering(), renderPass,
                    legacyFramebuffer, endArea.x(), endArea.y(), endArea.width(), endArea.height(),
                    allAttachmentsStored(), passLabel());
            if (!deferred) {
                if (context.dynamicRendering()) cmdEndRendering(encoder.commandBuffer());
                else vkCmdEndRenderPass(encoder.commandBuffer());
            }
            // 通道序列不再逐条打印：只记进五秒汇总（按通道名聚合份数与平均绘制数），
            // 要看原始行加 -Dlavaflow.logPassRaw=true。
            if (LavaFlowFrameStats.enabled()) {
                LavaFlowFrameStats.passRecorded(passLabel(), colorSlotCount(), seqDraws, seqVertices);
                if (LavaFlowLog.PASS_RAW) reportPassSeq(passSequenceLine());
            }
            // 每份通道结束时归零：上一版忘了这一步，笔数在整局里累加，
            // 于是 Main 报出十七万笔这种明显不可能是真的数字。
            seqDraws = 0;
            seqVertices = 0;
            // 推迟结束时不能写时间戳（只许在通道外），交给 endPassNow 在真正结束后补。
            if (deferred) encoder.deferTimedPass(timedPass);
            else encoder.endTimedPass(timedPass);
            timedPass = -1;
            // 贴图动画通道把整张 atlas 写成 TRANSFER_DST 后就结束了；紧接着的地形、实体、GUI
            // 通道要采样同一张图，布局对不上就只能把通道拆开——Mali 上这一拆是一整屏 tile 的
            // 存回加 LOAD。通道此时已经逻辑关闭（submitRenderPass 先把 renderPassOpen 置假再进来），
            // 这里把写过的附件直接落回 SAMPLED，下一份通道进来时布局已经是对的。
            //
            // 判据原来只认 "Animate" / "Update light" 两个通道名的前缀，于是漏掉了往图集里画的
            // 离屏通道：真机日志里每帧稳定一次
            //   [split] minecraft:pipeline/gui_textured_premultiplied_alpha -> UI items atlas=2/2 (want=5)
            // 就是"Item_to_GUI_item_atlas" 把这张图集当颜色附件写完、GUI 通道又去采样它。多认一个
            // "附件名字里有 atlas" 就够了：布局转换本身没消失，但被挪到了通道外——通道外转换只要
            // 一个屏障，通道内转换要拆通道，这台设备拆一次 0.67 ms。
            if (SAMPLED_HANDOFF && !deferred && !encoder.renderPassOpen() && colorViews != null
                    && (passLabel().startsWith("Animate") || passLabel().startsWith("Update light")
                    || writesSharedAtlas())) {
                int want = LavaFlowVk.sampledLayout();
                for (LavaFlowGpuTextureView view : colorViews) {
                    if (view != null && !view.texture().isClosed() && view.texture().effectiveLayout() != want) {
                        encoder.transitionTo(view.texture(), want);
                    }
                }
            }
        } finally {
            // 无论是正常结束还是“什么都没录”的空通道，对象都回池子；
            // 放在 finally 里是因为上面那条 return 也是正常出口。
            reportSubpassDraws();
            encoder.releasePass(this);
        }
    }

    /**
     * 通道内清深度：{@code vkCmdClearAttachments}，不做整图布局转换。
     *
     * <p>真机实测（Mali-G76，快照-8）主深度每帧被清两次，走 {@code TRANSFER_DST} 的话每次要付
     * 两个整图屏障；在通道里清则是零个。渲染区域覆盖整张图这一前提已在 ensureBegun 里判过。
     */
    private void recordPendingDepthClear() {
        LavaFlowGpuTexture depthTexture = depthView.texture();
        Double value = encoder.takePendingDepthClear(depthTexture);
        if (value == null) return;
        try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            VkClearAttachment.Buffer clear = VkClearAttachment.calloc(1, stack)
                    .aspectMask(LavaFlowVk.aspect(depthTexture.getFormat())).colorAttachment(0);
            clear.clearValue().depthStencil().depth(value.floatValue()).stencil(0);
            VkClearRect.Buffer rect = VkClearRect.calloc(1, stack);
            rect.rect().offset().set(0, 0);
            rect.rect().extent().set(depthTexture.getWidth(0), depthTexture.getHeight(0));
            rect.baseArrayLayer(0).layerCount(depthTexture.getDepthOrLayers());
            vkCmdClearAttachments(encoder.commandBuffer(), clear, rect);
        }
    }

    /** The frontend's name for this pass, used as the key of the per-pass GPU breakdown. */
    private long legacyFramebuffer;

    private boolean allAttachmentsStored() {
        for (int i = 0; i < colorSlotCount(); i++) {
            RenderPassDescriptor.Attachment a = colorAttachment(i);
            if (a != null && !a.store()) return false;
        }
        RenderPassDescriptor.Attachment d = depthView == null ? null : depthAttachment();
        return d == null || d.store();
    }

    /**
     * 本通道是否把某张 atlas 当颜色附件写。图集是跨通道共享的：这一份通道写完，下一份就要采样它，
     * 所以结束时必须把它交回采样布局，否则下游只能拆通道来转（见调用处的注释）。
     */
    private boolean writesSharedAtlas() {
        if (colorViews == null) return false;
        for (LavaFlowGpuTextureView view : colorViews) {
            if (view == null || view.texture().isClosed()) continue;
            String label = view.texture().label();
            if (label != null && label.toLowerCase(java.util.Locale.ROOT).contains("atlas")) return true;
        }
        return false;
    }

    /** 包内可见：编码器要在通道泄漏时把名字打出来。 */
    String passLabel() {
        var label = descriptor.label();
        String value = label == null ? null : label.get();
        return value == null || value.isEmpty() ? "unnamed" : value;
    }

    private String passSequenceLine() {
        StringBuilder sb = new StringBuilder();
        sb.append('#').append(passSeqIndex++).append(' ').append(passLabel());
        int colors = colorSlotCount();
        int stored = 0;
        for (int i = 0; i < colors; i++) {
            RenderPassDescriptor.Attachment a = colorAttachment(i);
            if (a != null && a.store()) stored++;
        }
        sb.append(" color=").append(colors).append("/store").append(stored);
        RenderPassDescriptor.Attachment depth = depthView == null ? null : depthAttachment();
        sb.append(" depth=").append(depth == null ? "none" : (depth.store() ? "store" : "dontstore"));
        sb.append(" draws=").append(seqDraws);
        sb.append(" v=").append(seqVertices);
        RenderPass.RenderArea area = descriptor.renderArea();
        sb.append(" area=").append(area.width()).append('x').append(area.height());
        return sb.toString();
    }

    private static void reportPassSeq(String message) {
        LavaFlowLog.info("pass", message);
    }

    private void beginDynamic(MemoryStack stack, boolean resume) {
        LavaFlowFrameStats.passBegun(resume);
        // 拆通道后重开的是新的一次 render pass 实例，几何预算从零重新计。
        if (resume) passVertices = 0;
        int colorSlots = colorSlotCount();
        RenderPassDescriptor.Attachment depth = depthAttachment();
        VkRenderingAttachmentInfo.Buffer colorAttachments = VkRenderingAttachmentInfo.calloc(colorSlots, stack);
        for (int slot = 0; slot < colorSlots; slot++) {
            RenderPassDescriptor.Attachment attachment = colorAttachment(slot);
            VkRenderingAttachmentInfo renderingAttachment = colorAttachments.get(slot).sType$Default();
            if (attachment == null) {
                renderingAttachment.imageView(0).imageLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).storeOp(VK_ATTACHMENT_STORE_OP_DONT_CARE);
                continue;
            }
            boolean clear = clears(attachment, resume);
            // Use texture's tracked layout for imageLayout (single source of truth)
            // If UNDEFINED (new texture), fall back to the attachment layout in use
            int layout = LavaFlowVk.colorAttachmentLayout();
            if (colorViews[slot] != null) {
                int tracked = colorViews[slot].texture().effectiveLayout();
                if (tracked != VK_IMAGE_LAYOUT_UNDEFINED) layout = tracked;
            }
            renderingAttachment.imageView(colorViews[slot].handle())
                    .imageLayout(layout)
                    .loadOp(loadOp(attachment, resume))
                    .storeOp(attachment.store() ? VK_ATTACHMENT_STORE_OP_STORE : VK_ATTACHMENT_STORE_OP_DONT_CARE);

            if (clear && attachment.clearValue().color() != null) {
                Vector4fc value = attachment.clearValue().color();
                renderingAttachment.clearValue().color()
                        .float32(stack.floats(value.x(), value.y(), value.z(), value.w()));
            }
        }
        VkRenderingAttachmentInfo depthAttachment = null;
        if (depthView != null) {
            // Use texture's tracked layout for imageLayout (effectiveLayout includes pending)
            // If UNDEFINED (new texture), fall back to the attachment layout in use
            int depthLayout = depthView.texture().effectiveLayout();
            if (depthLayout == VK_IMAGE_LAYOUT_UNDEFINED) depthLayout = LavaFlowVk.depthAttachmentLayout();
            depthAttachment = VkRenderingAttachmentInfo.calloc(stack).sType$Default()
                    .imageView(depthView.handle()).imageLayout(depthLayout)
                    // 就地清深度时用 DONT_CARE 载入：省掉把旧 tile 读回来再整块覆盖的带宽。
                    .loadOp(pendingDepthClearInline ? VK_ATTACHMENT_LOAD_OP_DONT_CARE : loadOp(depth, resume))
                    .storeOp(depth.store() ? VK_ATTACHMENT_STORE_OP_STORE : VK_ATTACHMENT_STORE_OP_DONT_CARE);
            if (clears(depth, resume)) depthAttachment.clearValue().depthStencil()
                    .depth(depth.clearValue().depth()).stencil(depth.clearValue().stencil());
        }
        RenderPass.RenderArea area = descriptor.renderArea();
        VkRenderingInfo rendering = VkRenderingInfo.calloc(stack).sType$Default()
                .layerCount(1).viewMask(0).pColorAttachments(colorAttachments);
        rendering.renderArea().offset().set(area.x(), area.y());
        rendering.renderArea().extent().set(area.width(), area.height());
        if (depthAttachment != null) rendering.pDepthAttachment(depthAttachment);
        cmdBeginRendering(encoder.commandBuffer(), rendering);
    }

    /**
     * 动态渲染的入口在 1.3 之后进了核心：核心设备上没有启用 {@code VK_KHR_dynamic_rendering} 扩展，
     * 那个 KHR 别名就不会被解析，函数指针是 null（CI 上表现为 vkCmdBeginRenderingKHR 抛 NPE）。
     * 所以按版本级选入口，而不是按"有没有这个能力"。
     */
    private void cmdBeginRendering(VkCommandBuffer commandBuffer, VkRenderingInfo info) {
        if (context.core13()) org.lwjgl.vulkan.VK13.vkCmdBeginRendering(commandBuffer, info);
        else vkCmdBeginRenderingKHR(commandBuffer, info);
    }

    private void cmdEndRendering(VkCommandBuffer commandBuffer) {
        if (context.core13()) org.lwjgl.vulkan.VK13.vkCmdEndRendering(commandBuffer);
        else vkCmdEndRenderingKHR(commandBuffer);
    }

    private void beginLegacy(MemoryStack stack, boolean resume) {
        LavaFlowFrameStats.passBegun(resume);
        // 拆通道后重开的是新的一次 render pass 实例，几何预算从零重新计。
        if (resume) passVertices = 0;
        int colorSlots = colorSlotCount();
        RenderPassDescriptor.Attachment depth = depthAttachment();
        int attachmentCount = depthView == null ? 0 : 1;
        for (LavaFlowGpuTextureView view : colorViews) if (view != null) attachmentCount++;
        if (attachmentScratch.length != attachmentCount) attachmentScratch = new long[attachmentCount];
        long[] views = attachmentScratch;
        VkClearValue.Buffer clearValues;
        if (layoutViews != null) {
            // layout 路径的通道按 layout 的附件表建（OIT 是 7 个），pClearValues 必须正好 7 条、
            // 且按附件下标排。以前这里给的是"颜色槽 + 深度"的条数（OIT 只有 2 条），驱动照着
            // 通道声明的 7 条去读，多出来的 5 条读到的是栈上的残留：深度边界 / 透射率 / 累积
            // 这几张临时附件的清屏值成了随机数，合成出来就是黑水、绿云，而且每帧、每局都不一样。
            java.util.List<RenderPassDescriptor.Attachment> all = descriptor.attachments();
            int n = all.size();
            clearValues = VkClearValue.calloc(n, stack);
            for (int i = 0; i < n; i++) {
                RenderPassDescriptor.Attachment attachment = all.get(i);
                if (attachment == null || !clears(attachment, resume)) continue;
                if (i == depthLayoutIndex) {
                    clearValues.get(i).depthStencil()
                            .depth(attachment.clearValue().depth())
                            .stencil(attachment.clearValue().stencil());
                } else if (attachment.clearValue().color() != null) {
                    Vector4fc value = attachment.clearValue().color();
                    clearValues.get(i).color()
                            .float32(stack.floats(value.x(), value.y(), value.z(), value.w()));
                }
            }
            int viewIndex = 0;
            for (int slot = 0; slot < colorViews.length; slot++) {
                if (colorViews[slot] != null) views[viewIndex++] = colorViews[slot].handle();
            }
            if (depthView != null) views[viewIndex] = depthView.handle();
        } else {
            clearValues = VkClearValue.calloc(attachmentCount, stack);
            int attachmentIndex = 0;
            for (int slot = 0; slot < colorViews.length; slot++) {
                LavaFlowGpuTextureView view = colorViews[slot];
                if (view == null) continue;
                views[attachmentIndex] = view.handle();
                RenderPassDescriptor.Attachment attachment = colorAttachment(slot);
                if (clears(attachment, resume) && attachment.clearValue().color() != null) {
                    Vector4fc value = attachment.clearValue().color();
                    clearValues.get(attachmentIndex).color()
                            .float32(stack.floats(value.x(), value.y(), value.z(), value.w()));
                }
                attachmentIndex++;
            }
            if (depthView != null) {
                views[attachmentIndex] = depthView.handle();
                if (clears(depth, resume)) clearValues.get(attachmentIndex).depthStencil()
                        .depth(depth.clearValue().depth()).stencil(depth.clearValue().stencil());
            }
        }
        long beginRenderPass = resume ? resumeRenderPass()
                : (pendingDepthClearInline ? clearDepthRenderPass() : renderPass);
        long framebuffer = context.legacyFramebuffer(beginRenderPass,
                layoutViews != null ? layoutViews : views, outputWidth, outputHeight);
        legacyFramebuffer = framebuffer;
        RenderPass.RenderArea area = descriptor.renderArea();
        if (!resume) {
            // hasClears：这一份要清屏时不能续录上一份——清屏值是在 begin 里给的，
            // 续录等于把这次清屏吞掉（26.3 早就带这条判据，26.4/26.2 之前漏了）。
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
        vkCmdBeginRenderPass(encoder.commandBuffer(), begin, VK_SUBPASS_CONTENTS_INLINE);
    }

    /**
     * The all-load variant of this pass's render pass, used when the pass is split mid-way. Load ops
     * do not affect render-pass compatibility, so pipelines built against the original stay valid.
     */

    /** 有附件声明了"不存"，老构建器一律 STORE，这类通道要走 layout 构建器。 */
    private boolean hasTransientAttachment() {
        for (RenderPassDescriptor.Attachment attachment : descriptor.attachments()) {
            if (attachment != null && !attachment.store()) return true;
        }
        return false;
    }

    /** layout 构建器按附件下标取视图，视图缺失时退回老路径，别在建通道时踩空。 */
    private boolean attachmentsHaveViews() {
        for (RenderPassDescriptor.Attachment attachment : descriptor.attachments()) {
            if (attachment == null || attachment.textureView() == null) return false;
        }
        return true;
    }

    /**
     * 多子通道通道：附件必须按 layout 顺序铺（OIT 的深度附件不在末尾），并把子通道结构交给 context。
     * 单子通道的旧路径保持原样，两条路的帧缓冲顺序各自自洽。
     */
    private void layoutRenderPass(int depthLoadOp) {
        List<RenderPassDescriptor.Attachment> all = descriptor.attachments();
        int n = all.size();
        if (layoutFormats == null || layoutFormats.length != n) {
            layoutFormats = new int[n];
            layoutLoadOps = new int[n];
            layoutStoreFlags = new boolean[n];
            layoutViews = new long[n];
        }
        depthLayoutIndex = descriptor.layout().subpass(0).depthStencilAttachment();
        for (int i = 0; i < n; i++) {
            RenderPassDescriptor.Attachment attachment = all.get(i);
            LavaFlowGpuTextureView v = view(attachment.textureView());
            layoutViews[i] = v.handle();
            layoutFormats[i] = LavaFlowVk.format(v.texture().getFormat());
            layoutLoadOps[i] = loadOp(attachment, false);
            layoutStoreFlags[i] = attachment.store();
        }
        RenderPassDescriptor.Attachment depthAttachment = depthLayoutIndex >= 0 ? all.get(depthLayoutIndex) : null;
        depthStore = depthAttachment != null && depthAttachment.store();
        if (depthAttachment != null && depthLoadOp != VK_ATTACHMENT_LOAD_OP_DONT_CARE) {
            layoutLoadOps[depthLayoutIndex] = depthLoadOp;
        }
        renderPass = context.legacyRenderPassLayout(descriptor.layout().subpasses(), layoutFormats,
                layoutLoadOps, layoutStoreFlags, depthLayoutIndex, depthLoadOp, depthStore);
    }

    private long resumeRenderPass() {
        if (resumeRenderPass != 0) return resumeRenderPass;
        if (layoutFormats != null) {
            int[] loadOps = new int[layoutFormats.length];
            for (int i = 0; i < loadOps.length; i++) {
                loadOps[i] = layoutStoreFlags != null && i < layoutStoreFlags.length && layoutStoreFlags[i]
                        ? VK_ATTACHMENT_LOAD_OP_LOAD : VK_ATTACHMENT_LOAD_OP_DONT_CARE;
            }
            int depthLoadOp = depthStore ? VK_ATTACHMENT_LOAD_OP_LOAD : VK_ATTACHMENT_LOAD_OP_DONT_CARE;
            resumeRenderPass = context.legacyRenderPassLayout(descriptor.layout().subpasses(), layoutFormats,
                    loadOps, layoutStoreFlags, depthLayoutIndex, depthLoadOp, depthStore);
            return resumeRenderPass;
        }
        // Formats are the ones built at construction; only the load ops differ. 重新开通道是为了保住
        // 前半段的内容，所以只对真正存过的附件 LOAD；DONT_STORE 的附件没内容可保，LOAD 只会读回脏数据。
        for (int i = 0; i < colorLoadOps.length; i++) {
            if (colorViews[i] != null) {
                colorLoadOps[i] = colorStores[i] ? VK_ATTACHMENT_LOAD_OP_LOAD : VK_ATTACHMENT_LOAD_OP_DONT_CARE;
            }
        }
        int depthFormat = depthView == null ? VK_FORMAT_UNDEFINED
                : LavaFlowVk.format(depthView.texture().getFormat());
        RenderPassDescriptor.Attachment depthAttachment = depthView == null ? null : depthAttachment();
        boolean depthStoreFlag = depthAttachment == null || depthAttachment.store();
        resumeRenderPass = context.legacyRenderPass(colorFormats, colorLoadOps, colorStores, depthFormat,
                depthStoreFlag ? VK_ATTACHMENT_LOAD_OP_LOAD : VK_ATTACHMENT_LOAD_OP_DONT_CARE, depthStoreFlag);
        return resumeRenderPass;
    }

    /**
     * 当通道带推迟的就地清深度时，开通道所用的 RenderPass 变体（depthLoadOp 为 DONT_CARE）。
     *
     * <p>Mali-G76 这类移动 Tile 架构若传入 LOAD，会把 1080p 的整屏深度从 DDR 读回 Tile 缓存，
     * 而紧接着的 {@link #recordPendingDepthClear()} 又立刻把它整面覆盖——那次读纯属白付，
     * 1920x1080 的 32 位深度约 8.3MB/帧。改成 DONT_CARE 后 Tile 直接就地清，不产生总线读。
     *
     * <p>Vulkan 规范“Render Pass Compatibility”一节明文把 load/store 操作排除在兼容性判定之外，
     * 所以用它开出来的通道与 {@code renderPass} 兼容：已有管线、已有帧缓冲都能继续用，
     * 不需要重建任何东西。
     *
     * <p>两种情况退回原通道，不做这件事：
     * <ul>
     *   <li>多子通道 / 瞬时附件的通道（layoutFormats 非空）：深度载入方式与其它附件耦合，
     *       改单边会和 layout 构建器打架；</li>
     *   <li>描述符自己就带深度清屏值（loadOp=CLEAR）：那种情况本来就不读 DDR，改了反而会丢掉
     *       描述符要求的清屏值，只剩 pendingDepthClears 里记的那一个。</li>
     * </ul>
     */
    private long clearDepthRenderPass() {
        if (clearDepthRenderPass != 0) return clearDepthRenderPass;
        if (layoutFormats != null) {
            // 多子通道通道：只把深度附件的载入方式换成 DONT_CARE，其余附件的格式、载入方式、
            // 存储标志原样带过去。绝不能整条通道返回原 renderPass —— 那样深度是按 LOAD 载入的，
            // 紧接着的 vkCmdClearAttachments 才是 CLEAR，顺序反了：读进来的是上一帧的脏深度，
            // OIT 的 Depth Bounds 子通道据此算出的边界全错，全透明场景就会闪。
            RenderPassDescriptor.Attachment depthAttachment =
                    depthLayoutIndex >= 0 ? descriptor.attachments().get(depthLayoutIndex) : null;
            if (depthAttachment == null || clears(depthAttachment, false)) return renderPass;
            clearDepthRenderPass = context.legacyRenderPassLayout(descriptor.layout().subpasses(),
                    layoutFormats, layoutLoadOps, layoutStoreFlags, depthLayoutIndex,
                    VK_ATTACHMENT_LOAD_OP_DONT_CARE, depthStore);
            return clearDepthRenderPass;
        }
        RenderPassDescriptor.Attachment depthAttachment = depthAttachment();
        if (depthAttachment == null || clears(depthAttachment, false)) return renderPass;
        int depthFormat = LavaFlowVk.format(depthView.texture().getFormat());
        boolean depthStoreFlag = depthAttachment.store();
        clearDepthRenderPass = context.legacyRenderPass(colorFormats, colorLoadOps, colorStores, depthFormat,
                VK_ATTACHMENT_LOAD_OP_DONT_CARE, depthStoreFlag);
        return clearDepthRenderPass;
    }

    /**
     * Ends the running pass, transitions every bound texture to the sampled layout, and resumes the
     * pass with load ops so no contents are lost.
     *
     * <p>Needed when a texture is bound for sampling after the pass has begun while still in an
     * attachment layout: barriers cannot be recorded inside a render pass. Dynamic state, the bound
     * pipeline, and descriptor bindings are command-buffer state and survive the boundary untouched.
     */
    /**
     * Reads {@code -Dlavaflow.maxPassVertices=N}，按原始字符串缓存：测试会在同一 JVM 里改开关，
     * 所以每个通道 reset 时都重新查一次；非正整数与无法解析的值按 0（关闭）处理并警告一次。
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
     * 本段一笔都还没画时不拆——一笔绘制本身无法再分；多子通道通道也不拆（重开会让子通道回到 0、
     * DONT_STORE 附件丢内容，和 splitForSampledTransitions 的判据相同）。
     */
    private void maybeSplitForGeometryBudget(long incomingVertices) {
        if (maxPassVertices <= 0L || incomingVertices <= 0L) return;
        if (!begun || ended || passVertices == 0L) return;
        if (descriptor.layout().subpasses().size() > 1) return;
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
        if (context.dynamicRendering() && renderPass == 0) cmdEndRendering(encoder.commandBuffer());
        else vkCmdEndRenderPass(encoder.commandBuffer());
        encoder.markRenderPassClosed();
        try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            encoder.flushPendingBarriersOut(stack);
            if (context.dynamicRendering() && renderPass == 0) beginDynamic(stack, true);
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
     * Flushes a pending buffer-write dependency before a draw, keeping the barrier outside the pass.
     *
     * <p>Inside a render pass a barrier may only use graphics stages
     * (VUID-vkCmdPipelineBarrier-None-07892) and, on the legacy path, needs a subpass self-dependency
     * the render pass does not have (VUID-vkCmdPipelineBarrier-None-07889). A device copy is a transfer,
     * which is not a graphics stage, so there is no legal in-pass form for "the copy finished, now read
     * those vertices" — the pass has to be split instead, the same shape as splitForSampledTransitions.
     */
    private void flushPendingBufferBarrier() {
        if (!encoder.bufferWriteBarrierPending() && !encoder.indirectBarrierPending()
                && !encoder.inPassBufferWritePending()) return;
        // 通道内记下的缓冲写屏障必须在这里就拆通道发出去，不能等通道结束。
        //
        // 等通道结束的后果：同一通道里后面那个绘制读的是刚被拷贝写过的顶点/索引缓冲，而屏障
        // 还排在 vkCmdEndRenderPass 之后 —— 读的时候屏障根本没到，读到的是半截数据。真机上
        // 的表现就是个别的三角形被拉得极远，而且只偶尔出现（取决于那帧有没有在通道内录拷贝）。
        //
        // 通道内也发不出来：屏障在通道里只许命名图形阶段，写缓冲区的是 vkCmdCopyBuffer
        // （TRANSFER），图形阶段覆盖不到它的写。唯一合法的办法就是把通道拆开，在通道外用
        // ALL_COMMANDS 发，再带着载入操作重开。
        if (begun && !ended && (encoder.indirectBarrierPending() || encoder.inPassBufferWritePending())) {
            splitPassForBufferBarrier();
            return;
        }
        encoder.flushBufferWriteBarrier();
    }

    /**
     * 把通道拆开，在通道外建立"间接参数写完 → 命令处理器可以读"的依赖，再带着载入操作重开。
     *
     * <p>为什么非拆不可：DRAW_INDIRECT 不是图形阶段。通道内的屏障只许命名图形阶段
     * （VUID-vkCmdPipelineBarrier-None-07892），所以那条依赖在通道内表达不出来；而 ALL_GRAPHICS
     * 本身不含 DRAW_INDIRECT，写它等于没写。26.4-snapshot-10 把地形改成 indirect 绘制，参数是
     * vkCmdCopyBuffer 写完再由命令处理器在 DRAW_INDIRECT 阶段读的——不同步，命令处理器就会拿到
     * 还没写完的 vertexOffset/indexCount。真机上的表现是一个顶点飞到极远。
     *
     * <p>管线、顶点/索引绑定、描述符、动态状态都是命令缓冲状态，跨通道边界保持，不需要重绑。
     */
    private void splitPassForBufferBarrier() {
        if (context.dynamicRendering()) cmdEndRendering(encoder.commandBuffer());
        else vkCmdEndRenderPass(encoder.commandBuffer());
        encoder.markRenderPassClosed();
        try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            // 先落账（此时 renderPassOpen 已为 false，记到通道外那一侧），再在通道外发出去。
            // 通道内记下的那几笔也要一起搬出来 —— 它们同样只能用 ALL_COMMANDS 发。
            encoder.moveInPassBufferWriteBarriersOut();
            encoder.flushBufferWriteBarrier();
            encoder.flushPendingBarriersOut(stack);
            if (context.dynamicRendering() && renderPass == 0) beginDynamic(stack, true);
            else beginLegacy(stack, true);
        }
        encoder.markRenderPassOpen();
        encoder.clearIndirectBarrierPending();
    }

    /** Ends the pass, flushes the buffer-write barrier outside it, and resumes with load ops. */

    /** 每帧都在拆通道时，这里只打印一次"是谁拆的"，省得靠猜。 */
    private static final java.util.concurrent.atomic.AtomicBoolean MULTISUBPASS_SPLIT_REPORTED =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final java.util.Set<String> SPLIT_REPORTED = new java.util.HashSet<>();

    private boolean isColorAttachment(LavaFlowGpuTexture t) {
        for (LavaFlowGpuTextureView v : colorViews) {
            if (v != null && v.texture() == t) return true;
        }
        return false;
    }

    private void splitForSampledTransitions(List<LavaFlowGpuTexture> sampled) {
        LavaFlowFrameStats.passSplit();
        // 拆一次通道在 Mali 上是整个 tile buffer 的存回+LOAD，所以这里要说清是谁逼出来的，
        // 而且要说清"它到底是本通道的附件（真需要拆），还是布局跟踪算错（不该拆）"：
        //   real = pending 值（effectiveLayout）与已提交值（layout()）不一致 → 过渡只是排上了队
        //   isAttachment = 这个纹理就在本通道的 colorViews/depthView 里
        int want = LavaFlowVk.sampledLayout();
        StringBuilder why = new StringBuilder();
        for (LavaFlowGpuTexture t : sampled) {
            int have = t.effectiveLayout();
            if (have != want) {
                why.append(' ').append(t.label()).append('=')
                        .append(have).append('/').append(t.layout())
                        .append(t == (depthView == null ? null : depthView.texture())
                                ? "(depth)" : isColorAttachment(t) ? "(color)" : "");
            }
        }
        String line = (pipeline == null ? "(no pipeline)" : pipeline.name()) + " ->" + why;
        if (SPLIT_REPORTED.add(line)) {
            System.getLogger("LavaFlow").log(System.Logger.Level.INFO,
                    "[split] " + line + " (want=" + want + ")");
        }
        // 多子通道通道不能拆：拆 = 结束通道再 beginLegacy(resume=true)，而 resume 变体把
        // DONT_STORE 的附件按 DONT_CARE 载入 —— OIT 的 depthBounds / transmittance / accumulate
        // 全是 DONT_STORE，内容当场丢；更致命的是重开后 Vulkan 子通道回到 0，跟前端（以及我们
        // 记的 activeSubpass）已经不在同一位置，后续 nextSubpass 全部错位。
        // 真机表现：全透明场景（Lightmap 第一次被采样发生在 OIT 内部）时地形一闪一闪，
        // 放一个不透明方块（Solid 通道先采样、提前转过布局）就立刻不闪。
        // 这里改成把采样转换排到通道末尾，让编码器在 endPassNow 里发出去。
        if (descriptor.layout().subpasses().size() > 1) {
            if (MULTISUBPASS_SPLIT_REPORTED.compareAndSet(false, true)) {
                System.getLogger("LavaFlow").log(System.Logger.Level.INFO,
                        LavaFlowLog.t("[split] 多子通道通道不拆，采样转换推迟到通道末尾: ",
                                "[split] multi-subpass pass not split; sampled transitions deferred to its end: ")
                                + line);
            }
            for (LavaFlowGpuTexture texture : sampled) {
                if (texture.effectiveLayout() != want) encoder.transitionTo(texture, want);
            }
            return;
        }
        if (context.dynamicRendering()) cmdEndRendering(encoder.commandBuffer());
        else vkCmdEndRenderPass(encoder.commandBuffer());
        // 通道已经结束，编码器也必须知道 —— 否则 transitionTo 看到 renderPassOpen 还是 true，
        // 把转换排进"通道内"那一队。而 flushPendingBarriersIn 在每个绘制入口都排在
        // pushDescriptors() 之前，split 又正好发生在 pushDescriptors() 里面：这笔转换要等到
        // 下一次绘制才落地，触发 split 的那一次采样读的是旧布局的纹理。
        //
        // dynamicRendering 下更糟：通道内那一队在 renderPassOpen 期间整段不发（留给 endPassNow），
        // 于是重开的通道从头到尾都在旧布局上采样，直到通道结束才补屏障。
        encoder.markRenderPassClosed();
        try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            for (LavaFlowGpuTexture texture : sampled) {
                int layout = LavaFlowVk.sampledLayout();
                if (texture.effectiveLayout() != layout) {
                    encoder.transitionTo(texture, layout);
                }
            }
            // 此刻 renderPassOpen 已是 false，转换落在通道外那一侧；立刻发出去再重开通道，
            // 和 splitPassForBufferBarrier 一个形状。
            encoder.flushPendingBarriersOut(stack);
            if (context.dynamicRendering() && renderPass == 0) beginDynamic(stack, true);
            else beginLegacy(stack, true);
        }
        encoder.markRenderPassOpen();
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
            int l = t.effectiveLayout();
            if (l != VK_IMAGE_LAYOUT_GENERAL && l != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
                report("Sampled texture " + System.identityHashCode(t) + " has pre-begin layout " + l
                        + " (expected GENERAL or SHADER_READ_ONLY_OPTIMAL)");
            }
        }
        for (LavaFlowGpuTextureView view : colorViews) {
            if (view == null) continue;
            int l = view.texture().effectiveLayout();
            if (l != VK_IMAGE_LAYOUT_GENERAL && l != VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL) {
                report("Color attachment " + System.identityHashCode(view.texture()) + " has pre-begin layout " + l
                        + " (expected GENERAL or COLOR_ATTACHMENT_OPTIMAL)");
            }
        }
        if (depthView != null) {
            int l = depthView.texture().effectiveLayout();
            if (l != VK_IMAGE_LAYOUT_GENERAL && l != VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL) {
                report("Depth attachment " + System.identityHashCode(depthView.texture()) + " has pre-begin layout " + l
                        + " (expected GENERAL or DEPTH_STENCIL_ATTACHMENT_OPTIMAL)");
            }
        }
    }

    private static void report(String message) {
        String full = "[LavaFlow layout-debug] " + message;
        if (LAYOUT_DEBUG.equals("throw")) throw new IllegalStateException(full);
        System.getLogger("LavaFlow").log(System.Logger.Level.WARNING, full);
    }

    @Override public void setViewport(int x, int y, int width, int height) {
        viewportX = x;
        viewportY = y;
        viewportWidth = width;
        viewportHeight = height;
        // 渲染通道外记录 vkCmdSetViewport 是非法的，所以通道还没开始时只记下来，begin 时一并下发。
        if (begun) {
            try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
                applyViewport(stack);
            }
        }
    }

    private void applyViewport(MemoryStack stack) {
        VkViewport.Buffer viewport = VkViewport.calloc(1, stack).x(viewportX).y(viewportY)
                .width(viewportWidth).height(viewportHeight).minDepth(0).maxDepth(1);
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
        // 旧版渲染通道的子通道颜色附件数是写死的，VkPipelineColorBlendStateCreateInfo 必须正好
        // 报这么多。数量能对上就不必多说；对不上时驱动可能读越界（Mali 上是空指针），这一行是
        // 崩溃前唯一能落盘的证词，所以只说一次、直接 WARNING。
        int passColorTargets = activeColorTargetCount();
        // OIT 管线一条一条打一次：声明的子通道/颜色数 vs 实际绑定时所在的子通道/颜色数。
        // "水变绿"这类错位只会表现在画面上，这一行是唯一能把"管线以为自己在几号子通道"
        // 和"我们真正在几号子通道"摆在一起看的地方。
        // 由 -Dlavaflow.debugBinds=true 打开；原因同上方注释。
        if (LavaFlowLog.DEBUG_BINDS && BIND_REPORTED.add(pipeline.name())) {
            StringBuilder sb = new StringBuilder("[bind] ").append(pipeline.name())
                    .append(" declaredSubpass=").append(pipeline.declaredSubpass())
                    .append(" activeSubpass=").append(activeSubpass)
                    .append(" declaredColors=").append(pipeline.colorTargetCount())
                    .append(" activeColors=").append(passColorTargets)
                    .append(" uniforms=[");
            for (LavaFlowRenderPipeline.Entry entry : pipeline.entries()) {
                sb.append(entry.name()).append(':').append(entry.type()).append(' ');
            }
            sb.append(']');
            LavaFlowLog.info("bind", sb.toString());
        }
        if (passColorTargets != pipeline.colorTargetCount() && !colorTargetMismatchReported) {
            colorTargetMismatchReported = true;
            System.getLogger("LavaFlow").log(System.Logger.Level.WARNING,
                    "render pass colour attachments " + passColorTargets + " != pipeline "
                            + pipeline.name() + " declares " + pipeline.colorTargetCount()
                            + "; padding the blend state to the larger count");
        }
        vkCmdBindPipeline(encoder.commandBuffer(), VK_PIPELINE_BIND_POINT_GRAPHICS,
                pipeline.pipelineFor(depthVkFormat, renderPass, passColorTargets, activeSubpass));
    }

    // ---- snapshot-6 的附件模型 ------------------------------------------------------------
    // 6 里渲染通道不再分"颜色列表 / 深度附件"，而是由 RenderPassLayout 的 subpass 声明附件下标：
    // colorAttachments() 是每个颜色槽对应的附件下标（ByteList，槽位顺序即绘制顺序），
    // depthStencilAttachment() 是深度槽的附件下标，ATTACHMENT_UNUSED 表示该槽空着。
    // 附件本身是 RenderPassDescriptor.Attachment(textureView, load, store, clearValue)。
    /** 该 layout 附件是否需要跨子通道的 GENERAL 布局（判据与 legacyRenderPassLayout 相同）。 */
    private boolean layoutUsesGeneral(int index) {
        int colorUses = 0;
        java.util.List<com.mojang.renderpearl.api.pipeline.RenderPassLayout.Subpass> subs =
                descriptor.layout().subpasses();
        for (int s = 0; s < subs.size(); s++) {
            var sp = subs.get(s);
            for (int i = 0; i < sp.inputAttachments().size(); i++) {
                if (sp.inputAttachments().getByte(i) == index) return true;
            }
            for (int i = 0; i < sp.colorAttachments().size(); i++) {
                if (sp.colorAttachments().getByte(i) == index) colorUses++;
            }
        }
        return colorUses > 1;
    }

    /** layout 附件下标 → 对应纹理（layoutViews 的下标就是 descriptor.attachments() 的下标）。 */
    private LavaFlowGpuTexture viewOfLayoutIndex(int index) {
        java.util.List<RenderPassDescriptor.Attachment> all = descriptor.attachments();
        if (index < 0 || index >= all.size()) return null;
        LavaFlowGpuTextureView view = view(all.get(index).textureView());
        return view == null ? null : view.texture();
    }

    private RenderPassLayout.Subpass subpass0() { return descriptor.layout().subpass(0); }

    private RenderPassDescriptor.Attachment attachmentAt(int index) {
        return index == RenderPassLayout.ATTACHMENT_UNUSED || index >= descriptor.attachments().size()
                ? null : descriptor.attachments().get(index);
    }

    private RenderPassDescriptor.Attachment colorAttachment(int slot) {
        return slot >= subpass0().colorAttachments().size()
                ? null : attachmentAt(subpass0().colorAttachments().getByte(slot));
    }

    private RenderPassDescriptor.Attachment depthAttachment() {
        return attachmentAt(subpass0().depthStencilAttachment());
    }

    private int colorSlotCount() { return subpass0().colorAttachments().size(); }

    /**
     * 当前子通道的颜色附件数。多子通道 layout 下每个子通道的附件集不同（OIT 的 Depth Bounds 是 1、
     * Transmittance 是 2），绑管线时必须按"现在在哪个子通道"取，否则拿到的是给别的子通道建的变体。
     */
    private int activeColorTargetCount() {
        var layout = descriptor.layout();
        if (activeSubpass <= 0 || activeSubpass >= layout.subpasses().size()) return colorSlotCount();
        return layout.subpass(activeSubpass).colorAttachments().size();
    }

    /** 该附件这一帧要不要清：有 clear 值且不是续录。 */
    private static boolean clears(RenderPassDescriptor.Attachment attachment, boolean resume) {
        return !resume && attachment != null && attachment.clearValue() != null;
    }

    /**
     * 该附件的 load op：能清就清；拆通道重开（resume）时必须 LOAD 第一段 STORE 下来的内容，
     * 与 legacy 的 {@link #resumeRenderPass()} 判据一致（按 store 而不是 load）；首次打开才按 load 标志。
     */
    private static int loadOp(RenderPassDescriptor.Attachment attachment, boolean resume) {
        if (clears(attachment, resume)) return VK_ATTACHMENT_LOAD_OP_CLEAR;
        if (attachment == null) return VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        if (resume) return attachment.store() ? VK_ATTACHMENT_LOAD_OP_LOAD : VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        return attachment.load() ? VK_ATTACHMENT_LOAD_OP_LOAD : VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    }

    /**
     * 子通道边界。多子通道通道早期被塌成单子通道时，这里调用 vkCmdNextSubpass 属于非法调用
     * （Mali 上是驱动 SIGSEGV，26.4-snapshot-10 的 OIT 通道即如此）；通道按 layout 建出之后，
     * 推进子通道是合法的。
     */
    /**
     * 单子通道 layout 上没有子通道可推进，直接返回。
     */
    @Override public void nextSubpass() {
        if (descriptor.layout().subpasses().size() <= 1 || ended) return;
        // 没有 render pass 就没有子通道可推（多子通道通道已强制走 legacy，这里是兜底：
        // 真进了动态渲染，vkCmdNextSubpass 是非法调用，不如把它变成一条明确的账目错误）。
        if (renderPass == 0) {
            if (!dynamicSubpassReported) {
                dynamicSubpassReported = true;
                LavaFlowLog.warn("subpass",
                        "多子通道通道落到了动态渲染上，子通道无法推进；已忽略。"
                                + " renderPass=0，通道 \"" + passLabel() + "\"");
            }
            return;
        }
        // 前端会在"本子通道一笔都没画"时也推进子通道（空场景下 Depth Bounds 就是这种情况）。
        // 那时我们的通道还没 begin，vkCmdNextSubpass 发不出去；以前直接 return、不记账，于是
        // 我们的子通道计数从此比前端少一位：后面所有绑定都落在错的子通道上（日志里那条
        // "colour attachments 1 != pipeline oit_transmittance... declares 2" 就是它），
        // 用的也是给别的子通道建的管线变体。
        // 现在先记账，begin 之后立刻补发。
        if (!begun) {
            pendingSubpassAdvances++;
            return;
        }
        vkCmdNextSubpass(encoder.commandBuffer(), VK_SUBPASS_CONTENTS_INLINE);
        activeSubpass++;
    }


    boolean hasDepth() { return depthAttachment() != null; }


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
        // 缓冲切片（每笔 draw 都会换）不影响采样纹理集合；纹理型 uniform 才会。
        if (!(value instanceof GpuBufferSlice)) sampledEpoch++;
    }
    @Override public void pushConstants(ByteBuffer value) {
        if (pipeline == null) throw new IllegalStateException("Must bind a pipeline before pushing constants");
        vkCmdPushConstants(encoder.commandBuffer(), pipeline.pipelineLayout(), Integer.MAX_VALUE, 0, value);
    }
    @Override public void enableScissor(int x, int y, int width, int height) {
        if (begun) {
            try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) { setScissor(stack, x, y, width, height); }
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
            try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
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
    @Override public void drawIndexed(int indexCount, int instanceCount, int firstIndex, int baseVertex, int firstInstance) {
        long vertices = verticesOf(indexCount, instanceCount);
        seqDraws++;
        // 和两条 indirect 路径同一件事：绘制前必须把"缓冲被写过"的依赖建立起来。
        // 这条以前漏了 —— 只有 drawIndirect / drawIndexedIndirect 会调它，于是凡是通过
        // drawIndexed 读刚上传的顶点/索引缓冲的绘制都没有同步。快照-10 把地形改成 indirect
        // 之后，剩下的非间接绘制（实体、方块实体、第一人称手臂）正好走这条路，真机表现就是
        // 尖刺变少但没消失。
        flushPendingBufferBarrier();
        maybeSplitForGeometryBudget(vertices);
        if (encoder.hasPendingBarriersIn()) {
            try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) { encoder.flushPendingBarriersIn(stack); }
        }
        pushDescriptors();
        noteDrawKind("drawIndexed");
        if (LavaFlowDrawCheck.ENABLED) {
            LavaFlowDrawCheck.check(LavaFlowFrameStats.totalFrames(), pipeline == null ? "" : pipeline.name(),
                    watchedVertexBuffer, watchedVertexOffset, pipeline == null ? 0 : pipeline.vertexStride(),
                    baseVertex, watchedIndexBuffer,
                    encoder.boundIndexType() == VK_INDEX_TYPE_UINT16 ? 2 : 4, firstIndex, indexCount);
        }
        if (DEBUG_DRAWS) logIndexedDraw(indexCount, firstIndex, baseVertex);
        if (LavaFlowDataWatch.ENABLED) noteTerrainHandles();
        noteDrawVertices(vertices);
        vkCmdDrawIndexed(encoder.commandBuffer(), indexCount, instanceCount, firstIndex, baseVertex, firstInstance);
    }
    /**
     * 把这一笔绘制正在用的顶点/索引缓冲登记给上传哨兵。
     *
     * <p>哨兵不认识地形用的缓冲，只能跟着绘制学：登记过之后，它盯的就只是这几个句柄的上传，
     * 于是菜单、GUI、贴图的上传既不会占用它的行数预算，也不会被它按 28 字节一行误读。
     */
    private void noteTerrainHandles() {
        String name = pipeline == null ? "" : pipeline.name();
        if (!name.contains("terrain") && !name.contains("water")) return;
        LavaFlowDataWatch.watchDraw(encoder.boundVertexHandle(0), encoder.boundIndexHandle());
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
        if (drawCount <= 0) return;
        seqDraws += drawCount;
        flushPendingBufferBarrier();
        if (encoder.hasPendingBarriersIn()) {
            try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) { encoder.flushPendingBarriersIn(stack); }
        }
        pushDescriptors();
        noteDrawKind("multiDrawIndexed");
        if (LavaFlowDataWatch.ENABLED) noteTerrainHandles();
        VkCommandBuffer commandBuffer = encoder.commandBuffer();
        // 只有设备真的启用了 multiDrawIndirect 才打包：未启用时 count>1 的 vkCmdDrawIndexedIndirect
        // 按规范非法（drawCount 必须为 1），驱动"照做"是运气不是保证。Mali-G76 上报的就是 false，
        // 见真机日志 "device core features: multiDrawIndirect=false"。
        if (packMultiDraw() && drawCount > 1 && context.multiDrawIndirect()) {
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
                if (drawsNothing(arrayIndexCount, instanceCount)) {
                    LavaFlowFrameStats.multiDrawSkipped(1);
                    record += VkMultiDrawIndexedInfoEXT.SIZEOF;
                    continue;
                }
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
            if (drawsNothing(indexCount, instanceCount)) {
                LavaFlowFrameStats.multiDrawSkipped(1);
                continue;
            }
            long vertices = verticesOf(indexCount, instanceCount);
            maybeSplitForGeometryBudget(vertices);
            vkCmdDrawIndexed(commandBuffer, indexCount, instanceCount, firstIndex, vertexOffset, firstInstance);
            noteDrawVertices(vertices);
            LavaFlowFrameStats.multiDrawEmulated(1);
        }
    }
    /**
     * 把这批 multi-draw 记录转成 {@link VkDrawIndexedIndirectCommand} 数组，上传到 device-local，然后
     * 只发一条 {@code vkCmdDrawIndexedIndirect}。
     *
     * <p>记录里只有 indexCount / firstIndex / vertexOffset 逐条不同，instanceCount 与 firstInstance 是
     * 整批共用的——间接命令的五个字段正好能无损装下，所以这一步不丢信息，也不是"近似打包"。
     *
     * <p><b>参数写进映射内存，不走 device-local 拷贝。</b>后者要经 {@code vkCmdCopyBuffer}，而这条拷贝是
     * 在通道内录的：拷贝属于 TRANSFER 阶段，通道内的屏障只许命名图形阶段，唯一的合法解法是拆通道——
     * 在这台设备上拆一次 0.67 ms（驱动基准的 {@code mc_pass_switch}），每批拆一次等于把打包的收益全赔回去。
     *
     * <p>映射块属于本提交槽位（{@code transientMemory} 一个槽位一份，槽位的 fence 没信号就不会被回收），
     * 而写入发生在录制期、提交之前：Vulkan 对主机写入的可见性保证正是"提交时，提交之前完成的主机写入
     * 对设备可用"，因此不需要任何屏障。这也是为什么这里不用 {@code uploadGpu}。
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
        int recordInts = INDEXED_INFO_INTS;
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
                int record = basePosition + draw * recordInts;
                indexCount = indexInfo.get(record + INDEXED_INFO_INDEX_COUNT);
                firstIndex = indexInfo.get(record + INDEXED_INFO_FIRST_INDEX);
                vertexOffset = indexInfo.get(record + INDEXED_INFO_VERTEX_OFFSET);
            }
            if (drawsNothing(indexCount, instanceCount)) {
                LavaFlowFrameStats.multiDrawSkipped(1);
                continue;
            }
            packedCommands.putInt(indexCount).putInt(instanceCount)
                    .putInt(firstIndex).putInt(vertexOffset).putInt(firstInstance);
            packed++;
            packedVertices += verticesOf(indexCount, instanceCount);
        }
        if (packed == 0) return;
        if (!PACK_LOGGED && LavaFlowLog.LOG_PACK) {
            PACK_LOGGED = true;
            LavaFlowLog.info("pack", "multiDraw pack ENGAGED: first batch " + drawCount + " records -> 1 command");
        }
        PACK_BATCHES++;
        PACK_RECORDS += packed;
        packedCommands.flip();
        // 映射内存而不是 device-local：理由见方法注释。块是槽位私有的，提交前写入即对设备可见。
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
    /**
     * 按 limits.maxDrawIndirectCount 把一次 indirect 切成若干条合法下发。
     *
     * <p>超限是非法调用，驱动通常只执行前 N 条，表现为地形缺块。PanVK 报 65535；
     * Mali-G76 报 1 且 multiDrawIndirect=false，那种设备根本走不到这里。
     */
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

    /** 非索引版的同一件事：drawCount 也受 maxDrawIndirectCount 限制。 */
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
        flushPendingBufferBarrier();
        if (encoder.hasPendingBarriersIn()) {
            try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) { encoder.flushPendingBarriersIn(stack); }
        }
        pushDescriptors();
        noteDrawKind("drawIndexedIndirect");
        if (DEBUG_DRAWS) logIndirectDraw(buffer, count);
        LavaFlowGpuBuffer parameters = (LavaFlowGpuBuffer) buffer.buffer();
        encoder.noteBufferTouched(parameters.handle());
        if (count <= 1 || context.multiDrawIndirect()) {
            // drawCount 的上限是 limits.maxDrawIndirectCount，multiDrawIndirect 只说明它可以大于 1。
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
        // Copy the range out in one sequential pass before reading fields from it. The allocation asks for
        // host-cached memory, but that is a preference: where the device offers only uncached host memory this
        // keeps the cost of reading it to one streaming copy instead of many narrow reads.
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
        // 试过在这里合并首尾相接的记录（前一条 firstIndex+indexCount == 后一条 firstIndex 且
        // vertexOffset/instanceCount/firstInstance 相同），真机实测 m=0.0：Sodium 的批里记录从不相邻，
        // 一次都没合上。已删除，不再重复这个尝试——省下的是理论上的，实测为零。
        // 这里试过"合并首尾相接的记录"：带 Sodium 时 m=0.0，vanilla 时候选对数 a=0.0，两种批处理都
        // 不相邻——vanilla 每条记录都有自己的 vertexOffset（不同区块的顶点基址），Sodium 的布局也不相接。
        // 所以这条命令数优化在两种上游批处理下都不成立，别再重试。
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
        if (encoder.hasPendingBarriersIn()) {
            try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) { encoder.flushPendingBarriersIn(stack); }
        }
        pushDescriptors();
        noteDrawKind("draw");
        noteDrawVertices(vertices);
        vkCmdDraw(encoder.commandBuffer(), vertexCount, instanceCount, firstVertex, firstInstance);
    }
    @Override public void multiDraw(IntBuffer counts, int firstInstance, int instanceCount, int firstVertex) { unsupported(); }
    @Override public void multiDraw(IntBuffer counts, IntBuffer firstVertices, int instanceCount) { unsupported(); }
    @Override public void drawIndirect(GpuBufferSlice buffer, int count) {
        flushPendingBufferBarrier();
        if (encoder.hasPendingBarriersIn()) {
            try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) { encoder.flushPendingBarriersIn(stack); }
        }
        pushDescriptors();
        noteDrawKind("drawIndirect");
        LavaFlowGpuBuffer parameters = (LavaFlowGpuBuffer) buffer.buffer();
        encoder.noteBufferTouched(parameters.handle());
        if (count <= 1 || context.multiDrawIndirect()) {
            // 非索引版同样受 maxDrawIndirectCount 限制。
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
            if (sampled.get(i).effectiveLayout() != LavaFlowVk.sampledLayout()) {
                splitForSampledTransitions(sampled);
                break;
            }
        }
        LavaFlowFrameStats.descriptorPushed();
        if (context.pushDescriptors()) {
            try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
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
        boolean dynamic = pipeline.dynamicUniforms() && LavaFlowElision.DYNAMIC_UNIFORM_OFFSETS;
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
                    TextureViewAndSampler binding = sampledBinding(entry, i);
                    keyValues[at] = ((LavaFlowGpuTextureView) binding.view()).handle();
                    keyValues[at + 1] = ((LavaFlowGpuSampler) binding.sampler()).handle();
                    keyValues[at + 2] = 0;
                    resourceHandles[handleCount++] = keyValues[at];
                    resourceHandles[handleCount++] = keyValues[at + 1];
                }
                case INPUT_ATTACHMENT -> {
                    // Input attachment: only the image view, no sampler. Layout must be attachment optimal
                    // (or general) at the point of subpassLoad; the render pass ensures this.
                    Object value = i < uniforms.size() ? uniforms.get(i) : null;
                    LavaFlowGpuTextureView view;
                    if (value instanceof TextureViewAndSampler binding) {
                        view = (LavaFlowGpuTextureView) binding.view();
                    } else if (value instanceof com.mojang.renderpearl.api.textures.GpuTextureView v) {
                        view = (LavaFlowGpuTextureView) v;
                    } else {
                        throw new IllegalStateException("Uniform " + entry.name() + " (slot " + i + ") is "
                                + (value == null ? "missing" : value.getClass().getName())
                                + ", expected TextureViewAndSampler or GpuTextureView for input attachment");
                    }
                    keyValues[at] = view.handle();
                    keyValues[at + 1] = 0;
                    keyValues[at + 2] = 0;
                    resourceHandles[handleCount++] = keyValues[at];
                }
            }
        }
        LavaFlowDescriptorCache cache = encoder.device().descriptorCache();
        LavaFlowDescriptorCache.Key key = keyProbe.reset(pipeline.descriptorSetLayout(), keyValues);
        long descriptorSet = cache.lookup(key);
        boolean reused = descriptorSet != 0;
        if (reused) LavaFlowFrameStats.descriptorSetReused();
        try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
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
                    TextureViewAndSampler binding = sampledBinding(entry, i);
                    LavaFlowGpuTextureView view = (LavaFlowGpuTextureView) binding.view();
                    LavaFlowGpuTexture sampledTexture = view.texture();
                    if (sampledTexture.effectiveLayout() != LavaFlowVk.sampledLayout()) {
                        throw new IllegalStateException("Sampled image " + entry.name() + " is not shader-readable (layout " + sampledTexture.effectiveLayout() + ")");
                    }
                    write.pImageInfo(scratch.imageInfo(i)
                            .sampler(((LavaFlowGpuSampler) binding.sampler()).handle()).imageView(view.handle())
                            .imageLayout(LavaFlowVk.sampledLayout()));
                }
                case INPUT_ATTACHMENT -> {
                    Object value = i < uniforms.size() ? uniforms.get(i) : null;
                    LavaFlowGpuTextureView view;
                    if (value instanceof TextureViewAndSampler binding) {
                        view = (LavaFlowGpuTextureView) binding.view();
                    } else if (value instanceof com.mojang.renderpearl.api.textures.GpuTextureView v) {
                        view = (LavaFlowGpuTextureView) v;
                    } else {
                        throw new IllegalStateException("Uniform " + entry.name() + " (slot " + i + ") is "
                                + (value == null ? "missing" : value.getClass().getName())
                                + ", expected TextureViewAndSampler or GpuTextureView for input attachment");
                    }
                    // Input attachment: subpassLoad reads from the attachment directly, layout must be
                    // ATTACHMENT_OPTIMAL (or GENERAL). No sampler.
                    write.pImageInfo(scratch.imageInfo(i)
                            .sampler(0).imageView(view.handle())
                            .imageLayout(LavaFlowVk.attachmentLayout()));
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

    /**
     * 组合图像采样器的取值。快照-10 的 OIT 深度界通道传的是裸视图（没有采样器），
     * 这种槽位按最近邻 + clamp-to-edge 兜底；常规通道传的仍是视图与采样器打包的 record。
     */
    private TextureViewAndSampler sampledBinding(LavaFlowRenderPipeline.Entry entry, int index) {
        Object value = index < uniforms.size() ? uniforms.get(index) : null;
        if (value instanceof TextureViewAndSampler binding) return binding;
        if (value instanceof com.mojang.renderpearl.api.textures.GpuTextureView view) {
            return new TextureViewAndSampler(view, context.defaultSampler());
        }
        throw new IllegalStateException("Uniform " + entry.name() + " (slot " + index + ") is "
                + (value == null ? "missing" : value.getClass().getName())
                + ", expected TextureViewAndSampler or GpuTextureView");
    }

    /** Textures behind the sampled-image uniforms currently bound, in slot order. */
    private void sampledTexturesCollect(List<LavaFlowGpuTexture> out) {
        if (pipeline == null) return;
        // 遍历"所有 uniform 槽"，不是只遍历 pipeline.sampledIndices()。
        //
        // 一条通道里 MC 会换管线，后换上的管线可能把某张纹理当采样输入读（26.4 的 OIT 就是：
        // Accumulate 阶段才用到 Lightmap），而那张纹理此刻还停在上一条通道留下的
        // COLOR_ATTACHMENT_OPTIMAL 布局。若只在当前管线的采样槽里找，它要等通道中途被绑定时
        // 才发现——那时已经无法安全地转布局：多子通道通道不能拆（拆了 DONT_STORE 的附件直接丢
        // 内容、子通道位置错位），只能把转换推到通道末尾，触发那次采样读的就是旧布局。
        //
        // 通道开始前就把这些纹理全转成可采样布局，上述窗口就不存在了。输入附件槽位放的是本通道
        // 的附件视图，必须跳过，否则会把正在用的附件切成采样布局。
        List<LavaFlowRenderPipeline.Entry> entries = pipeline.entries();
        int count = Math.min(entries.size(), uniforms.size());
        for (int index = 0; index < count; index++) {
            if (entries.get(index).type() == LavaFlowRenderPipeline.EntryType.INPUT_ATTACHMENT) continue;
            Object value = uniforms.get(index);
            if (value instanceof TextureViewAndSampler binding) {
                out.add(((LavaFlowGpuTextureView) binding.view()).texture());
            } else if (value instanceof com.mojang.renderpearl.api.textures.GpuTextureView view) {
                out.add(((LavaFlowGpuTextureView) view).texture());
            }
        }
    }
    // Input attachment textures are read via subpassLoad, not sampled. They don't need to be
    // in sampled layout and shouldn't be listed here.
    
    /**
     * 当前绑定的采样纹理，按 uniform 槽序。
     *
     * <p>这份集合只在"绑定了哪张纹理"变化时才会变——换管线、换某个槽的内容。而调用方
     * {@link #pushDescriptors()} 是每笔 draw 都走一遍的：以前每次都重新遍历管线全部槽位、逐个
     * {@code instanceof} 判断，几千笔 draw 就是几千次全量扫描。现在用一个代计数器把它压成
     * "代没变就直接复用"。缓冲型 uniform（切片偏移）变化不会进这个代，它们不影响采样纹理集合。
     */
    private List<LavaFlowGpuTexture> sampledTextures() {
        if (sampledEpoch != sampledScannedEpoch) {
            sampledScratch.clear();
            sampledTexturesCollect(sampledScratch);
            sampledScannedEpoch = sampledEpoch;
        }
        return sampledScratch;
    }

    private static void unsupported() { throw new UnsupportedOperationException("LavaFlow graphics pipeline binding is not initialized"); }
}
