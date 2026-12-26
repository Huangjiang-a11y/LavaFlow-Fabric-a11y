package dev.lavaflow.minecraft.vulkan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Frame pacing statistics for LavaFlow development, enabled with {@code -Dlavaflow.frameStats=true}.
 *
 * <p>Reports the median and 99th percentile frame interval rather than an average, because backend
 * cost shows up as a heavy tail that an average hides. Disabled by default and free when disabled:
 * the only cost on the presentation path is one field read.
 */
public final class LavaFlowFrameStats {
    private static final boolean ENABLED = Boolean.getBoolean("lavaflow.frameStats");
    private static final System.Logger LOGGER = System.getLogger("LavaFlow");
    private static final int WINDOW = 600;
    // A short rolling window for the F3 line, kept whether or not the periodic report is enabled: the overlay
    // asks for the GPU time every frame it is shown, and a readout that only exists when a JVM flag was passed
    // is exactly the kind of number that is missing when it is wanted.
    private static final int DEBUG_WINDOW = 120;
    private static final double[] debugGpuMillis = new double[DEBUG_WINDOW];
    private static int debugGpuSamples;
    private static int debugGpuHead;
    private static final long[] debugFrameNanos = new long[DEBUG_WINDOW];
    private static int debugFrameSamples;
    private static int debugFrameHead;
    private static long debugPreviousFrameNanos;
    private static final long REPORT_INTERVAL_NANOS = 5_000_000_000L;
    /** 超过这个帧时间就单独出一条热行（最快 0.5 秒一条），不等五秒汇总。 */
    private static final double HOT_FRAME_MILLIS =
            Double.parseDouble(System.getProperty("lavaflow.slowFrameMs", "25"));
    private static long hotFrames;
    private static double hotWorstMillis;
    private static boolean hotFirstSeen;
    private static long lastFrameMillis;
    /**
     * 超过这个间隔的"帧"不是渲染出来的帧，而是停下来过：暂停菜单、切后台、系统卡住。
     *
     * <p>它们必须整个丢掉，而且要把窗口清空。均值是在最近 {@link #WINDOW} 帧上算的，
     * 180 fps 下这 600 帧只有 3.3 秒；一个 30 秒的暂停样本混进去，均值会从 5.6 毫秒变成
     * 55 毫秒，报出来就是 18 fps —— 而且这个错值要在窗口里待满 600 帧才被顶出去。
     * 按一下键弹出暂停菜单、再按回去，就能把后面几秒的读数全部污染。
     */
    private static final long DISCONTINUITY_NANOS = 1_000_000_000L;

    /**
     * 每帧开过的通道序列。只数总量说明不了"多在哪"：HUD 显示与 F1 隐藏差 1.5ms，
     * 而屏障只差 2 条、绑定只差 4 次，都不足以解释 —— 那多半是某条全屏通道被多开了一次。
     * 把整帧的 label 串记下来按出现次数排序，序列本身的差别就是答案。
     */
    private static final StringBuilder framePassSequence = new StringBuilder(256);
    private static final Map<String, Long> passSequences = new ConcurrentHashMap<>();
    private static final Map<String, Long> passSequencesAtReport = new ConcurrentHashMap<>();
    /**
     * 三张按标签累计的诊断表（{@code layoutTransitions}、{@code passSequences}、
     * {@code passGpuMillis}）的统一上界。它们都拿字符串标签当键，标签会随资源包、图集、UI
     * 状态不断出现新值，所以都得上界；三张表用同一个数，是因为它们回答的是同一类问题，
     * 没有理由分三个数值。{@code -Dlavaflow.statsTableLimit=N} 可改，缺省 256。
     *
     * <p>夹在 8～65536：太小会把长尾真的丢掉（那还不如不统计），太大就失去了防增长的意义。
     */

    private static final long[] intervals = new long[WINDOW];
    private static int count;
    private static long previousFrameNanos;
    private static long lastReportNanos;
    /** 本报告窗口实际记录的帧数；与真实经过时间配对算 fps，不受 600 帧滚动窗口跨度影响。 */
    private static long windowFrames;
    /**
     * 五秒窗口内每份通道的聚合：{份数, 绘制总次数, 最大颜色槽数, 顶点总数, 单份最大顶点数}。
     * 顶点数用来对照 Mali 每 render pass 的中间几何池上限（Errata 3781413 默认 180MB）：
     * 只看平均绘制数看不出"某一份地形通道突然提交了几百万顶点"这种尖峰。
     */
    private static final java.util.Map<String, long[]> passCounts = new java.util.LinkedHashMap<>();

    /** 通道结束时记一笔，代替逐条 [pass-seq] 行。 */
    static void passRecorded(String label, int colors, int draws, long vertices) {
        if (!ENABLED) return;
        long v = Math.max(0L, vertices);
        passVerticesRecorded += v;
        long[] slot = passCounts.computeIfAbsent(label, k -> new long[5]);
        slot[0]++;
        slot[1] += draws;
        if (colors > slot[2]) slot[2] = colors;
        slot[3] += v;
        if (v > slot[4]) slot[4] = v;
    }
    private static long passVerticesRecorded;
    static long passVerticesTotal() { return passVerticesRecorded; }
    private static long totalFrames;
    public static long totalFrames() { return totalFrames; }
    private static long descriptorSets;
    private static long descriptorSetsAtReport;
    private static long descriptorHits;
    private static long descriptorHitsAtReport;
    private static long descriptorInvalidations;
    private static long descriptorInvalidationsAtReport;
    private static long barriers;
    private static long imageBarriers;
    private static long bufferBarriers;
    private static long memoryBarriers;
    private static long imageBarriersAtReport;
    private static long bufferBarriersAtReport;
    private static long memoryBarriersAtReport;
    private static long resumes;
    private static long passesBegun;
    private static long resumesAtReport;
    /** 真正续画成功的次数（不结束、不重开）。白名单里那一对合上了，这个数才不为 0。 */
    private static long mergeHits;
    private static long mergeHitsAtReport;
    /** 瞬态内存高水位快照：每帧 prepareSlot 时更新。只增不减的值，看它稳在哪。 */
    private static long tmemMappedBytesAtReport;
    private static long tmemGpuBytesAtReport;
    private static int tmemMappedBlocksAtReport;
    private static int tmemGpuBlocksAtReport;
    private static long passesBegunAtReport;
    /** 按 (旧布局,新布局) 拆图片转换：通道本身不带这项信息时，只看总数分不清是哪条转换在涨。 */
    private static final java.util.Map<String, Long> transitionPairs = new java.util.HashMap<>();
    // 每帧 barrier 变多时，需要知道是哪张纹理、哪种布局对在变多：只数总量只能说明"多了"，
    // 数不到"多在哪"。键是 "纹理标签 from->to"，报告里给增量最大的几条。
    private static final Map<String, Long> layoutTransitions = new ConcurrentHashMap<>();
    private static final Map<String, Long> layoutTransitionsAtReport = new ConcurrentHashMap<>();

    private static long barriersAtReport;
    private static long copyBarriers;
    private static long copyBarriersAtReport;
    /**
     * 每帧的上传笔数与字节数。区块网格上传在驱动基准里是 0.35 ms 一次（比一次绘制贵十倍），
     * 但那只说明单次贵，说明不了一帧里有几次。这两个计数是回答后者的：真机上一帧到底传了多少，
     * 传的是几百字节还是几兆。没有它，"优化上传路径"就是朝着一个不知道有多大的东西使劲。
     */
    private static long uploadCalls;
    private static long uploadBytes;
    private static long uploadCallsAtReport;
    private static long uploadBytesAtReport;
    private static long indirectNative;
    private static long indirectExpanded;
    /** 上传侧记账：调用次数、字节数、主机侧耗时（进入世界那一阵的卡顿要先分清是不是这里）。 */
    /** 管线创建记账：次数与主机耗时。进世界那几帧的秒级卡顿多半在这里。 */
    /** map() 次数：区块网格上传走这条，进世界时每帧可能上千次。 */
    /** 上传路径的形状：这些缓冲到底带不带 MAP 标志、能不能映射、是不是在通道内写的。 */
    private static long uploadsMapWrite;
    private static long uploadsHostVisible;
    private static long uploadsOutsidePass;
    private static long uploadsMinBytes = Long.MAX_VALUE;
    private static long uploadsMaxBytes;
    private static long uploadsMapWriteAtReport;
    private static long uploadsHostVisibleAtReport;
    private static long uploadsOutsidePassAtReport;

    /** 走 directWrites 直接写常驻映射的次数（与 copy= 此消彼长，用来判断这条路有没有真的生效）。 */
    private static long directWrites;
    private static long directWritesAtReport;
    private static long mapCalls;
    private static long mapCallsAtReport;

    private static long pipelinesCreated;
    private static long pipelineNanos;
    private static long pipelinesCreatedAtReport;
    private static long pipelineNanosAtReport;

    private static long indirectSplit;
    private static long indirectSkipped;
    private static long indirectNativeAtReport;
    private static long indirectExpandedAtReport;
    private static long indirectSplitAtReport;
    private static long indirectSkippedAtReport;
    /** multiDrawIndexed 的交错记录被逐条降级成普通绘制/跳过的次数，与 indirect 统计分开。 */
    private static long multiDrawEmulated;
    private static long multiDrawSkipped;
    private static long multiDrawEmulatedAtReport;
    private static long multiDrawSkippedAtReport;
    private static long submits;
    private static long submitsAtReport;
    private static long framesAtReport;
    // Who is churning: the descriptor cache invalidation counter says how often a retirement hit the cache,
    // these say what was retired. They exist because a run showed ~21 retirements per frame at the main
    // menu, which is far too many to guess at.
    private static long retiredBuffers;
    private static long retiredViews;
    private static long retiredSamplers;
    private static long retiredTextures;
    private static long retiredTexturesAtReport;
    private static long retiredBuffersAtReport;
    private static long retiredViewsAtReport;
    private static long retiredSamplersAtReport;
    private static final Map<String, Integer> retiredViewLabels = new HashMap<>();
    private static long pipelineBinds;
    private static long pipelineBindsAtReport;
    private static long pipelineRebinds;
    private static long pipelineRebindsAtReport;
    private static long pipelineBindsRecorded;
    private static long pipelineBindsRecordedAtReport;
    private static long uniformChanges;
    private static long uniformChangesAtReport;
    private static long vertexBufferBinds;
    private static long vertexBufferBindsAtReport;
    private static long vertexBufferBindCalls;
    private static long vertexBufferBindCallsAtReport;
    private static long vertexBufferBindRepeats;
    private static long vertexBufferBindRepeatsAtReport;
    private static long indexBufferBinds;
    private static long indexBufferBindsAtReport;
    private static long indexBufferBindCalls;
    private static long indexBufferBindCallsAtReport;
    private static long indexBufferBindRepeats;
    private static long indexBufferBindRepeatsAtReport;
    private static long passSplits;
    private static long passSplitsAtReport;
    /** 其中由 -Dlavaflow.maxPassVertices=N 的几何预算触发的拆通道次数。 */
    private static long passGeometrySplits;
    private static long passGeometrySplitsAtReport;
    // GPU execution time, sampled by the encoder's timestamp queries. Reported as an average over the same
    // window as everything else, and only when the device can actually time work — gpuFramesAtReport is what
    // tells a window with no samples from a frame whose GPU time was zero.
    private static long gpuFrames;
    private static double gpuMillis;
    private static long gpuFramesAtReport;
    private static double gpuMillisAtReport;
    // Per-pass GPU time, keyed by the label the frontend gave the pass. Totals are lifetime; the report
    // subtracts the baseline taken at its previous run, so one line describes one window the same way every
    // other counter here does — and the lifetime totals stay readable by tests between reports.
    private static final Map<String, double[]> passGpuMillis = new HashMap<>();

    private static final Map<String, double[]> passGpuMillisAtReport = new HashMap<>();
    private static long timedPasses;
    private static long timedPassesAtReport;
    // Sum of all pass durations in one frame, in milliseconds. gpu_ms minus this is the share that sits
    // outside any render pass — the present blit and the pre-pass transitions — which is the number to
    // read before deciding whether the blit is worth attacking.
    private static double passGpuFrameMillis;
    private static double passGpuFrameMillisAtReport;
    private static long descriptorPushes;
    private static long descriptorPushesAtReport;

    /** Counts one descriptor set allocated because no cached set matched. */
    public static void descriptorSetAllocated() {
        if (!ENABLED) return;
        descriptorSets++;
    }

    /** Counts one descriptor set reused from the cache. */
    public static void descriptorSetReused() {
        if (!ENABLED) return;
        descriptorHits++;
    }

    /**
     * Counts one resource retirement: the cached sets and buffer views that referenced a destroyed
     * resource. It is per resource, not per cache wipe — the cache retires only the entries that
     * reference the handle, so a frame that destroys twenty short-lived resources shows twenty here.
     */
    public static void descriptorCacheInvalidated() {
        if (!ENABLED) return;
        descriptorInvalidations++;
    }

    /** 记录一次布局转换：纹理标签 + 从哪种布局到哪种布局。只在 frameStats 打开时记账。 */
    public static void layoutTransition(LavaFlowGpuTexture texture, int from, int to) {
        if (!ENABLED) return;
        layoutTransitions.merge(texture.label() + " " + layoutName(from) + "->" + layoutName(to), 1L, Long::sum);
    }

    /** 与 {@link #layoutTransition} 配对：排队期反向抵消、屏障没发出去时把刚记的那一次扣回来。 */
    public static void layoutTransitionCanceled(LavaFlowGpuTexture texture, int from, int to) {
        if (!ENABLED) return;
        layoutTransitions.computeIfPresent(texture.label() + " " + layoutName(from) + "->" + layoutName(to),
                (key, value) -> value <= 1L ? null : value - 1L);
    }

    private static String layoutName(int layout) {
        return switch (layout) {
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED -> "UNDEFINED";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL -> "GENERAL";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> "COLOR";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL -> "DEPTH_STENCIL";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> "SAMPLED";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> "XFER_SRC";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> "XFER_DST";
            case 1000001002 -> "PRESENT";
            default -> "0x" + Integer.toHexString(layout);
        };
    }

    /** Counts one image layout barrier recorded into the command stream. */
    public static void barrierRecorded() {
        if (!ENABLED) return;
        barriers++;
    }

    /** 图片布局转换的屏障；与 buffer 写屏障分开计，因为两者的代价来自不同机制。 */
    public static void imageBarrierRecorded() {
        if (!ENABLED) return;
        imageBarriers++;
    }

    /** 缓冲屏障（拷贝前、以及通道外的一次性写屏障）。 */
    public static void bufferBarrierRecorded() {
        if (!ENABLED) return;
        bufferBarriers++;
    }

    /** 只带内存屏障的全局改写屏障。 */
    public static void memoryBarrierRecorded() {
        if (!ENABLED) return;
        memoryBarriers++;
    }

    public static void transitionPair(int from, int to) {
        if (!ENABLED) return;
        transitionPairs.merge(layoutShort(from) + "->" + layoutShort(to), 1L, Long::sum);
    }

    private static String layoutShort(int layout) {
        return switch (layout) {
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED -> "UNDEF";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL -> "GEN";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> "COL";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL -> "DEP";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL -> "DSR";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> "SR";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> "TSRC";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> "TDST";
            case org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_PREINITIALIZED -> "PRE";
            default -> "L" + layout;
        };
    }

    /** 打开一份通道；{@code resume} 表示接着上一份通道已画的内容继续（loadOp=LOAD）。 */
    /** 记录当前槽的瞬态内存高水位（字节与块数），随 sync 行输出。 */
    public static void transientUsage(long mappedBytes, long gpuBytes, int mappedBlocks, int gpuBlocks) {
        if (!ENABLED) return;
        tmemMappedBytesAtReport = mappedBytes;
        tmemGpuBytesAtReport = gpuBytes;
        tmemMappedBlocksAtReport = mappedBlocks;
        tmemGpuBlocksAtReport = gpuBlocks;
    }

    public static void mergeTaken() {
        if (!ENABLED) return;
        mergeHits++;
    }

    public static void passBegun(boolean resume) {
        if (!ENABLED) return;
        passesBegun++;
        if (resume) resumes++;
    }

    /** Counts one wide memory barrier emitted after buffer copies. */

    /**
     * Indirect draws ({@code drawIndexedIndirect} / {@code drawIndirect}, not interleaved
     * {@code multiDrawIndexed}) issued as one native command. Which of the four indirect counters moves
     * says where a batch went: native (multiDrawIndirect), expanded (read on the CPU and recorded as
     * plain draws), split (one indirect command per draw, because the parameters could not be read),
     * skipped (a command that draws nothing). The units are draw commands.
     */
    public static void indirectNative(int commands) {
        if (!ENABLED) return;
        indirectNative += commands;
    }

    /** Indirect draws expanded on the CPU into plain draws. See {@link #indirectNative(int)}. */
    public static void indirectExpanded(int commands) {
        if (!ENABLED) return;
        indirectExpanded += commands;
    }

    /**
     * 记一笔上传：主机往 VkBuffer/VkImage 里送数据的调用次数、字节数，以及这笔调用在主机侧花了多久。
     *
     * <p>进世界头几秒单帧能到 3.5 秒，那时 {@code gpu} 只有 31ms —— 说明等的不是显卡。要分清"这是
     * Minecraft 自己在建区块"还是"我们的上传路径把主线程拖住了"，只能把这段单独量出来。
     */
    private static final System.Logger PIPE_LOG = System.getLogger("LavaFlow");
    private static final long SLOW_PIPELINE_NANOS = 50_000_000L; // 50ms

    /**
     * 记一条管线创建的耗时。
     *
     * <p>超过 50ms 的单条会立刻打一行（带名字）：进世界那几秒的卡顿如果真是着色器编译，这一行就是
     * 直接证据——聚合统计在启动期会被基线吞掉，逐条打白名单式的慢项反而可靠。
     */
    public static void mapRecorded() { mapCalls++; }

    /** 记一笔 writeToBuffer 的形状（是否 MAP_WRITE、能否映射、是否在通道外）。 */
    public static void uploadShape(boolean mapWrite, boolean hostVisible, boolean outsidePass, long bytes) {
        if (mapWrite) uploadsMapWrite++;
        if (hostVisible) uploadsHostVisible++;
        if (outsidePass) uploadsOutsidePass++;
        if (bytes < uploadsMinBytes) uploadsMinBytes = bytes;
        if (bytes > uploadsMaxBytes) uploadsMaxBytes = bytes;
    }

    /** 一笔上传跳过了设备拷贝，直接写进常驻映射。 */
    public static void directWriteRecorded() { directWrites++; }

    public static void pipelineCreated(String name, long nanos) {
        pipelinesCreated++;
        pipelineNanos += nanos;
        if (nanos >= SLOW_PIPELINE_NANOS) {
            PIPE_LOG.log(System.Logger.Level.INFO,
                    String.format("[pipe] %s 编译耗时 %.0fms", name, nanos / 1e6));
        }
    }

    /** Indirect draws issued as one indirect command each. See {@link #indirectNative(int)}. */
    public static void indirectSplit(int commands) {
        if (!ENABLED) return;
        indirectSplit += commands;
    }

    /** Indirect commands dropped because they draw nothing. See {@link #indirectNative(int)}. */
    public static void indirectSkipped(int commands) {
        if (!ENABLED) return;
        indirectSkipped += commands;
    }

    /**
     * Interleaved {@code multiDrawIndexed} records issued as individual plain draws because the device
     * lacks native multi-draw and packing did not apply. Kept separate from indirect counters: these
     * callers passed CPU records, not an indirect parameter buffer.
     */
    public static void multiDrawEmulated(int records) {
        if (!ENABLED) return;
        multiDrawEmulated += records;
    }

    /** Interleaved {@code multiDrawIndexed} records dropped because they draw nothing. */
    public static void multiDrawSkipped(int records) {
        if (!ENABLED) return;
        multiDrawSkipped += records;
    }

    /** 记一笔主机到设备的缓冲上传：{@code writeToBuffer} 的实际字节数。 */
    public static void bufferUploaded(long bytes) {
        if (bytes <= 0) return;
        uploadCalls++;
        uploadBytes += bytes;
    }

    public static void copyBarrierRecorded() {
        if (!ENABLED) return;
        copyBarriers++;
    }

    /** Counts one queue submission. */
    public static void workSubmitted() {
        if (!ENABLED) return;
        submits++;
    }

    /**
     * Counts one pipeline bind, and whether it repeated the pipeline that was already bound.
     *
     * <p>Whether Minecraft re-binds a pipeline per draw decides whether eliding a repeat is worth the
     * trouble: re-binding the same pipeline re-records vkCmdBindPipeline and re-marks the descriptors
     * dirty, but a bind that is not repeated makes eliding it pointless. Reported as a ratio so the answer
     * comes from the game rather than from a guess.
     */
    public static void pipelineBind(boolean repeated) {
        if (!ENABLED) return;
        pipelineBinds++;
        if (repeated) pipelineRebinds++;
    }

    /** Counts one {@code vkCmdBindPipeline} actually recorded into a command buffer. */
    public static void pipelineBindRecorded() {
        if (!ENABLED) return;
        pipelineBindsRecorded++;
    }

    /**
     * Counts one {@code setUniform} call that really changed a slot's value, i.e. one that marked the
     * descriptors dirty.
     *
     * <p>Together with {@link #pipelineBindRecorded()} this says where the descriptor pushes come from.
     * A device run had pushes_per_frame equal to binds_per_frame line for line: the pipeline repeats
     * were being elided, so either the uniform values genuinely change per draw (a per-draw buffer
     * offset, which has to be re-pushed) or something else is doing the dirtying. Which one it is is
     * not guessable from the outside, so the report carries both.
     */
    public static void uniformChanged() {
        if (!ENABLED) return;
        uniformChanges++;
    }

    /**
     * Counts one {@code vkCmdBindVertexBuffers} actually recorded into a command buffer.
     *
     * <p>The sibling of {@link #pipelineBindRecorded()}, and the answer to the same kind of question: the
     * frontend asks for vertex buffers through {@code setVertexBuffer}, and a request that the backend
     * correctly declines to record (the frontend's null slice means "leave this binding alone") must not
     * show up here. A device log where this tracks the request rate one to one would mean the decline is
     * gone — which is how the Mali crash below got in.
     */
    /**
     * One request from the frontend to put a buffer in a vertex slot, whether or not it is recorded.
     *
     * <p>Counted separately from {@link #vertexBufferBindRecorded()} for the same reason pipeline binds are:
     * the requests describe what the frontend does, and a request for the binding that is already in place is
     * a repeat worth seeing. Only the recorded count is allowed to fall.
     */
    public static void vertexBufferBindCalled(boolean repeated) {
        if (!ENABLED) return;
        vertexBufferBindCalls++;
        if (repeated) vertexBufferBindRepeats++;
    }

    public static void vertexBufferBindRecorded() {
        if (!ENABLED) return;
        vertexBufferBinds++;
    }

    /** Same bargain as {@link #vertexBufferBindCalled}: requests count, repeated ones separately. */
    public static void indexBufferBindCalled(boolean repeated) {
        if (!ENABLED) return;
        indexBufferBindCalls++;
        if (repeated) indexBufferBindRepeats++;
    }

    public static void indexBufferBindRecorded() {
        if (!ENABLED) return;
        indexBufferBinds++;
    }

    /**
     * Counts one render-pass split forced by a sampled-texture transition: the pass is ended, the textures
     * are transitioned, and the pass is begun again. On a tiled GPU an end/begin pair is a tile flush and
     * reload on top of the barrier, which makes it the most expensive per-frame command the backend can
     * record for a handful of draws — and it was invisible until it had a counter.
     */
    public static void passSplit() {
        if (!ENABLED) return;
        passSplits++;
    }

    /** 其中由单通道顶点预算（lavaflow.maxPassVertices）触发的拆通道次数。 */
    public static void passGeometrySplit() {
        if (!ENABLED) return;
        passGeometrySplits++;
    }

    /**
     * Records one finished frame's GPU execution time in milliseconds, as measured by the encoder's
     * timestamp queries.
     *
     * <p>This is the number that says whether any of the per-frame counters around it are worth chasing. The
     * others count commands the CPU records, and a frame can be limited by either side — so without it,
     * "this change removed N commands per frame" is a claim about the CPU half of a frame whose length the
     * GPU sets, and a report can be all green while nothing gets faster.
     */
    public static void gpuFrameCompleted(double millis) {
        synchronized (LavaFlowFrameStats.class) {
            debugGpuMillis[debugGpuHead] = millis;
            debugGpuHead = (debugGpuHead + 1) % DEBUG_WINDOW;
            if (debugGpuSamples < DEBUG_WINDOW) debugGpuSamples++;
        }
        if (!ENABLED) return;
        gpuFrames++;
        gpuMillis += millis;
    }

    /**
     * The line LavaFlow contributes to the F3 overlay: the GPU time it measured for a finished frame, and what
     * share of the frame that is. Null until a frame has been timed, so the entry adds nothing before then.
     *
     * <p>Minecraft's own GPU readout answers the same question from a timer query the frontend polls itself,
     * and on Mali that number has been arriving negative — which makes it useless for the one decision it
     * exists to inform. This is the same question answered from the timestamps LavaFlow writes around its own
     * submissions and reads back once the slot's fence has signalled. The share is the number to read: near
     * 100% means the GPU is what is holding the frame up, and no amount of command recording saved on the CPU
     * side will show up in the frame rate.
     */
    public static String debugLine() {
        double gpuMillis;
        double frameMillis;
        synchronized (LavaFlowFrameStats.class) {
            if (debugGpuSamples == 0) return null;
            double gpuSum = 0;
            for (int i = 0; i < debugGpuSamples; i++) gpuSum += debugGpuMillis[i];
            double frameSum = 0;
            for (int i = 0; i < debugFrameSamples; i++) frameSum += debugFrameNanos[i];
            gpuMillis = gpuSum / debugGpuSamples;
            frameMillis = debugFrameSamples == 0 ? 0 : frameSum / debugFrameSamples / 1_000_000.0;
        }
        if (frameMillis <= 0) return String.format("GPU (LavaFlow): %.2f ms", gpuMillis);
        return String.format("GPU (LavaFlow): %.2f ms, %.0f%% of a %.2f ms frame",
                gpuMillis, 100.0 * gpuMillis / frameMillis, frameMillis);
    }

    /**
     * Records one finished pass's GPU time in milliseconds under the label the frontend gave it.
     *
     * <p>This is the per-pass breakdown behind {@code gpu_ms}: that number says how much of the frame the
     * GPU took, this one says which pass took it. It only ever has values when the encoder's per-pass
     * timestamp queries are on (see {@code lavaflow.passGpuTiming}).
     */
    public static void passGpuCompleted(String label, double millis) {
        if (!ENABLED) return;
        // 与 passSequences 同样封顶：标签表只统计本窗口出现过的通道，未封顶时会随资源包/图集
        // 变动一直攒（键是通道标签字符串，永不清空）。满表时丢一半、留样本数最多的那半——
        // 整表清空会把这一窗口还在用的通道一并丢掉，报告里就只剩一行空表。
        if (passGpuMillis.size() >= TABLE_LIMIT && !passGpuMillis.containsKey(label)) {
            keepLargestHalf(passGpuMillis, slot -> slot[1]);
            passGpuMillisAtReport.keySet().retainAll(passGpuMillis.keySet());
        }
        double[] total = passGpuMillis.computeIfAbsent(label, key -> new double[2]);
        total[0] += millis;
        total[1] += 1;
        timedPasses++;
    }

    /** Records the sum of all pass durations of one finished frame, in milliseconds. */
    public static void passGpuFrameCompleted(double millis) {
        if (!ENABLED) return;
        passGpuFrameMillis += millis;
    }

    /** Number of pass samples recorded so far; 0 when per-pass timing is off or nothing has finished. */
    static long timedPassSamples() { return timedPasses; }

    /** Lifetime sum of per-frame pass durations in milliseconds; 0 when pass timing is off. */
    static double passGpuFrameTotal() { return passGpuFrameMillis; }

    /** Average GPU time in milliseconds for one pass label over the whole run, or 0 when never sampled. */
    static double passGpuMillis(String label) {
        double[] total = passGpuMillis.get(label);
        return total == null || total[1] == 0 ? 0 : total[0] / total[1];
    }

    /** Counts one descriptor write push, whether through push descriptors or a cached set. */
    public static void descriptorPushed() {
        if (!ENABLED) return;
        descriptorPushes++;
    }

    /** Counts one retired GPU buffer. */
    public static void bufferRetired() {
        if (!ENABLED) return;
        retiredBuffers++;
    }

    /**
     * Counts one retired texture view under {@code identity}, the name of the texture it viewed.
     *
     * <p>The identity is required and must say something even when the texture has no label — see
     * {@code LavaFlowGpuTexture.identity()}. It used to be dropped when null, which quietly turned the
     * whole tally empty in the one situation it exists for: a device run retired ~21 views per frame
     * while this reported nothing, because every one of those textures had no label.
     */
    public static void viewRetired(String identity) {
        if (!ENABLED) return;
        retiredViews++;
        retiredViewLabels.merge(identity, 1, Integer::sum);
    }

    /**
     * Retired views so far. The report diffs this same field; a test reads it to assert that a path
     * expected to reuse its views retires none. Only meaningful while {@link #enabled()}.
     */
    static long retiredViewTotal() { return retiredViews; }
    static long pipelineBindsTotal() { return pipelineBinds; }
    static long pipelineRebindsTotal() { return pipelineRebinds; }
    static long pipelineBindsRecordedTotal() { return pipelineBindsRecorded; }
    static long uniformChangesTotal() { return uniformChanges; }
    static long vertexBufferBindsTotal() { return vertexBufferBinds; }

    static long vertexBufferBindCallsTotal() { return vertexBufferBindCalls; }

    static long vertexBufferBindRepeatsTotal() { return vertexBufferBindRepeats; }

    static long indexBufferBindsTotal() { return indexBufferBinds; }

    static long indexBufferBindCallsTotal() { return indexBufferBindCalls; }

    static long indexBufferBindRepeatsTotal() { return indexBufferBindRepeats; }
    static long passSplitsTotal() { return passSplits; }
    static long passGeometrySplitsTotal() { return passGeometrySplits; }
    static long gpuFramesTotal() { return gpuFrames; }
    static double gpuMillisTotal() { return gpuMillis; }
    static long descriptorPushesTotal() { return descriptorPushes; }
    static long indirectNativeTotal() { return indirectNative; }
    static long indirectExpandedTotal() { return indirectExpanded; }
    static long indirectSplitTotal() { return indirectSplit; }
    static long indirectSkippedTotal() { return indirectSkipped; }
    static long multiDrawEmulatedTotal() { return multiDrawEmulated; }
    static long multiDrawSkippedTotal() { return multiDrawSkipped; }

    /** Counts one retired texture, so texture churn can be told apart from view-only churn. */
    public static void textureRetired() {
        if (!ENABLED) return;
        retiredTextures++;
    }

    /**
     * Whether the churn counters are collecting. Also what makes object names worth resolving: the
     * frontend asks the backend this before unwrapping a texture's label supplier (see
     * {@code LavaFlowDevice.isDebuggingEnabled()}), and those names are read only by this report.
     */
    public static boolean enabled() { return ENABLED; }


    /** Counts one retired sampler. */
    public static void samplerRetired() {
        if (!ENABLED) return;
        retiredSamplers++;
    }

    /**
     * The busiest texture labels among the view retirements since the last report, most retired first,
     * with the number of distinct labels when that exceeds the number shown.
     *
     * <p>The distinct count matters because the interesting distributions here are flat: a device run
     * retiring ~3200 views while reloading resources showed the top three as
     * {@code minecraft:missingno=12, minecraft:item/cave_spider_spawn_egg=1,
     * minecraft:block/sniffer_egg_very_cracked_bottom=1} -- 14 of 3200 named, because every texture
     * resource is retired exactly once. "2589 distinct" says one-per-resource at a glance; a top-three
     * of counts cannot.
     */
    private static String topRetiredViewLabels() {
        int distinct = retiredViewLabels.size();
        if (retiredViewLabels.isEmpty()) return "-";
        List<Map.Entry<String, Integer>> top = new ArrayList<>(retiredViewLabels.entrySet());
        top.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(3, top.size()); i++) {
            if (i > 0) out.append(", ");
            out.append(top.get(i).getKey()).append('=').append(top.get(i).getValue());
        }
        int shown = Math.min(3, top.size());
        if (distinct > shown) out.append(" (distinct=").append(distinct).append(')');
        retiredViewLabels.clear();
        return out.toString();
    }

    private LavaFlowFrameStats() {}

    /** 帧统计开着时才值得拼通道序列；关着时调用点是零成本。 */
    public static boolean tracingPasses() { return ENABLED; }

    /** 一个渲染通道开始了，记进本帧序列。只在渲染线程调用。 */
    public static void notePass(String label) {
        if (!ENABLED) return;
        if (framePassSequence.length() > 0) framePassSequence.append('>');
        framePassSequence.append(label);
    }

    /** Records one rendered frame. */
    public static void framePresented() {
        long now = System.nanoTime();
        synchronized (LavaFlowFrameStats.class) {
            if (debugPreviousFrameNanos != 0) {
                debugFrameNanos[debugFrameHead] = now - debugPreviousFrameNanos;
                debugFrameHead = (debugFrameHead + 1) % DEBUG_WINDOW;
                if (debugFrameSamples < DEBUG_WINDOW) debugFrameSamples++;
            }
            debugPreviousFrameNanos = now;
        }
        if (ENABLED) record();
    }

    private static synchronized void record() {
        // 上一帧的通道序列归档。放在计时之前：它记的是刚画完的那一帧。
        if (framePassSequence.length() > 0) {
            String seq = framePassSequence.toString();
            if (seq.length() > 512) seq = seq.substring(0, 512) + "…";
            // 序列的种类理论上有限，但 UI 开关、动态通道顺序能让组合慢慢变多。给个上限，
            // 满表时丢一半、留次数最多的那半：只拒收新键会让表永久停在旧组合上，
            // 后来真正在跑的新序列反而永远进不来。
            if (passSequences.size() >= TABLE_LIMIT && !passSequences.containsKey(seq)) {
                keepLargestHalf(passSequences, Long::doubleValue);
                passSequencesAtReport.keySet().retainAll(passSequences.keySet());
            }
            passSequences.merge(seq, 1L, Long::sum);
            framePassSequence.setLength(0);
        }
        long now = System.nanoTime();
        if (previousFrameNanos != 0) {
            long interval = now - previousFrameNanos;
            lastFrameMillis = interval;
            if (interval >= DISCONTINUITY_NANOS) {
                // 不是一帧：中间停过（暂停、切后台、系统卡顿）。丢掉这个样本，并且整窗清空，
                // 否则这一个样本会在接下来 WINDOW 帧里一直拖着均值。
                count = 0;
                windowFrames = 0;
                lastReportNanos = now;
            } else {
                if (count < WINDOW) {
                    intervals[count++] = interval;
                } else {
                    intervals[(int) (totalFrames % WINDOW)] = interval;
                }
                totalFrames++;
                windowFrames++;
            }
        }
        previousFrameNanos = now;
        if (lastReportNanos == 0) lastReportNanos = now;
        if (now - lastReportNanos >= REPORT_INTERVAL_NANOS && count > 1) {
            report(now - lastReportNanos);
            lastReportNanos = now;
        }
        // 慢帧不再每 0.5 秒单独刷一行：记进本窗口，由 report() 汇总成一条。启动与资源上传
        // 那几个几千毫秒的帧很有用，但每隔半秒打一次"这一帧 28ms"只会把汇总埋掉。
        double frameMillis = lastFrameMillis / 1_000_000.0;
        if (frameMillis >= HOT_FRAME_MILLIS) {
            hotFrames++;
            if (frameMillis > hotWorstMillis) hotWorstMillis = frameMillis;
            if (!hotFirstSeen) {
                hotFirstSeen = true;
                LavaFlowLog.info("hot", String.format(
                        "首次慢帧 %.1fms（阈值 %.1fms），之后按五秒窗口汇总，不再逐帧刷",
                        frameMillis, HOT_FRAME_MILLIS));
            }
        }
    }

    /**
     * 窗口真实帧率：窗口内呈现的帧数除以实际经过的秒数。以前的 fps= 是 1000/p50，
     * 拿 600 帧滚动窗口的中位帧时间冒充帧率，加载期一卡顿就报出远高于实际呈现帧数的值。
     */
    static double framesPerSecond(long frames, long elapsedNanos) {
        if (elapsedNanos <= 0) return 0;
        return frames * 1_000_000_000.0 / elapsedNanos;
    }

    /** Frame-timing percentiles for the current report window, in milliseconds. */
    private static double[] computeFrameTiming(long[] sorted) {
        double medianMillis = sorted[sorted.length / 2] / 1_000_000.0;
        double p99Millis = sorted[Math.min(sorted.length - 1, (int) (sorted.length * 0.99))] / 1_000_000.0;
        double minMillis = sorted[0] / 1_000_000.0;
        long total = 0;
        for (long interval : sorted) total += interval;
        double meanMillis = total / (double) sorted.length / 1_000_000.0;
        return new double[] { medianMillis, meanMillis, p99Millis, minMillis };
    }

    /** Snapshots every counter into its *AtReport companion so the next report diffs from here. */
    private static void updateReportBaselines() {
        framesAtReport = totalFrames;
        descriptorSetsAtReport = descriptorSets;
        descriptorHitsAtReport = descriptorHits;
        descriptorInvalidationsAtReport = descriptorInvalidations;
        barriersAtReport = barriers;
        // 键是 "纹理标签 旧->新"，长局里纹理标签会不断出现新值，这张表必须封顶。
        // 满表时丢一半、留次数最多的那半（整表清空会让当窗口的增量全丢）；
        // 顺序很重要：先收缩再取基线，否则被丢掉的键在基线里留着，下一窗口会算出负增量。
        if (layoutTransitions.size() > TABLE_LIMIT) {
            keepLargestHalf(layoutTransitions, Long::doubleValue);
        }
        layoutTransitionsAtReport.clear();
        layoutTransitionsAtReport.putAll(layoutTransitions);
        copyBarriersAtReport = copyBarriers;
        imageBarriersAtReport = imageBarriers;
        bufferBarriersAtReport = bufferBarriers;
        memoryBarriersAtReport = memoryBarriers;
        resumesAtReport = resumes;
        mergeHitsAtReport = mergeHits;
        passesBegunAtReport = passesBegun;
        uploadCallsAtReport = uploadCalls;
        uploadBytesAtReport = uploadBytes;
        indirectNativeAtReport = indirectNative;
        indirectExpandedAtReport = indirectExpanded;
        mapCallsAtReport = mapCalls;
        pipelinesCreatedAtReport = pipelinesCreated;
        pipelineNanosAtReport = pipelineNanos;
        indirectSplitAtReport = indirectSplit;
        indirectSkippedAtReport = indirectSkipped;
        multiDrawEmulatedAtReport = multiDrawEmulated;
        multiDrawSkippedAtReport = multiDrawSkipped;
        submitsAtReport = submits;
        retiredBuffersAtReport = retiredBuffers;
        retiredViewsAtReport = retiredViews;
        retiredSamplersAtReport = retiredSamplers;
        retiredTexturesAtReport = retiredTextures;
        pipelineBindsAtReport = pipelineBinds;
        pipelineRebindsAtReport = pipelineRebinds;
        pipelineBindsRecordedAtReport = pipelineBindsRecorded;
        uniformChangesAtReport = uniformChanges;
        vertexBufferBindsAtReport = vertexBufferBinds;
        vertexBufferBindCallsAtReport = vertexBufferBindCalls;
        vertexBufferBindRepeatsAtReport = vertexBufferBindRepeats;
        indexBufferBindsAtReport = indexBufferBinds;
        indexBufferBindCallsAtReport = indexBufferBindCalls;
        indexBufferBindRepeatsAtReport = indexBufferBindRepeats;
        passSplitsAtReport = passSplits;
        passGeometrySplitsAtReport = passGeometrySplits;
        gpuFramesAtReport = gpuFrames;
        gpuMillisAtReport = gpuMillis;
        descriptorPushesAtReport = descriptorPushes;
    }

    private static void report(long elapsedNanos) {
        long[] sorted = Arrays.copyOf(intervals, count);
        Arrays.sort(sorted);
        double[] timing = computeFrameTiming(sorted);
        double medianMillis = timing[0];
        double meanMillis = timing[1];
        double p99Millis = timing[2];
        double minMillis = timing[3];
        // Every value is pre-formatted: the logger applies locale formatting to raw numbers, which
        // would put digit-group separators in the output.
        long framesSince = totalFrames - framesAtReport;
        long framesInWindow = windowFrames;
        windowFrames = 0;
        double elapsedSeconds = elapsedNanos / 1e9;
        double fps = framesPerSecond(framesInWindow, elapsedNanos);
        // 必须在 updateReportBaselines() 之前算：那一步会把基线推到现在，之后再减就恒等于 0。
        double imagePerFrame = framesSince == 0 ? 0
                : (imageBarriers - imageBarriersAtReport) / (double) framesSince;
        double bufferPerFrame = framesSince == 0 ? 0
                : (bufferBarriers - bufferBarriersAtReport) / (double) framesSince;
        double memoryPerFrame = framesSince == 0 ? 0
                : (memoryBarriers - memoryBarriersAtReport) / (double) framesSince;
        double resumePerFrame = framesSince == 0 ? 0
                : (resumes - resumesAtReport) / (double) framesSince;
        double passesPerFrameDiag = framesSince == 0 ? 0
                : (passesBegun - passesBegunAtReport) / (double) framesSince;
        long setsSince = descriptorSets - descriptorSetsAtReport;
        long hitsSince = descriptorHits - descriptorHitsAtReport;
        long invalidationsSince = descriptorInvalidations - descriptorInvalidationsAtReport;
        double setsPerFrame = framesSince == 0 ? 0 : setsSince / (double) framesSince;
        double hitRate = setsSince + hitsSince == 0 ? 0 : hitsSince / (double) (setsSince + hitsSince);
        double invalidationsPerFrame = framesSince == 0 ? 0 : invalidationsSince / (double) framesSince;
        double mergePerFrame = framesSince == 0 ? 0 : (mergeHits - mergeHitsAtReport) / (double) framesSince;
        double barriersPerFrame = framesSince == 0 ? 0 : (barriers - barriersAtReport) / (double) framesSince;
        double copyBarriersPerFrame = framesSince == 0 ? 0 : (copyBarriers - copyBarriersAtReport) / (double) framesSince;
        double uploadsPerFrame = framesSince == 0 ? 0 : (uploadCalls - uploadCallsAtReport) / (double) framesSince;
        double uploadKbPerFrame = framesSince == 0 ? 0
                : (uploadBytes - uploadBytesAtReport) / 1024.0 / (double) framesSince;
        double indirectNativePerFrame = framesSince == 0 ? 0 : (indirectNative - indirectNativeAtReport) / (double) framesSince;
        double indirectExpandedPerFrame = framesSince == 0 ? 0 : (indirectExpanded - indirectExpandedAtReport) / (double) framesSince;
        double indirectSplitPerFrame = framesSince == 0 ? 0 : (indirectSplit - indirectSplitAtReport) / (double) framesSince;
        double indirectSkippedPerFrame = framesSince == 0 ? 0 : (indirectSkipped - indirectSkippedAtReport) / (double) framesSince;
        double multiDrawEmulatedPerFrame = framesSince == 0 ? 0 : (multiDrawEmulated - multiDrawEmulatedAtReport) / (double) framesSince;
        double multiDrawSkippedPerFrame = framesSince == 0 ? 0 : (multiDrawSkipped - multiDrawSkippedAtReport) / (double) framesSince;
        double submitsPerFrame = framesSince == 0 ? 0 : (submits - submitsAtReport) / (double) framesSince;
        long bindsSince = pipelineBinds - pipelineBindsAtReport;
        long rebindsSince = pipelineRebinds - pipelineRebindsAtReport;
        double bindsPerFrame = framesSince == 0 ? 0 : bindsSince / (double) framesSince;
        double rebindRatio = bindsSince == 0 ? 0 : rebindsSince / (double) bindsSince;
        double pushesPerFrame = framesSince == 0 ? 0 : (descriptorPushes - descriptorPushesAtReport) / (double) framesSince;
        double bindRecordsPerFrame = framesSince == 0 ? 0
                : (pipelineBindsRecorded - pipelineBindsRecordedAtReport) / (double) framesSince;
        double uniformChangesPerFrame = framesSince == 0 ? 0
                : (uniformChanges - uniformChangesAtReport) / (double) framesSince;
        double vertexBindsPerFrame = framesSince == 0 ? 0
                : (vertexBufferBinds - vertexBufferBindsAtReport) / (double) framesSince;
        double vertexBindCallsPerFrame = framesSince == 0 ? 0
                : (vertexBufferBindCalls - vertexBufferBindCallsAtReport) / (double) framesSince;
        double vertexRebindRatio = vertexBufferBindCalls == vertexBufferBindCallsAtReport ? 0
                : (vertexBufferBindRepeats - vertexBufferBindRepeatsAtReport)
                        / (double) (vertexBufferBindCalls - vertexBufferBindCallsAtReport);
        double indexBindsPerFrame = framesSince == 0 ? 0
                : (indexBufferBinds - indexBufferBindsAtReport) / (double) framesSince;
        double indexBindCallsPerFrame = framesSince == 0 ? 0
                : (indexBufferBindCalls - indexBufferBindCallsAtReport) / (double) framesSince;
        double indexRebindRatio = indexBufferBindCalls == indexBufferBindCallsAtReport ? 0
                : (indexBufferBindRepeats - indexBufferBindRepeatsAtReport)
                        / (double) (indexBufferBindCalls - indexBufferBindCallsAtReport);
        double passSplitsPerFrame = framesSince == 0 ? 0
                : (passSplits - passSplitsAtReport) / (double) framesSince;
        long geometrySplitsSince = passGeometrySplits - passGeometrySplitsAtReport;
        double geometrySplitsPerFrame = framesSince == 0 ? 0
                : geometrySplitsSince / (double) framesSince;
        long gpuSamplesSince = gpuFrames - gpuFramesAtReport;
        double gpuMillisPerFrame = gpuSamplesSince == 0 ? 0
                : (gpuMillis - gpuMillisAtReport) / gpuSamplesSince;
        double passesPerFrame = framesSince == 0 ? 0
                : (timedPasses - timedPassesAtReport) / (double) framesSince;
        double buffersPerFrame = framesSince == 0 ? 0 : (retiredBuffers - retiredBuffersAtReport) / (double) framesSince;
        double viewsPerFrame = framesSince == 0 ? 0 : (retiredViews - retiredViewsAtReport) / (double) framesSince;
        double samplersPerFrame = framesSince == 0 ? 0 : (retiredSamplers - retiredSamplersAtReport) / (double) framesSince;
        double texturesPerFrame = framesSince == 0 ? 0 : (retiredTextures - retiredTexturesAtReport) / (double) framesSince;
        String topViewLabels = topRetiredViewLabels();
        // 必须在 updateReportBaselines() 之前算：那一调用会把基线推平，之后再比增量永远是 0。
        String layoutLine = layoutTransitionLine(framesSince);
        // 同样必须在 updateReportBaselines() 之前取：那一调用会把基线推平，之后算增量永远是 0。
        long mapsSince = mapCalls - mapCallsAtReport;
        long pipelinesSince = pipelinesCreated - pipelinesCreatedAtReport;
        double pipelineMillisSince = (pipelineNanos - pipelineNanosAtReport) / 1e6;
        updateReportBaselines();
        double passMillisPerFrame = gpuSamplesSince == 0 ? 0
                : (passGpuFrameMillis - passGpuFrameMillisAtReport) / gpuSamplesSince;
        double outsideMillisPerFrame = gpuMillisPerFrame - passMillisPerFrame;
        List<String> lines = new ArrayList<>();
        StringBuilder frameLine = new StringBuilder(String.format(
                "[lavaflow:frame] %.1fs %d帧 fps=%.1f p50=%.2fms mean=%.2f p99=%.2f min=%.2f"
                        + " gpu=%s outside=%.2f passes=%.1f splits=%.2f",
                elapsedSeconds, framesInWindow, fps, medianMillis, meanMillis,
                p99Millis, minMillis,
                gpuSamplesSince == 0 ? "-" : String.format("%.2f", gpuMillisPerFrame),
                outsideMillisPerFrame, passesPerFrame, passSplitsPerFrame));
        if (geometrySplitsSince > 0) {
            frameLine.append(String.format(" gsplits=%.2f", geometrySplitsPerFrame));
        }
        lines.add(frameLine.toString());
        if (mapsSince != 0) {
            lines.add(String.format("[lavaflow:map] map 调用=%.1f 次/帧（本窗口 %d 次）",
                    framesSince == 0 ? 0 : (double) mapsSince / framesSince, mapsSince));
        }
        if (pipelinesSince != 0) {
            lines.add(String.format("[lavaflow:pipe] 新建=%d cpu=%.0fms 单条平均=%.0fms",
                    pipelinesSince, pipelineMillisSince,
                    pipelinesSince == 0 ? 0 : pipelineMillisSince / pipelinesSince));
        }
        if (!passCounts.isEmpty()) {
            lines.add(passCountLine(framesSince));
            passCounts.clear();
        }
        if (!transitionPairs.isEmpty()) {
            var entries = new java.util.ArrayList<>(transitionPairs.entrySet()).stream()
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(6).toList();
            StringBuilder sb = new StringBuilder("[lavaflow:trans] ");
            for (var e : entries) {
                sb.append(String.format(java.util.Locale.ROOT, "%s=%.1f ",
                        e.getKey(), framesSince == 0 ? 0 : e.getValue() / (double) framesSince));
            }
            lines.add(sb.toString().trim());
            transitionPairs.clear();
        }
        if (timedPasses != timedPassesAtReport) {
            lines.add("[lavaflow:gpu] " + passGpuLine(passesPerFrame, outsideMillisPerFrame));
        }
        lines.add("[lavaflow:draw] " + String.format(
                "binds=%.1f rebind=%.3f records=%.1f vb=%.1f/%.1f rb=%.3f ib=%.1f/%.1f rb=%.3f"
                        + " pushes=%.1f uniform=%.1f",
                bindsPerFrame, rebindRatio, bindRecordsPerFrame, vertexBindsPerFrame,
                vertexBindCallsPerFrame, vertexRebindRatio, indexBindsPerFrame, indexBindCallsPerFrame,
                indexRebindRatio, pushesPerFrame, uniformChangesPerFrame));
        long directSince = directWrites - directWritesAtReport;
        long shapeSpace = uploadsMapWrite - uploadsMapWriteAtReport;
        long shapeHost = uploadsHostVisible - uploadsHostVisibleAtReport;
        long shapeOut = uploadsOutsidePass - uploadsOutsidePassAtReport;
        uploadsMapWriteAtReport = uploadsMapWrite;
        uploadsHostVisibleAtReport = uploadsHostVisible;
        uploadsOutsidePassAtReport = uploadsOutsidePass;
        directWritesAtReport = directWrites;
        StringBuilder sync = new StringBuilder("[lavaflow:sync] ").append(String.format(
                "barriers=%.1f (image=%.1f buf=%.1f mem=%.1f) copy=%.1f",
                barriersPerFrame, imagePerFrame, bufferPerFrame, memoryPerFrame, copyBarriersPerFrame));
        // direct 只在真的发生时出现。这里单独拼一段，不把它塞进上面那条格式串——
        // 条件占位符和固定参数列表混在一起，参数就会整体错位（%d 收到 Double，启动即崩）。
        if (directSince != 0) {
            sync.append(String.format(" direct=%.1f",
                    framesSince == 0 ? 0.0 : (double) directSince / framesSince));
        }
        if (shapeSpace + shapeHost + shapeOut > 0) {
            double per = framesSince == 0 ? 0 : 1.0 / framesSince;
            sync.append(String.format(" upShape=mapWrite%.1f/host%.1f/out%.1f/min%d/max%d",
                    shapeSpace * per, shapeHost * per, shapeOut * per,
                    uploadsMinBytes == Long.MAX_VALUE ? 0 : uploadsMinBytes, uploadsMaxBytes));
        }
        sync.append(String.format(" submits=%.1f up=%.1f upKB=%.0f"
                        + " resume=%.1f/%.1f merge=%.2f tmem=%.1fMB(m%d)/%.1fMB(g%d)",
                submitsPerFrame, uploadsPerFrame, uploadKbPerFrame,
                resumePerFrame, passesPerFrameDiag, mergePerFrame,
                tmemMappedBytesAtReport / 1048576.0, tmemMappedBlocksAtReport,
                tmemGpuBytesAtReport / 1048576.0, tmemGpuBlocksAtReport));
        if (indirectNativePerFrame + indirectExpandedPerFrame + indirectSplitPerFrame
                + indirectSkippedPerFrame > 0) {
            sync.append(String.format(" indirect=n%.1f/e%.1f/s%.1f/k%.1f", indirectNativePerFrame,
                    indirectExpandedPerFrame, indirectSplitPerFrame, indirectSkippedPerFrame));
        }
        if (multiDrawEmulatedPerFrame + multiDrawSkippedPerFrame > 0) {
            sync.append(String.format(" multidraw=e%.1f/k%.1f",
                    multiDrawEmulatedPerFrame, multiDrawSkippedPerFrame));
        }
        lines.add(sync.toString());
        StringBuilder mem = new StringBuilder("[lavaflow:mem] ");
        if (buffersPerFrame + viewsPerFrame + samplersPerFrame + texturesPerFrame > 0) {
            mem.append(String.format("retired=b%.2f v%.2f s%.2f t%.2f ", buffersPerFrame, viewsPerFrame,
                    samplersPerFrame, texturesPerFrame));
        }
        mem.append(String.format("sets=%.1f hit=%.3f invalidations=%.2f", setsPerFrame, hitRate,
                invalidationsPerFrame));
        if (!"-".equals(topViewLabels)) mem.append(" top_view=").append(topViewLabels);
        lines.add(mem.toString());
        lines.add("[lavaflow:layout] " + layoutLine);
        if (hotFrames > 0) {
            lines.add(String.format("[lavaflow:hot] %d 帧超过 %.1fms，最慢 %.1fms（占本窗口 %.0f%%）",
                    hotFrames, HOT_FRAME_MILLIS, hotWorstMillis,
                    100.0 * hotFrames / Math.max(1, framesSince)));
            hotFrames = 0;
            hotWorstMillis = 0;
        }
        LavaFlowLog.block(lines);
        if (timedPasses != timedPassesAtReport) passGpuFrameMillisAtReport = passGpuFrameMillis;
        passGpuMillisAtReport.clear();
        for (Map.Entry<String, double[]> entry : passGpuMillis.entrySet()) {
            passGpuMillisAtReport.put(entry.getKey(), entry.getValue().clone());
        }
        timedPassesAtReport = timedPasses;
        reportPassSequences();
    }

    /**
     * 把这一报告窗里最常见的几种通道序列打出来。HUD 显示与 F1 隐藏的 1.5ms 差价，
     * 在屏障数（差 2 条）和绑定数（差 4 次）上都找不到解释，那剩下的可能就是把某条
     * 全屏通道多开了一次 —— 而这件事只有序列看得见。
     */
    private static void reportPassSequences() {
        List<Map.Entry<String, Long>> diffs = new ArrayList<>();
        for (Map.Entry<String, Long> entry : passSequences.entrySet()) {
            long delta = entry.getValue() - passSequencesAtReport.getOrDefault(entry.getKey(), 0L);
            if (delta > 0) diffs.add(new java.util.AbstractMap.SimpleEntry<>(entry.getKey(), delta));
        }
        passSequencesAtReport.clear();
        passSequencesAtReport.putAll(passSequences);
        if (diffs.isEmpty()) return;
        diffs.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        StringBuilder out = new StringBuilder("pass_seq:");
        for (int i = 0; i < Math.min(3, diffs.size()); i++) {
            String seq = diffs.get(i).getKey();
            if (seq.length() > 160) seq = seq.substring(0, 160) + "...";
            out.append(" [").append(diffs.get(i).getValue()).append("x ").append(seq).append(']');
        }
        LOGGER.log(System.Logger.Level.INFO, out.toString());
    }

    /**
     * 本窗口内增量最大的几种布局转换，每帧次数。只数 barrier 总量只能知道"多了"，这一行回答
     * "是哪张纹理、从哪种布局转到哪种布局变多了"——换快照后 barrier 从 8.6 涨到 10.8 时，
     * 缺的正是这个答案。
     */
    private static String layoutTransitionLine(long frames) {
        if (layoutTransitions.isEmpty()) return "layout_transitions=[]";
        List<Map.Entry<String, Long>> entries = new ArrayList<>();
        for (Map.Entry<String, Long> e : layoutTransitions.entrySet()) {
            long delta = e.getValue() - layoutTransitionsAtReport.getOrDefault(e.getKey(), 0L);
            if (delta > 0) entries.add(Map.entry(e.getKey(), delta));
        }
        if (entries.isEmpty()) return "layout_transitions=[]";
        entries.sort((x, y) -> Long.compare(y.getValue(), x.getValue()));
        double divisor = Math.max(1, frames);
        StringBuilder sb = new StringBuilder("layout_transitions=[");
        int shown = 0;
        for (Map.Entry<String, Long> e : entries) {
            if (shown == 8) {
                sb.append(", …(+").append(entries.size() - 8).append(')');
                break;
            }
            if (shown++ > 0) sb.append(", ");
            sb.append(e.getKey()).append(' ')
                    .append(String.format("%.2f", e.getValue() / divisor));
        }
        return sb.append(']').toString();
    }

    /**
     * The per-pass GPU breakdown for this window, largest average first; the tail is folded into
     * {@code other} so the line stays one readable screen. Labels are the frontend's own pass names, with
     * spaces turned into underscores so the line stays tokenisable.
     */
    /**
     * 窗口内的通道聚合：按份数排，前八个列出，其余折成 +N。
     *
     * <p>每项 {@code v=平均/单份最大} 是提交顶点数；行首 {@code peakV=N@标签} 是整个窗口里单份通道的
     * 最高顶点数及其通道名，用来对照"32 区块急转视角"时是否出现单通道几何尖峰。
     */
    private static String passCountLine(long framesSince) {
        List<Map.Entry<String, long[]>> entries = new ArrayList<>(passCounts.entrySet());
        entries.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
        long total = 0;
        long peakVertices = 0;
        String peakLabel = null;
        for (Map.Entry<String, long[]> entry : entries) {
            long[] value = entry.getValue();
            total += value[0];
            if (value[4] > peakVertices) {
                peakVertices = value[4];
                peakLabel = entry.getKey();
            }
        }
        StringBuilder line = new StringBuilder("[lavaflow:pass] ").append(total).append("份/")
                .append(framesSince).append("帧");
        if (peakVertices > 0) {
            line.append(" peakV=").append(peakVertices);
            if (peakLabel != null) line.append('@').append(peakLabel);
        }
        int shown = 0;
        long restCount = 0;
        long restDraws = 0;
        long restVertices = 0;
        long restMaxVertices = 0;
        for (Map.Entry<String, long[]> entry : entries) {
            long[] value = entry.getValue();
            long passes = Math.max(1, value[0]);
            if (shown < 8) {
                line.append(shown == 0 ? " " : " | ").append(entry.getKey())
                        .append('\u00d7').append(value[0])
                        .append(" d=").append(value[1] / passes)
                        .append(" v=").append(value[3] / passes).append('/').append(value[4]);
                shown++;
            } else {
                restCount += value[0];
                restDraws += value[1];
                restVertices += value[3];
                if (value[4] > restMaxVertices) restMaxVertices = value[4];
            }
        }
        if (restCount > 0) {
            line.append(" | +").append(restCount).append("份 d=").append(restDraws / restCount)
                    .append(" v=").append(restVertices / restCount).append('/').append(restMaxVertices);
        }
        return line.toString();
    }

    private static String passGpuLine(double passesPerFrame, double outsideMillisPerFrame) {
        List<Map.Entry<String, double[]>> entries = new ArrayList<>(passGpuMillis.entrySet());
        entries.sort((a, b) -> Double.compare(windowAverage(b), windowAverage(a)));
        StringBuilder line = new StringBuilder("pass_gpu_ms=[");
        double otherSum = 0;
        double otherSamples = 0;
        int shown = 0;
        for (Map.Entry<String, double[]> entry : entries) {
            double samples = windowSamples(entry);
            if (samples <= 0) continue;
            if (shown < 6) {
                if (shown > 0) line.append(' ');
                line.append(entry.getKey())
                        .append('=').append(String.format("%.2f", windowAverage(entry)));
                shown++;
            } else {
                otherSum += windowSum(entry);
                otherSamples += samples;
            }
        }
        if (otherSamples > 0) {
            line.append(" other=").append(String.format("%.2f", otherSum / otherSamples));
        }
        line.append("] passes_per_frame=").append(String.format("%.1f", passesPerFrame))
                .append(" outside=").append(String.format("%.2f", outsideMillisPerFrame));
        return line.toString();
    }

    private static double windowSum(Map.Entry<String, double[]> entry) {
        double[] baseline = passGpuMillisAtReport.get(entry.getKey());
        return entry.getValue()[0] - (baseline == null ? 0 : baseline[0]);
    }

    private static double windowSamples(Map.Entry<String, double[]> entry) {
        double[] baseline = passGpuMillisAtReport.get(entry.getKey());
        return entry.getValue()[1] - (baseline == null ? 0 : baseline[1]);
    }

    private static double windowAverage(Map.Entry<String, double[]> entry) {
        double samples = windowSamples(entry);
        return samples <= 0 ? 0 : windowSum(entry) / samples;
    }

    /**
     * 把表收缩到上界的一半：按 {@code weight} 从大到小保留前一半，其余丢弃。
     *
     * <p>为什么是"丢一半"而不是清空：这三张表统计的是还在跑的通道/序列/转换，整表清空会让
     * 紧接着的那份报告直接变成空表，看不到问题；而只留最大的那半，留下的正是还在用的。
     * 被丢掉的键在基线表里也要一并移除（调用点各自处理），否则会算出负增量。
     */
    private static <V> void keepLargestHalf(Map<String, V> table,
                                            java.util.function.ToDoubleFunction<V> weight) {
        int target = Math.max(1, TABLE_LIMIT / 2);
        if (table.size() <= target) return;
        List<Map.Entry<String, V>> entries = new ArrayList<>(table.entrySet());
        entries.sort((a, b) -> Double.compare(weight.applyAsDouble(b.getValue()),
                weight.applyAsDouble(a.getValue())));
        java.util.Set<String> keep = new java.util.HashSet<>(target * 2);
        for (int i = 0; i < target && i < entries.size(); i++) keep.add(entries.get(i).getKey());
        table.keySet().retainAll(keep);
    }

    /** 三张诊断表的统一上界，见上方 {@link #TABLE_LIMIT} 的说明。 */
    static final int TABLE_LIMIT = tableLimit();

    /** 读 {@code lavaflow.statsTableLimit}；非正整数按缺省 256 并警告，超范围夹住。 */
    private static int tableLimit() {
        String raw = System.getProperty("lavaflow.statsTableLimit");
        if (raw == null || raw.isBlank()) return 256;
        try {
            int value = Integer.parseInt(raw.trim());
            if (value > 0) return Math.min(Math.max(value, 8), 65536);
        } catch (NumberFormatException ignored) {
            // 落到下面的警告；不抛，诊断参数不该让游戏起不来
        }
        LavaFlowLog.warn("stats", "lavaflow.statsTableLimit=\"" + raw + "\" 不是正整数，按 256 处理");
        return 256;
    }
}
