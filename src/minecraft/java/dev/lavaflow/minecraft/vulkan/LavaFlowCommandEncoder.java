package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.commands.*;
import com.mojang.renderpearl.backend.api.*;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import org.joml.Vector4fc;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.nio.LongBuffer;
import java.util.function.Supplier;
import dev.lavaflow.vulkan.VulkanException;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;

final class LavaFlowCommandEncoder implements CommandEncoderBackend {
    private static final int SUBMIT_SLOTS = 3;
    private static final System.Logger LOGGER = System.getLogger("LavaFlow");

    private final LavaFlowVulkanContext context;
    private final LavaFlowDevice device;
    private final SubmitSlot[] slots = new SubmitSlot[SUBMIT_SLOTS];
    private int slotIndex;
    private SubmitSlot slot;
    private LavaFlowTransientMemory transientMemory;
    private VkCommandBuffer commandBuffer;
    private boolean renderPassOpen;
    /** 每次开通道 +1：清屏跳过的判断靠它知道"这中间有没有人写过深度"。 */
    private long renderPassEpoch;
    /** 有缓冲被拷贝写过、但还没发屏障。 */
    private boolean bufferWriteBarrierPending;
    /**
     * 有间接绘制参数写出了、但还没在通道外同步。
     *
     * <p>DRAW_INDIRECT 不是图形阶段：通道内的屏障不许命名它（VUID-vkCmdPipelineBarrier-None-07892），
     * 而 ALL_GRAPHICS 里没有它。所以"间接参数写完 → 命令处理器可以读"这个依赖在通道内根本表达
     * 不出来，只能在通道外发。这个标志留给渲染通道侧：在下一笔 indirect 绘制之前把通道拆开。
     */
    private boolean indirectBarrierPending;
    /** 外部/内部待刷的 buffer-write barrier 计数，flush 时在栈上批量构造，避免悬垂指针。 */
    private int pendingBufferWriteBarriersOut;
    private int pendingBufferWriteBarriersIn;

    // Pending image layout transitions: (texture, sourceLayout, targetLayout)
    private final java.util.ArrayList<PendingTransition> pendingTransitionsOut = new java.util.ArrayList<>(8);
    private final java.util.ArrayList<PendingTransition> pendingTransitionsIn = new java.util.ArrayList<>(8);
    /** Simple record for a pending layout transition. */
    private static final class PendingTransition {
        final LavaFlowGpuTexture texture;
        final int sourceLayout;
        final int targetLayout;
        PendingTransition(LavaFlowGpuTexture t, int src, int dst) { texture = t; sourceLayout = src; targetLayout = dst; }
    }
    /** 自上次屏障以来被拷贝写过的缓冲句柄（整缓冲粒度，保守）。 */
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet recentlyWrittenBuffers = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    /** 本提交槽已经录进命令、可能被 GPU 读写的缓冲句柄；每次 prepareSlot 清空。 */
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet touchedBuffersThisRecording =
            new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    /**
     * 本帧是否已经补过 WAR 屏障。
     *
     * <p>一条就够，不需要每块缓冲一条：管线屏障的源作用域覆盖的是"此前提交到这个队列的全部
     * 命令"，所以本帧第一次拷贝前那一条已经把之后所有拷贝都排在旧读后面了。以前按缓冲逐条发，
     * 一帧 7 条全屏屏障，Mali 上每条都要刷一遍 tile 状态 —— 白付。
     */
    private boolean warBarrierDoneThisFrame;
    /** -Dlavaflow.narrowCopyBarrier=true 时才把拷贝屏障换成精确掩码，用来做 A/B。 */
    private static final boolean NARROW_COPY_BARRIER =
            Boolean.getBoolean("lavaflow.narrowCopyBarrier");
    /**
     * 拷贝屏障的写侧阶段：传输（vkCmdCopyBuffer / vkCmdUpdateBuffer / vkCmdFillBuffer）、
     * 图形（vkCmdClearAttachments）、计算（着色器写入缓冲）。
     */
    private static final int COPY_SRC_STAGES = VK_PIPELINE_STAGE_TRANSFER_BIT
            | VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
    /** 读侧阶段：顶点拉取、索引拉取、间接参数读取、各着色器阶段。 */
    private static final int COPY_DST_STAGES = VK_PIPELINE_STAGE_VERTEX_INPUT_BIT
            | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
            | VK_PIPELINE_STAGE_TESSELLATION_CONTROL_SHADER_BIT
            | VK_PIPELINE_STAGE_TESSELLATION_EVALUATION_SHADER_BIT
            | VK_PIPELINE_STAGE_GEOMETRY_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
            | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT;
    private static final int COPY_SRC_ACCESS = VK_ACCESS_TRANSFER_WRITE_BIT
            | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
    private static final int COPY_DST_ACCESS = VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT
            | VK_ACCESS_INDEX_READ_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT
            | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_UNIFORM_READ_BIT
            | VK_ACCESS_TRANSFER_READ_BIT;

    /** sync2 入口第一次被用到时打一行，确认它真的生效了。 */
    private boolean sync2Used;
    /** sync2 调用失败过：之后一律走老入口，不再试。 */
    private boolean sync2Failed;
    /** 通道内清颜色这件事只可能是调用方错了，报一次就够了。 */
    private boolean warnedClearInsidePass;
    private long waitSemaphore;
    private long signalSemaphore;
    private LavaFlowRenderPass activeRenderPass;

    // 通道合并：只对白名单里的通道放行（Main 与 Item in hand 的附件集合完全一致）。
    // 真机数据：Item in hand 平均只有一笔绘制，却占整屏颜色+深度的读回写回，约 1.2 ms。
    private static final boolean PASS_MERGE = !Boolean.getBoolean("lavaflow.noPassMerge");
    // 通道合并白名单。默认只放一对：界面模糊链的最后一环 blur/5 -> GUI after blur。
    //
    // 真机实测（2026-12-17，Mali-G76，d2e1a91）：这一对每帧合一次（merge=1.00），
    // passes/帧 12.4 -> 11.3，blur/5（1.32ms）+ GUI after blur（1.58ms）合成一条 2.05ms，
    // 省掉约 0.85ms 的一次整屏 load/store，无 DEVICE_LOST。只在界面开着、模糊链在跑时出现。
    //
    // 历史教训（留着）：2026-12-14 把所有真实通道都放进白名单后，启动约 15 秒
    // vkWaitForFences 报 VK_ERROR_DEVICE_LOST —— 被推迟结束的通道还开着，间隔里的拷贝/查询
    // 重置等通道外命令被录了进去。现在这些入口都先 closeDeferredPass()（见该方法注释），
    // 再放宽白名单才不会炸。Cubemap -> GUI before blur 合不了：
    // 两段之间每帧都有 1 次 XFER_DST->XFER_SRC 布局转换（标题界面 trans 4.0 次/帧），转换前
    // 必须先真正结束通道。Item in hand / 3d crosshair 在 26.4 也不成立（准心走 GUI before blur）。
    //
    // 覆盖：-Dlavaflow.passMergeLabels=GUI_before_blur（空格写 _）；显式空值 = 不合并；
    // 整体关：-Dlavaflow.noPassMerge=true。合上了 sync 行 merge= 非零且 stderr 打 [lavaflow:merge]。
    private static final String DEFAULT_MERGE_LABEL = "Post pass minecraft:blur/5";
    private static final java.util.Set<String> MERGEABLE = parseMergeableLabels();

    private static java.util.Set<String> parseMergeableLabels() {
        String v = System.getProperty("lavaflow.passMergeLabels");
        if (v == null) return java.util.Set.of(DEFAULT_MERGE_LABEL);
        if (v.isBlank()) return java.util.Set.of();
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        // 启动器把"JVM 参数"框里的多行合成一个 -D 时，换行会被带进属性值：真机 ca095ec/df68612
        // 的属性末尾是 "Post_pass_minecraft:blur/5\n-Dlavaflow.mergeCandidates=true"（长度 58，
        // 哈希 1698157579），于是最后一项永远匹配不上、静默失效。所以先按行切，再按逗号切。
        // 标签里可能有空格（"GUI before blur"），不能按空白切；下划线当空格另收一份。
        for (String line : v.split("[\r\n]+")) {
            for (String part : line.split(",")) {
                String t = part.trim();
                int cut = t.indexOf("-D");
                if (cut > 0) t = t.substring(0, cut).trim();
                if (t.startsWith("-D")) continue;   // 换行切开后残留的下一个 JVM 选项，不是标签
                if (t.isEmpty()) continue;
                out.add(t);
                out.add(t.replace('_', ' '));
            }
        }
        if (LavaFlowLog.MERGE_CANDIDATES) {
            LavaFlowLog.mergeOnce("[lavaflow:merge] 白名单 " + out.size() + " 条: " + out);
        }
        return java.util.Set.copyOf(out);
    }

    private static boolean mergeable(String label) {
        // 空格与下划线视为同一种分隔：有的通道标签同时含空格和真下划线
        // （"Immediate draw with minecraft:pipeline/entity_translucent"），只在白名单存一种形态永远对不上。
        return MERGEABLE.contains(label) || MERGEABLE.contains(label.replace(' ', '_'));
    }

    private boolean pendingPassEnd;
    /** 上一次当深度附件用的纹理句柄；0 表示那份通道没有深度附件。 */
    private long lastDepthAttachment;
    private final java.util.Set<String> mergeKeepNotes = new java.util.HashSet<>();
    /** -Dlavaflow.noMergeAcrossDepthClear=true 退回旧路径（深度清屏收掉挂起合并）。 */
    private static final boolean MERGE_ACROSS_DEPTH_CLEAR =
            !Boolean.getBoolean("lavaflow.noMergeAcrossDepthClear");

    void noteDepthAttachment(long handle) { lastDepthAttachment = handle; }
    private boolean pendingPassDynamic;
    private boolean lastMergeDynamic;
    private long pendingRenderPass = -1;
    private long pendingFramebuffer = -1;
    private int pendingX, pendingY, pendingW, pendingH;
    private String pendingLabel = "";
    // 候选对诊断：记录刚结束那份通道的形状，下一份开始时比较一次。只报告，不改变行为。
    private String lastMergeLabel = "";
    private long lastMergeRenderPass = -1;
    private long lastMergeFramebuffer = -1;
    private int lastMergeX, lastMergeY, lastMergeW, lastMergeH;
    private boolean lastMergeStored;
    private final java.util.Set<String> mergeCandidatesReported = new java.util.HashSet<>();
    private final java.util.Set<String> mergeDeferNotes = new java.util.HashSet<>();
    /**
     * 挂起通道的计时槽。vkCmdWriteTimestamp 只许录在渲染通道之外，所以通道被推迟结束时不能照常
     * 写时间戳——留到 endPassNow 真正结束之后再写。合并成功时保留最早那一个，两段合起来的时长
     * 算在第一份上。
     */
    private int pendingPassTimed = -1;
    // 每帧几十个渲染通道，对象本身很小，复用的收益就只是几十次小分配，但代价只有 reset 要清干净；
    // 至于池子里的对象数量，一帧的通道是串行的，一个就够，多的只会是历史遗留。
    private final ArrayDeque<LavaFlowRenderPass> passPool = new ArrayDeque<>();
    /** 已经报过的合并对：每一对只打一行，避免每帧刷屏。 */
    private final java.util.Set<String> mergePairsLogged = new java.util.HashSet<>();
    // 推迟到通道内执行的深度清屏。清屏时还不知道后面哪个通道会用到这张深度图，而
    // vkCmdClearAttachments 必须在通道内做；这样一来，一次清屏从"转 TRANSFER_DST、清、转回"
    // 三个整图屏障（真机实测每帧两次）变成零个。没人用的清屏在 submit() 前按旧写法补上。
    private final java.util.LinkedHashMap<LavaFlowGpuTexture, Double> pendingDepthClears = new java.util.LinkedHashMap<>();
    private long recordingSerial = 1;
    private long completedSerial;
    private boolean destroyed;
    private long readbackScratch;
    private int readbackScratchBytes;
    // Two timestamp queries per submit slot: the start and the end of that slot's recording. They are read
    // when the slot's fence signals — two frames later, since slots rotate — so the reported GPU time is a
    // frame that has actually finished rather than the one being recorded. Zero when the device cannot time.
    private long timestampPool;
    // Per-pass timing: one timestamp per pass, at its end, written outside the render pass so the
    // measurement cannot perturb the tile load/store it is meant to see. Off unless asked for with
    // -Dlavaflow.passGpuTiming=true, and gated by the frame stats. A BOTTOM_OF_PIPE timestamp is a
    // completion point: one per pass broke the overlap between adjacent passes, and gpu_ms rose 2-4% on the
    // device while it was on (0.1.1 -> 0.1.3). A diagnostic that makes the number it reports a few percent
    // worse has to be opt-in; the breakdown is worth that only while it is being read.
    private static final int MAX_TIMED_PASSES = 64;
    private boolean passTimingEnabled;
    private long passTimestampPool;

    private static final class SubmitSlot {
        final VkCommandBuffer commandBuffer;
        final long fence;
        final LavaFlowTransientMemory transientMemory;
        LavaFlowDevice.SubmitBatch batch;
        long serial;
        boolean inFlight;
        // Passes timed in this slot's recording, in recording order; the labels are kept until the slot's
        // fence signals, because only then can the queries be read back.
        int timedPasses;
        final String[] passLabels = new String[MAX_TIMED_PASSES];
        // This frame's frame-start timestamp, kept so the pass readback can use it as the first pass's base.
        long frameStartTicks = -1;

        SubmitSlot(VkCommandBuffer commandBuffer, long fence, LavaFlowTransientMemory transientMemory) {
            this.commandBuffer = commandBuffer;
            this.fence = fence;
            this.transientMemory = transientMemory;
        }
    }

    LavaFlowCommandEncoder(LavaFlowDevice device) {
        this.device = device;
        this.context = device.context();
        createSlots();
        if (context.timestampsSupported()) {
            try (MemoryStack stack = stackPush()) {
                VkQueryPoolCreateInfo info = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                        .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(SUBMIT_SLOTS * 2);
                LongBuffer out = stack.mallocLong(1);
                int result = vkCreateQueryPool(context.device(), info, null, out);
                if (result == VK_SUCCESS) timestampPool = out.get(0);
                else LOGGER.log(System.Logger.Level.WARNING, "vkCreateQueryPool(timestamps) failed with "
                        + "VkResult " + result + ", so the report will carry no gpu_ms");
            }
        } else {
            // Said out loud rather than left as a silently missing field: an absent gpu_ms has to read as
            // "this device cannot be timed", not as "the GPU finished instantly".
            LOGGER.log(System.Logger.Level.INFO,
                    "The graphics queue reports no timestamp bits, so the report will carry no gpu_ms");
        }
        passTimingEnabled = context.timestampsSupported() && LavaFlowFrameStats.enabled()
                && "true".equalsIgnoreCase(System.getProperty("lavaflow.passGpuTiming", "false"));
        if (passTimingEnabled) {
            LOGGER.log(System.Logger.Level.INFO, "Per-pass GPU timing is on: every pass now carries a "
                    + "completion timestamp, which costs a few percent of GPU time on a tiler");
        }
        if (passTimingEnabled) {
            try (MemoryStack stack = stackPush()) {
                VkQueryPoolCreateInfo info = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                        .queryType(VK_QUERY_TYPE_TIMESTAMP)
                        .queryCount(SUBMIT_SLOTS * MAX_TIMED_PASSES);
                LongBuffer out = stack.mallocLong(1);
                int result = vkCreateQueryPool(context.device(), info, null, out);
                if (result == VK_SUCCESS) passTimestampPool = out.get(0);
                else {
                    passTimingEnabled = false;
                    LOGGER.log(System.Logger.Level.WARNING, "vkCreateQueryPool(pass timestamps) failed with "
                            + "VkResult " + result + ", so the report will carry no per-pass GPU time");
                }
            }
        }
        prepareSlot(0);
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(VulkanException.describe(operation, result));
    }

    private void createSlots() {
        try (MemoryStack stack = stackPush()) {
            VkCommandBufferAllocateInfo allocation = VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                    .commandPool(context.commandPool()).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(SUBMIT_SLOTS);
            PointerBuffer out = stack.mallocPointer(SUBMIT_SLOTS);
            check(vkAllocateCommandBuffers(context.device(), allocation, out), "vkAllocateCommandBuffers");
            VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.calloc(stack).sType$Default();
            LongBuffer fenceOut = stack.mallocLong(1);
            for (int i = 0; i < SUBMIT_SLOTS; i++) {
                check(vkCreateFence(context.device(), fenceInfo, null, fenceOut), "vkCreateFence(submit)");
                slots[i] = new SubmitSlot(new VkCommandBuffer(out.get(i), context.device()),
                        fenceOut.get(0), new LavaFlowTransientMemory(device, this));
            }
        }
    }

    private void prepareSlot(int index) {
        if (destroyed) throw new IllegalStateException("LavaFlow command encoder is destroyed");
        slotIndex = index;
        slot = slots[index];
        if (slot.inFlight) {
            awaitFence(slot.fence, "vkWaitForFences(submit slot)");
            check(vkResetFences(context.device(), slot.fence), "vkResetFences(submit slot)");
            completedSerial = Math.max(completedSerial, slot.serial);
            slot.inFlight = false;
            device.completeSubmit(slot.batch);
            slot.batch = null;
            slot.frameStartTicks = -1;
            readGpuTime(index);
            readPassGpuTimes(index);
        }
        slot.transientMemory.recycle();
        LavaFlowFrameStats.transientUsage(slot.transientMemory.mappedBytes(),
                slot.transientMemory.gpuBytes(), slot.transientMemory.mappedBlockCount(),
                slot.transientMemory.gpuBlockCount());
        check(vkResetCommandBuffer(slot.commandBuffer, 0), "vkResetCommandBuffer");
        try (MemoryStack stack = stackPush()) {
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            check(vkBeginCommandBuffer(slot.commandBuffer, begin), "vkBeginCommandBuffer");
        }
        commandBuffer = slot.commandBuffer;
        transientMemory = slot.transientMemory;
        warBarrierDoneThisFrame = false;
        touchedBuffersThisRecording.clear();
        for (int i = 0; i < vertexSlotBound.length; i++) vertexSlotBound[i] = false;
        boundIndexHandle = 0;
        boundIndexType = -1;
        lastDepthCleared = 0;
        depthClearPassEpoch = renderPassEpoch;
        // 正常路径由 submit() 收尾清空；这里再清一次是防御——若某条异常路径跳过了 submit，
        // 残留的待办清屏会被带进这一帧末尾才执行，那已经不是调用方要的时机。
        pendingDepthClears.clear();
        if (timestampPool != 0) {
            vkCmdResetQueryPool(commandBuffer, timestampPool, index * 2, 2);
            vkCmdWriteTimestamp(commandBuffer, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, timestampPool, index * 2);
        }
        if (passTimestampPool != 0) {
            vkCmdResetQueryPool(commandBuffer, passTimestampPool, index * MAX_TIMED_PASSES,
                    MAX_TIMED_PASSES);
            slot.timedPasses = 0;
        }
    }

    /**
     * Reads the timestamps written around one slot's recording, once that slot's fence has signalled. A frame
     * whose queries are not ready contributes no sample rather than a wrong one, and a device that cannot time
     * never gets here at all.
     */
    /**
     * The pass-timing counterpart of {@link #readGpuTime}: reads back this slot's pairs of pass timestamps
     * once its fence has signalled and hands each pair to the frame stats under the pass's label.
     */
    private void readPassGpuTimes(int index) {
        if (passTimestampPool == 0) return;
        SubmitSlot current = slots[index];
        int passes = current.timedPasses;
        if (passes == 0) {
            // Counted anyway: the per-frame total is subtracted from gpu_ms, and a frame missing from its
            // denominator would make the share outside passes drift towards zero.
            LavaFlowFrameStats.passGpuFrameCompleted(0);
            return;
        }
        if (current.frameStartTicks < 0) return;
        try (MemoryStack stack = stackPush()) {
            LongBuffer values = stack.mallocLong(passes);
            // The fence has signalled, so WAIT returns immediately; it is passed anyway because "the fence
            // said it was done" and "the query results are readable" are two different promises, and a
            // result read half-written would show up as a nonsense pass time rather than as an error.
            int result = vkGetQueryPoolResults(context.device(), passTimestampPool,
                    index * MAX_TIMED_PASSES, passes, values, Long.BYTES,
                    VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT);
            if (result != VK_SUCCESS) return;
            double period = context.timestampPeriod();
            long previous = current.frameStartTicks;
            double frameMillis = 0;
            for (int p = 0; p < passes; p++) {
                long end = values.get(p);
                if (end <= previous) continue;
                double millis = (end - previous) * period / 1_000_000.0;
                previous = end;
                frameMillis += millis;
                LavaFlowFrameStats.passGpuCompleted(current.passLabels[p], millis);
            }
            LavaFlowFrameStats.passGpuFrameCompleted(frameMillis);
        }
    }

    /**
     * Records the start of a timed pass and returns its slot-local index, or -1 when pass timing is off (or
     * this recording already holds the maximum). The matching {@link #endTimedPass} closes the pair.
     */
    int beginTimedPass(Supplier<String> label) {
        if (passTimestampPool == 0 || slot.timedPasses >= MAX_TIMED_PASSES) return -1;
        int pass = slot.timedPasses;
        slot.passLabels[pass] = label.get();
        // No timestamp here on purpose. A start timestamp cheap enough to be free is TOP_OF_PIPE, which is
        // taken when the GPU front end processes the command and can therefore precede the end of the previous
        // pass — the intervals then overlap and their sum ran 8-9% above gpu_ms on the device. One timestamp
        // per pass, at its end, and durations from successive ends, gives intervals that tile the frame with
        // half the queries and no skew.
        return pass;
    }

    /** Records the end of the pass started by {@link #beginTimedPass}. */
    void endTimedPass(int pass) {
        if (pass < 0) return;
        vkCmdWriteTimestamp(commandBuffer, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, passTimestampPool,
                slotIndex * MAX_TIMED_PASSES + pass);
        slot.timedPasses++;
        // 续画进挂起通道的那一份沿用的是同一个槽：它正常结束时时间戳已经写掉，这里要把挂起槽清掉，
        // 否则后续 deferTimedPass 会被"槽已占用"静默忽略，下一次 endPassNow 又会写这个旧槽。
        if (pendingPassTimed == pass) pendingPassTimed = -1;
    }

    private void readGpuTime(int index) {
        if (timestampPool == 0) return;
        try (MemoryStack stack = stackPush()) {
            LongBuffer values = stack.mallocLong(2);
            // The stride is the byte step *between* results, not the size of the two together: passing the
            // total writes the second result past the end of a two-long buffer and leaves the value this reads
            // uninitialised.
            int result = vkGetQueryPoolResults(context.device(), timestampPool, index * 2, 2, values,
                    Long.BYTES, VK_QUERY_RESULT_64_BIT);
            if (result != VK_SUCCESS) return;
            // The per-pass durations are deltas from this frame's start; keep the tick so the pass readback
            // can use it without reading the frame pool a second time.
            slot.frameStartTicks = values.get(0);
            long ticks = values.get(1) - values.get(0);
            if (ticks <= 0) return;
            LavaFlowFrameStats.gpuFrameCompleted(ticks * (double) context.timestampPeriod() / 1_000_000.0);
        }
    }

    // Vertex bindings are command buffer state, not render pass state: one recorded by a pass stays in effect
    // for the next pass recorded into the same command buffer, and nothing here ever unbinds one. So the record
    // of what is currently bound belongs to the encoder, and starts empty with every new command buffer.
    private final long[] boundVertexHandles = new long[CompiledRenderPipeline.CreateInfo.MAX_VERTEX_BUFFERS];
    private final long[] boundVertexOffsets = new long[CompiledRenderPipeline.CreateInfo.MAX_VERTEX_BUFFERS];
    private final boolean[] vertexSlotBound = new boolean[CompiledRenderPipeline.CreateInfo.MAX_VERTEX_BUFFERS];
    // Index bindings are command buffer state as well, and nothing here ever unbinds one. -1 means
    // nothing recorded yet in this command buffer.
    private long boundIndexHandle;
    private int boundIndexType = -1;

    /** Whether recording this binding would change what the command buffer already has in that slot. */
    boolean vertexBound(int slot, long handle, long offset) {
        return vertexSlotBound[slot] && boundVertexHandles[slot] == handle
                && boundVertexOffsets[slot] == offset;
    }

    void recordVertexBound(int slot, long handle, long offset) {
        vertexSlotBound[slot] = true;
        boundVertexHandles[slot] = handle;
        boundVertexOffsets[slot] = offset;
    }

    /** 记录里当前绑在 {@code slot} 上的顶点缓冲句柄；0 表示这个 command buffer 里还没录过。 */
    long boundVertexHandle(int slot) {
        return vertexSlotBound[slot] ? boundVertexHandles[slot] : 0;
    }

    /** 记录里当前绑定的索引缓冲句柄；0 表示这个 command buffer 里还没录过。 */
    long boundIndexHandle() {
        return boundIndexHandle;
    }

    /** 记录里 slot 上顶点绑定的字节偏移；未绑定时为 0。 */
    long boundVertexOffset(int slot) {
        return vertexSlotBound[slot] ? boundVertexOffsets[slot] : 0;
    }

    /** 记录里索引绑定的 VkIndexType；-1 表示还没录过。 */
    int boundIndexType() {
        return boundIndexType;
    }

    boolean indexBound(long handle, int type) {
        return boundIndexType == type && boundIndexHandle == handle;
    }

    void recordIndexBound(long handle, int type) {
        boundIndexHandle = handle;
        boundIndexType = type;
    }

    VkCommandBuffer commandBuffer() { return commandBuffer; }
    LavaFlowDevice device() { return device; }
    void waitFor(long semaphore) {
        if (waitSemaphore != NULL) throw new IllegalStateException("Only one surface acquire is supported per submit");
        waitSemaphore = semaphore;
    }

    void signal(long semaphore) {
        if (signalSemaphore != NULL) throw new IllegalStateException("Only one surface present is supported per submit");
        signalSemaphore = semaphore;
    }

    @Override public void submit() {
        if (destroyed) throw new IllegalStateException("LavaFlow command encoder is destroyed");
        // 提交前把外部屏障全提交
        try (MemoryStack stack = stackPush()) { flushPendingBarriersOut(stack); }
        if (renderPassOpen) submitRenderPass();
        endPassNow();
        // 这一帧里没有任何通道用到的深度清屏，在这里按旧写法补上，保证清屏语义不丢。
        if (!pendingDepthClears.isEmpty()) {
            for (var entry : pendingDepthClears.entrySet()) clearDepthImmediate(entry.getKey(), entry.getValue());
            pendingDepthClears.clear();
        }
        // Flush any barriers queued by the trailing clears before ending the command buffer
        try (MemoryStack stack = stackPush()) { flushPendingBarriersOut(stack); }
        try (MemoryStack stack = stackPush()) {
            memoryBarrier(stack);
        }
        if (timestampPool != 0) {
            vkCmdWriteTimestamp(commandBuffer, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, timestampPool,
                    slotIndex * 2 + 1);
        }
        check(vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer");
        try (MemoryStack stack = stackPush()) {
            VkSubmitInfo submit = VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(commandBuffer));
            if (waitSemaphore != NULL) {
                submit.waitSemaphoreCount(1).pWaitSemaphores(stack.longs(waitSemaphore));
                submit.pWaitDstStageMask(stack.ints(VK_PIPELINE_STAGE_TRANSFER_BIT));
            }
            if (signalSemaphore != NULL) submit.pSignalSemaphores(stack.longs(signalSemaphore));
            check(vkQueueSubmit(context.graphicsQueue(), submit, slot.fence), "vkQueueSubmit");
        }
        LavaFlowFrameStats.workSubmitted();
        // 管线缓存自动存盘（渲染线程，节流在上下文里）：避免进程被杀时丢掉这次新编的管线。
        context.maybeSavePipelineCache();
        slot.batch = device.detachSubmitBatch(transientMemory.retire());
        slot.serial = recordingSerial++;
        slot.inFlight = true;
        waitSemaphore = signalSemaphore = NULL;
        int submittedSlot = slotIndex;
        prepareSlot((slotIndex + 1) % SUBMIT_SLOTS);
        // 官方在提交后立刻 awaitSubmitCompletion(currentSubmitIndex - 2) 把在飞提交压住；这里是更
        // 强的一档：等这一次跑完再返回，于是"上一次提交里写的、下一次提交要读的"绝无重叠可能。
        if (LavaFlowSync.SERIALIZE_SUBMIT) awaitSlotCompletion(submittedSlot);
    }

    /** 等某个提交槽真正跑完，并把它的资源交还给设备（与 prepareSlot 里复用槽时做的事一致）。 */
    private void awaitSlotCompletion(int index) {
        SubmitSlot target = slots[index];
        if (!target.inFlight) return;
        awaitFence(target.fence, "vkWaitForFences(serialize submit)");
        check(vkResetFences(context.device(), target.fence), "vkResetFences(serialize submit)");
        completedSerial = Math.max(completedSerial, target.serial);
        target.inFlight = false;
        device.completeSubmit(target.batch);
        target.batch = null;
        readPassGpuTimes(index);
    }

    /**
     * Returns a scratch allocation of at least {@code bytes}, reused across calls.
     *
     * <p>Host-visible device memory is typically write-combined, where scattered narrow reads are far
     * more expensive than one sequential bulk copy. Callers that need to inspect such memory copy the
     * whole range here first and read from the result, which is ordinary cached memory. Grows
     * monotonically so the render loop performs no allocation once warm.
     */
    long readbackScratch(int bytes) {
        if (bytes > readbackScratchBytes) {
            int capacity = Math.max(bytes, Math.max(readbackScratchBytes * 2, 4096));
            long grown = MemoryUtil.nmemAlignedAlloc(64, capacity);
            if (grown == NULL) throw new IllegalStateException("Out of memory growing readback scratch");
            if (readbackScratch != NULL) MemoryUtil.nmemAlignedFree(readbackScratch);
            readbackScratch = grown;
            readbackScratchBytes = capacity;
        }
        return readbackScratch;
    }

    /**
     * Waits for a submit fence, logging rather than throwing when it takes a long while. A fence can
     * genuinely need seconds on a thermally throttled phone, and turning a slow frame into an exception
     * kills the game over it. The wait keeps going instead, so a real hang still shows up — as a hang
     * with a log line, which is what it is.
     */
    /**
     * Reports a lost device together with what was in flight when it was noticed. The loss itself always
     * happened earlier — a wait is only where the backend finds out — so the only usable record is this:
     * which wait noticed, and which submissions were still running at that moment. Without it the crash
     * report says nothing about where to look, which is exactly what the first occurrence was like.
     */
    private void logDeviceLost(String what, long serial) {
        StringBuilder inFlight = new StringBuilder();
        for (SubmitSlot other : slots) {
            if (other != null && other.inFlight) {
                if (inFlight.length() > 0) inFlight.append(", ");
                inFlight.append(other.serial);
            }
        }
        LOGGER.log(System.Logger.Level.ERROR, "VK_ERROR_DEVICE_LOST at " + what
                + (serial >= 0 ? " (serial=" + serial + ")" : "")
                + ": completed=" + completedSerial + ", recording=" + recordingSerial
                + ", in flight=[" + inFlight + "]. The device was already lost before this call; those are"
                + " the submissions that were running when it happened.");
    }

    private void awaitFence(long fence, String what) {
        while (true) {
            int result = vkWaitForFences(context.device(), fence, true, 5_000_000_000L);
            if (result == VK_SUCCESS) return;
            if (result != VK_TIMEOUT) {
                if (result == VK_ERROR_DEVICE_LOST) logDeviceLost(what, -1);
                check(result, what);
                return;
            }
            LOGGER.log(System.Logger.Level.WARNING, what
                    + LavaFlowLog.t(" 已等超过 5 秒（GPU 可能被降频或卡住），继续等",
                            " has waited over 5 s (GPU may be throttled or stuck); still waiting"));
        }
    }

    void destroy() {
        if (destroyed) return;
        if (renderPassOpen) submitRenderPass();
        destroyed = true;
        passPool.clear();
        if (readbackScratch != NULL) {
            MemoryUtil.nmemAlignedFree(readbackScratch);
            readbackScratch = NULL;
            readbackScratchBytes = 0;
        }
        for (SubmitSlot submitSlot : slots) {
            if (submitSlot == null) continue;
            if (submitSlot.inFlight) {
                awaitFence(submitSlot.fence, "vkWaitForFences(destroy)");
                device.completeSubmit(submitSlot.batch);
                submitSlot.batch = null;
            }
            submitSlot.transientMemory.destroy();
            vkDestroyFence(context.device(), submitSlot.fence, null);
        }
        for (SubmitSlot submitSlot : slots) {
            if (submitSlot != null) {
                vkFreeCommandBuffers(context.device(), context.commandPool(), submitSlot.commandBuffer);
            }
        }
        if (timestampPool != 0) {
            vkDestroyQueryPool(context.device(), timestampPool, null);
            timestampPool = 0;
        }
        if (passTimestampPool != 0) {
            vkDestroyQueryPool(context.device(), passTimestampPool, null);
            passTimestampPool = 0;
        }
        commandBuffer = null;
    }

    @Override public TransientMemory transientMemory() { return transientMemory; }
    @Override public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
        if (renderPassOpen) {
            // 把"哪一份没关、现在又要开哪一份"直接说出来：这类崩溃在游戏侧只报一句
            // "Close the existing render pass before creating a new one"，看不到通道名。
            IllegalStateException leak = new IllegalStateException("A render pass is already open: "
                    + (activeRenderPass == null ? "?" : activeRenderPass.passLabel()));
            System.err.println("[lavaflow] " + LavaFlowLog.t("通道泄漏: 已开=", "render pass leak: open=")
                    + (activeRenderPass == null ? "?" : activeRenderPass.passLabel()));
            leak.printStackTrace();
            throw leak;
        }
        flushBufferWriteBarrier();
        // 通道外积压的转换和屏障必须在这里落地，不能留到 submit() 末尾。
        //
        // 原因：顶点/间接参数是用 vkCmdCopyBuffer 写进去的，那是 TRANSFER 阶段；而通道内的
        // 屏障受子依赖约束，srcStageMask 只能是图形阶段（VUID 00837/00838），等不到 TRANSFER。
        // 唯一能覆盖 TRANSFER 的位置就在通道之外。放在这里时 renderPassOpen 还是 false，合法。
        //
        // 若留到 submit()：屏障会排在通道之后，通道内的 draw 早已读过还没 make available 的
        // 顶点——真机表现就是个别三角形被拉长（水面/半透明表面最明显）。Out 屏障用的
        // srcStageMask=BOTTOM_OF_PIPE 展开后含 TRANSFER，dstStageMask 是 VERTEX|FRAGMENT，
        // 放在通道前正好构成完整依赖。
        try (MemoryStack stack = stackPush()) { flushPendingBarriersOut(stack); }
        renderPassOpen = true;
        LavaFlowRenderPass recycled = passPool.pollFirst();
        activeRenderPass = recycled == null ? new LavaFlowRenderPass(this, descriptor) : recycled.reset(descriptor);
        return activeRenderPass;
    }

    /** 这张深度图有没有一笔推迟下来的清屏在等通道。 */
    boolean hasPendingDepthClear(LavaFlowGpuTexture texture) { return pendingDepthClears.containsKey(texture); }

    /** 取走这笔待办清屏；返回 null 表示没有。 */
    Double takePendingDepthClear(LavaFlowGpuTexture texture) { return pendingDepthClears.remove(texture); }

    /** 通道用不上这笔清屏时的退路：按旧写法立刻清掉（此时还没开通道，转换是合法的）。 */
    void flushPendingDepthClear(LavaFlowGpuTexture texture) {
        Double value = pendingDepthClears.remove(texture);
        if (value != null) clearDepthImmediate(texture, value);
    }

    /** 一份 pass 录完了，对象交回池子，下一个通道直接 reset 复用。 */
    /** 通道结束时问一句：能不能先不结束、留给下一份同附件通道接着画。 */
    boolean closePassForMerge(boolean dynamic, long renderPass, long framebuffer,
                              int x, int y, int width, int height, boolean allStored, String label) {
        lastMergeLabel = label; lastMergeRenderPass = renderPass; lastMergeFramebuffer = framebuffer;
        lastMergeX = x; lastMergeY = y; lastMergeW = width; lastMergeH = height;
        lastMergeDynamic = dynamic; lastMergeStored = allStored;
        if (!PASS_MERGE || dynamic || !allStored || !mergeable(label)) {
            if (LavaFlowLog.MERGE_CANDIDATES && mergeDeferNotes.add("skip:" + label)) {
                LavaFlowLog.mergeOnce("[lavaflow:merge-defer-skip] " + label + " dyn=" + dynamic + " stored=" + allStored + " wl=" + mergeable(label));
            }
            endPassNow(); return false;
        }
        if (LavaFlowLog.MERGE_CANDIDATES && mergeDeferNotes.add("defer:" + label)) {
            LavaFlowLog.mergeOnce("[lavaflow:merge-defer] " + label
                    + LavaFlowLog.t(" 结束时先不结束（等下一份同附件通道）", " deferred: waiting for the next pass"));
        }
        pendingPassEnd = true; pendingPassDynamic = dynamic; pendingRenderPass = renderPass;
        pendingFramebuffer = framebuffer; pendingX = x; pendingY = y; pendingW = width; pendingH = height;
        pendingLabel = label;
        return true;
    }

    /**
     * 候选对诊断：与刚结束的上一份同 renderPass/framebuffer/区域、上一份全 STORE、当前不带清屏、
     * 且两边都不在白名单里时，报一次"这一对也许能合并"。只报告；要试就把标签写进
     * -Dlavaflow.passMergeLabels 做 A/B。
     */
    void noteMergeCandidate(boolean dynamic, long renderPass, long framebuffer,
                            int x, int y, int width, int height, String label, boolean hasClears) {
        if (!PASS_MERGE || !LavaFlowLog.MERGE_CANDIDATES || dynamic != lastMergeDynamic || renderPass != lastMergeRenderPass
                || framebuffer != lastMergeFramebuffer || x != lastMergeX || y != lastMergeY
                || width != lastMergeW || height != lastMergeH || !lastMergeStored || hasClears
                || label.equals(lastMergeLabel)
                || mergeable(label) || mergeable(lastMergeLabel)) return;
        String pair = lastMergeLabel + "->" + label;
        if (mergeCandidatesReported.add(pair)) {
            LavaFlowLog.mergeOnce("[lavaflow:merge-candidate] " + pair
                    + LavaFlowLog.t(" 同附件同区域、下一份无清屏（仅形状上可合；"
                                    + "下一份若采样上一份写过的附件，合了会被采样交接立刻拆开，等于白合）",
                            " shares attachments and area, next pass has no clears"
                                    + " (shape only; if the next pass samples what the previous one wrote,"
                                    + " merging gains nothing — the sampled handoff splits it right back)"));
        }
    }

    /** 下一份通道开始前问一句：能直接接着上一个通道画吗（不结束、不重开）。 */
    boolean resumeIntoPass(boolean dynamic, long renderPass, long framebuffer,
                           int x, int y, int width, int height, String label, boolean nextHasClears) {
        if (!pendingPassEnd) return false;
        boolean same = dynamic == pendingPassDynamic && renderPass == pendingRenderPass
                && framebuffer == pendingFramebuffer && x == pendingX && y == pendingY
                && width == pendingW && height == pendingH && !nextHasClears
                && (mergeable(label) || mergeable(pendingLabel))
                && !label.equals(pendingLabel);
        if (same) {
            pendingPassEnd = false;
            LavaFlowFrameStats.mergeTaken();
            String pair = pendingLabel + " -> " + label;
            if (mergePairsLogged.add(pair)) {
                LavaFlowLog.mergeOnce("[lavaflow:merge] " + pair
                        + LavaFlowLog.t(" 合上（同一份通道内续画）", " merged (continued inside the same pass)"));
            }
            return true;
        }
        if (LavaFlowLog.MERGE_CANDIDATES) {
            String why = dynamic != pendingPassDynamic ? "dynamic"
                    : renderPass != pendingRenderPass ? "renderPass"
                    : framebuffer != pendingFramebuffer ? "framebuffer"
                    : (x != pendingX || y != pendingY || width != pendingW || height != pendingH) ? "area"
                    : nextHasClears ? "clears"
                    : label.equals(pendingLabel) ? "same-label"
                    : !(mergeable(label) || mergeable(pendingLabel)) ? "whitelist" : "?";
            if (mergeDeferNotes.add("resume-fail:" + why + ":" + pendingLabel + "->" + label)) {
                LavaFlowLog.mergeOnce("[lavaflow:merge-skip] " + pendingLabel + " -> " + label
                        + " 接不上：" + why + " (renderPass=" + Long.toHexString(renderPass)
                        + " vs " + Long.toHexString(pendingRenderPass)
                        + ", fb=" + Long.toHexString(framebuffer) + " vs " + Long.toHexString(pendingFramebuffer) + ")");
            }
        }
        // 不能先清 pendingPassEnd 再调 endPassNow：它开头就检查该标志，清早了通道根本不会结束，
        // 下一份 vkCmdBeginRenderPass 就录在还开着的通道里。让 endPassNow 自己清。
        endPassNow();
        return false;
    }

    /** 真正结束挂起的那份通道；布局转换、提交之前都必须先调。 */
    void deferTimedPass(int pass) {
        if (pendingPassTimed < 0) pendingPassTimed = pass;
    }

    /**
     * 通道外限定的命令（拷贝、清屏、查询 reset、写时间戳）录进命令流之前必须先收尾。
     *
     * <p>通道合并会把上一份通道的结束推迟（{@code pendingPassEnd}，{@code renderPassOpen} 仍然为真），
     * 这时若把这些命令照常录进去，它们就落在还开着的渲染通道里：vkCmdCopyBuffer / CopyBufferToImage /
     * ClearColorImage / ResetQueryPool / WriteTimestamp 都不许出现在通道内 —— 验证层会报，
     * 真机上表现为 vkWaitForFences 返回 VK_ERROR_DEVICE_LOST（2026-12-14 全量放开白名单时就是这样）。
     * 所以凡是不属于绘制的入口，开头先调这一句。
     */
    private void closeDeferredPass(String op) {
        if (pendingPassEnd && LavaFlowLog.MERGE_CANDIDATES) {
            LavaFlowLog.mergeOnce("[lavaflow:merge-kill] 挂起的 " + pendingLabel + " 被 " + op + " 收掉");
        }
        if (pendingPassEnd) endPassNow();
    }

    void endPassNow() {
        if (!pendingPassEnd) return;
        boolean wasDynamic = pendingPassDynamic;
        pendingPassEnd = false;
        if (wasDynamic) {
            // 1.3 核心设备的 KHR 别名没被解析（没启用那个扩展），必须走核心入口。
            if (context.core13()) org.lwjgl.vulkan.VK13.vkCmdEndRendering(commandBuffer);
            else org.lwjgl.vulkan.KHRDynamicRendering.vkCmdEndRenderingKHR(commandBuffer);
            // Note: swapchain image layout is tracked separately in LavaFlowGpuSurface.swapchainImageLayouts
            // The offscreen render target (colorViews[0]) does not transition to PRESENT_SRC;
            // blitFromTexture handles the swapchain transition.
        } else {
            vkCmdEndRenderPass(commandBuffer);
        }
        // After the render pass ends, we can now safely flush in-pass barriers.
        try (MemoryStack stack = stackPush()) { flushPendingBarriersInAtEnd(stack); }
        // 通道真正结束了，现在才允许写时间戳（vkCmdWriteTimestamp 只许在通道外）。
        if (pendingPassTimed >= 0) {
            int pass = pendingPassTimed;
            pendingPassTimed = -1;
            endTimedPass(pass);
        }
    }

    void releasePass(LavaFlowRenderPass pass) {
        if (!destroyed) passPool.addFirst(pass);
    }
    @Override public void submitRenderPass() {
        if (renderPassOpen) {
            renderPassOpen = false;
            LavaFlowRenderPass pass = activeRenderPass;
            activeRenderPass = null;
            try {
                pass.end();
            } catch (Throwable failure) {
                // 结束通道时抛出去，游戏侧那层包装就不会清自己的状态，下一次开通道就会报
                // "Close the existing render pass" —— 真正的原因在这里，必须留痕。
                System.err.println("[lavaflow] " + LavaFlowLog.t("结束通道失败: ", "ending the render pass failed: ")
                        + pass.passLabel());
                failure.printStackTrace();
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw new IllegalStateException("结束通道失败: " + pass.passLabel(), failure);
            }
        }
    }

    void markRenderPassClosed() { renderPassOpen = false; }

    boolean renderPassOpen() { return renderPassOpen; }

    /** 唯一的布局转换入口：统计、记录屏障、设置 pendingLayout（真正提交屏障时 commit）。 */
    void transitionTo(LavaFlowGpuTexture texture, int targetLayout) {
        // 已销毁的纹理不再入队：它可能是在转换之后、屏障真正发出之前被关掉的（切画质、关世界、
        // 单测的回收阶段都是这个形状），那样的屏障会引用一张失效的 VkImage。
        // 验证层的原话：pImageMemoryBarriers[i].image Invalid VkImage Object。
        if (texture.isClosed()) return;
        // 只在真要转换时才结束挂起的通道。以前 endPassNow() 放在判等之前，于是每份通道
        // 开始时 ensureBegun 对颜色/深度/采样纹理各探一次 transitionTo（布局本来就一致），
        // 每探一次就把通道合并挂起的那份通道强行结束了 —— 合并永远合不上，且没有日志：
        // 真机 2026-12-17 的症状是 [lavaflow:merge-defer] 有、[lavaflow:merge-skip] 一条没有。
        if (texture.effectiveLayout() == targetLayout) return;
        int requestedFrom = texture.effectiveLayout();
        // 反向布局转换在排队期互相抵消（26.3 1019a29 / 26.2 ee093c7 同源）：队里还压着
        // 这条纹理 A->B、这次要求 B->A 时，撤掉那条未落地的转换。必须在 endPassNow() 之前抵消：
        // 否则凭空发一对往返屏障，而 endPassNow() 先把挂起的通道收掉，合并被不需要的转换挡死。
        for (int i = pendingTransitionsOut.size() - 1; i >= 0; i--) {
            PendingTransition pending = pendingTransitionsOut.get(i);
            if (pending.texture != texture) continue;
            if (pending.sourceLayout == targetLayout && pending.targetLayout == requestedFrom) {
                pendingTransitionsOut.remove(i);
                int previousPending = -1;
                for (int j = pendingTransitionsOut.size() - 1; j >= 0; j--) {
                    PendingTransition earlier = pendingTransitionsOut.get(j);
                    if (earlier.texture == texture) { previousPending = earlier.targetLayout; break; }
                }
                if (previousPending == -1) texture.cancelPendingLayout();
                else texture.pendingLayout(previousPending);
                LavaFlowFrameStats.layoutTransitionCanceled(texture, pending.sourceLayout, pending.targetLayout);
                if (LavaFlowLog.MERGE_CANDIDATES) {
                    LavaFlowLog.mergeOnce("[lavaflow:merge-cancel] " + texture.getLabel() + " "
                            + layoutName(requestedFrom) + "->" + layoutName(targetLayout)
                            + " 与排队中的反向转换互相抵消（不发屏障）");
                }
                return;
            }
            // 同纹理有别的排队转换：先把队发掉，链式转换必须保持先后。
            try (MemoryStack stack = stackPush()) { flushPendingBarriersOut(stack); }
            break;
        }
        endPassNow();
        int sourceLayout = texture.effectiveLayout();
        if (sourceLayout == targetLayout) return;
        LavaFlowFrameStats.layoutTransition(texture, sourceLayout, targetLayout);
        PendingTransition pt = new PendingTransition(texture, sourceLayout, targetLayout);
        if (renderPassOpen) {
            pendingTransitionsIn.add(pt);
        } else {
            pendingTransitionsOut.add(pt);
        }
        texture.pendingLayout(targetLayout);
    }

    @Override public void clearColorTexture(GpuTexture gpuTexture, Vector4fc color) {
        closeDeferredPass("clearColorTexture");
        LavaFlowGpuTexture texture = texture(gpuTexture);
        if (renderPassOpen && !warnedClearInsidePass) {
            warnedClearInsidePass = true;
            LOGGER.log(System.Logger.Level.WARNING,
                    "clearColorTexture called while a render pass is open: its layout transition "
                    + "queues into the in-pass list and the clear would run in the old layout. "
                    + "The caller has to end the pass first.");
        }
        try (MemoryStack stack = stackPush()) {
            int previous = texture.effectiveLayout();
            boolean keepLayout = LavaFlowVk.clearGen() && previous == VK_IMAGE_LAYOUT_GENERAL;
            if (!keepLayout) {
                transitionTo(texture, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
                // transitionTo 只是排队，真正发屏障要等 flushPendingBarriersOut。清屏命令一旦跑在
                // 旧布局上，驱动直接丢弃这条清除 —— 内容没清、也不报错。所以先把转换逼出来。
                flushPendingBarriersOut(stack);
            }
            VkClearColorValue clear = VkClearColorValue.calloc(stack).float32(stack.floats(color.x(), color.y(), color.z(), color.w()));
            VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(texture.getMipLevels()).baseArrayLayer(0).layerCount(texture.getDepthOrLayers());
            vkCmdClearColorImage(commandBuffer, texture.handle(),
                    keepLayout ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range);
            if (!keepLayout) {
                restoreAfterClear(texture, previous);
                // 同理反过来：恢复布局的屏障必须在清除之后发，否则后面的绘制读到的是没清的内容。
                flushPendingBarriersOut(stack);
            }
        }
    }
    @Override public void clearColorAndDepthTextures(GpuTexture color, Vector4fc value, GpuTexture depth, double depthValue) {
        clearColorTexture(color, value); clearDepthTexture(depth, depthValue);
    }
    @Override public void clearDepthTexture(GpuTexture gpuTexture, double value) {
        LavaFlowGpuTexture texture = texture(gpuTexture);
        // 合并挂起时（上一份通道只是推迟结束），如果挂起通道的深度附件正是这张图，就在通道里用
        // vkCmdClearAttachments 清：对当前渲染通道的深度附件合法，语义不变（颜色保留、深度置 value），
        // 而合并不被收掉，省掉一次"结束通道+重开通道"的边界。
        if (MERGE_ACROSS_DEPTH_CLEAR && pendingPassEnd && !pendingPassDynamic && lastDepthAttachment != 0L
                && texture.handle() == lastDepthAttachment
                // 清屏语义是整张深度图：挂起通道的渲染区域必须正好覆盖它，否则被裁掉的部分会留旧值。
                && pendingX == 0 && pendingY == 0
                && pendingW == texture.getWidth(0) && pendingH == texture.getHeight(0)) {
            clearDepthInsidePendingPass(texture, value);
            return;
        }
        if (LavaFlowLog.MERGE_CANDIDATES) {
            LavaFlowLog.mergeOnce("[lavaflow:merge-miss] 深度清屏 " + texture.getLabel() + " 不收挂起合并："
                    + (!MERGE_ACROSS_DEPTH_CLEAR ? "开关关"
                    : !pendingPassEnd ? "没有挂起通道"
                    : pendingPassDynamic ? "挂起的是动态渲染通道"
                    : lastDepthAttachment == 0L ? "挂起通道没有深度附件"
                    : texture.handle() != lastDepthAttachment
                            ? "不是挂起通道的深度（0x" + Long.toHexString(texture.handle())
                                    + " vs 0x" + Long.toHexString(lastDepthAttachment) + "）"
                    : "渲染区域 " + pendingW + "x" + pendingH + " 不等于深度图 "
                            + texture.getWidth(0) + "x" + texture.getHeight(0)));
        }
        closeDeferredPass("clearDepthTexture");
        // 能当渲染目标的深度图（主深度就是）一律推迟到它那个通道开头就地清：
        // legacy 通道是 DONT_CARE + vkCmdClearAttachments，动态渲染是 loadOp，两种都省掉
        // 两次整图布局转换。以前这条只给 dynamicRendering 开着，于是本机
        // （dynamicRendering=false）每帧两次清深度全走 TRANSFER_DST：一次全屏写 +
        // 两条屏障，白白付掉。其余（例如清完要采样、不当附件的图）仍按旧写法立即清。
        if ((texture.usage() & GpuTexture.USAGE_RENDER_ATTACHMENT) != 0) {
            pendingDepthClears.put(texture, value);
            return;
        }
        clearDepthImmediate(texture, value);
    }

    /** 同一帧内同一张深度图第二次清屏的跳过开关（-Dlavaflow.noSkipRepeatDepthClear=true 退回）。 */
    private static final boolean SKIP_REPEAT_DEPTH_CLEAR = !Boolean.getBoolean("lavaflow.noSkipRepeatDepthClear");
    private long lastDepthCleared;
    /**
     * 上次清屏之后有没有开过渲染通道。
     *
     * <p>这个跳过优化必须知道"两次清之间到底有没有人往这张深度图里写过"。原先的假设是
     * "第二次清之前它只当过附件写过、之后没东西读它"——但真正的情况正好相反：Minecraft 每帧
     * 清两次同一张主深度图，一次在帧开始（世界），一次在<b>画第一人称手臂之前</b>
     * （GameRenderer 里 clearDepthTexture(depth, 0.0) 紧接着 renderItemInHand）。两次之间整
     * 个世界都画完了，深度图里塞满了世界几何；第二次清正是让手臂永远显示在最前面的那一步。
     *
     * <p>跳过它，手臂就拿世界的深度去做深度测试，近处的方块会在手臂上切出一道口子 —— 真机上
     * 就是"手臂被方块穿过"。
     */
    private long depthClearPassEpoch;

    /** 在挂起的（还开着的）通道里清深度，合并不收。清屏区域用挂起通道自己的渲染区域。 */
    private void clearDepthInsidePendingPass(LavaFlowGpuTexture texture, double value) {
        if (SKIP_REPEAT_DEPTH_CLEAR && lastDepthCleared == texture.handle()
                && depthClearPassEpoch == renderPassEpoch) {
            return;
        }
        try (MemoryStack stack = stackPush()) {
            VkClearRect.Buffer rect = VkClearRect.calloc(1, stack).baseArrayLayer(0).layerCount(1);
            rect.rect().offset().set(pendingX, pendingY);
            rect.rect().extent().set(pendingW, pendingH);
            VkClearAttachment.Buffer attachments = VkClearAttachment.calloc(1, stack);
            attachments.get(0).aspectMask(LavaFlowVk.aspect(texture.getFormat()));
            attachments.get(0).clearValue().depthStencil().depth((float) value).stencil(0);
            vkCmdClearAttachments(commandBuffer, attachments, rect);
        }
        lastDepthCleared = texture.handle();
        depthClearPassEpoch = renderPassEpoch;
        if (LavaFlowLog.MERGE_CANDIDATES && mergeKeepNotes.add("keep:" + pendingLabel)) {
            LavaFlowLog.mergeOnce("[lavaflow:merge-keep] 挂起的 " + pendingLabel + " 的深度清屏改为通道内清，合并不收");
        }
    }

    /** 旧的清深度写法：转到 TRANSFER_DST 清掉，再回到清之前的布局。 */
    void clearDepthImmediate(LavaFlowGpuTexture texture, double value) {
        // 只有在"上次清完之后没有任何通道开过"时才跳过：那种情况下这张深度确实没人写过。
        // 中间只要开过通道（世界、实体、粒子任何一样），深度里就有新的内容，这一清必须发。
        if (SKIP_REPEAT_DEPTH_CLEAR && lastDepthCleared == texture.handle()
                && depthClearPassEpoch == renderPassEpoch) return;
        lastDepthCleared = texture.handle();
        depthClearPassEpoch = renderPassEpoch;
        try (MemoryStack stack = stackPush()) {
            int previous = texture.effectiveLayout();
            boolean keepLayout = LavaFlowVk.clearGen() && previous == VK_IMAGE_LAYOUT_GENERAL;
            if (!keepLayout) transitionTo(texture, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            // 见 clearColorTexture：不立刻发屏障，清除就落在旧布局上，Mali（19.0.0）静默丢弃。
            // 真机证据（2026-11-23）：游戏每帧画手臂前清主深度，这一清从未生效过 —— 深度里
            // 始终是世界几何，手臂通道 depth load=load，于是手臂被方块切穿。
            flushPendingBarriersOut(stack);
            VkClearDepthStencilValue clear = VkClearDepthStencilValue.calloc(stack).depth((float)value).stencil(0);
            VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack).aspectMask(LavaFlowVk.aspect(texture.getFormat()))
                    .baseMipLevel(0).levelCount(texture.getMipLevels()).baseArrayLayer(0).layerCount(texture.getDepthOrLayers());
            vkCmdClearDepthStencilImage(commandBuffer, texture.handle(),
                    keepLayout ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range);
            if (!keepLayout) {
                restoreAfterClear(texture, previous);
                flushPendingBarriersOut(stack);
            }
        }
    }

    @Override public void clearStencilTexture(GpuTexture gpuTexture, byte value) {
        closeDeferredPass("clearStencilTexture");
        LavaFlowGpuTexture texture = texture(gpuTexture);
        try (MemoryStack stack = stackPush()) {
            int previous = texture.effectiveLayout();
            boolean keepLayout = LavaFlowVk.clearGen() && previous == VK_IMAGE_LAYOUT_GENERAL;
            if (!keepLayout) {
                transitionTo(texture, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
                flushPendingBarriersOut(stack);   // 同 clearColorTexture
            }
            // 只清 stencil 面（aspect = STENCIL），depth 字段此时被驱动忽略；官方 Vulkan 后端也是
            // 只填 stencil、只声明 STENCIL aspect。
            VkClearDepthStencilValue clear = VkClearDepthStencilValue.calloc(stack).depth(0f).stencil(value & 0xFF);
            VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_STENCIL_BIT)
                    .baseMipLevel(0).levelCount(texture.getMipLevels()).baseArrayLayer(0).layerCount(texture.getDepthOrLayers());
            vkCmdClearDepthStencilImage(commandBuffer, texture.handle(),
                    keepLayout ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range);
            if (!keepLayout) {
                restoreAfterClear(texture, previous);
                flushPendingBarriersOut(stack);
            }
        }
    }

    /**
     * {@code -Dlavaflow.forceIndirectExpand=true}：间接参数不走设备拷贝，直接写进它自己的常驻映射，
     * 于是主机副本始终为准、绘制时可以在 CPU 上把参数读出来，全部展开成普通绘制。
     *
     * <p>用途是判定，不是长期方案：26.4-snapshot-10 把地形改成 indirect 绘制之后，同一个 0.1.6 制品
     * 在 snapshot-8 正常、到 snapshot-10 闪。打开这个开关，整帧里就不再有 DRAW_INDIRECT —— 画面要是
     * 恢复正常，那闪就钉在这条路径上；要是照样闪，indirect 就被排除，方向得换。
     */
    private static final boolean FORCE_INDIRECT_EXPAND = Boolean.getBoolean("lavaflow.forceIndirectExpand");

    @Override public void writeToBuffer(GpuBufferSlice destination, ByteBuffer source) {
        long size = source.remaining();
        if (size == 0) return;
        if (size > destination.length()) throw new IllegalArgumentException("Destination buffer slice is too small");
        if (FORCE_INDIRECT_EXPAND && destination.buffer() instanceof LavaFlowGpuBuffer params
                && (params.usage() & GpuBuffer.USAGE_INDIRECT_PARAMETERS) != 0
                && params.writeMappedIfAvailable(destination.offset(), source)) {
            // 字节已经落在 GPU 读的同一块内存里，主机副本为准；没有设备拷贝，也就没有要等的 TRANSFER。
            return;
        }
        // directWrites（默认开，-Dlavaflow.directWrites=false 关）：MAP_WRITE 的缓冲和 uniform
        // 缓冲（Minecraft 的 GlobalSettingsUniform / ProjectionMatrixBuffer 每帧重写它们，但没标
        // MAP_WRITE）直接写进常驻映射，省掉 staging → vkCmdCopyBuffer → 全局屏障这三步。只在通道外可行，
        // 通道内写常驻内存虽然不犯 Vulkan 的规，但同一块区域可能正被本帧更早的绘读取，
        // 那种情况留给默认路径（拷贝 + WAR 屏障）。
        if (destination.buffer() instanceof LavaFlowGpuBuffer shape) {
            LavaFlowFrameStats.uploadShape((shape.usage() & GpuBuffer.USAGE_MAP_WRITE) != 0,
                    shape.hostVisible(), !renderPassOpen, size);
        }
        if (LavaFlowSync.DIRECT_WRITES && !renderPassOpen
                && destination.buffer() instanceof LavaFlowGpuBuffer mapped
                && (mapped.usage() & (GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_UNIFORM)) != 0
                && directWriteReady(mapped)
                && mapped.writeMappedIfAvailable(destination.offset(), source)) {
            LavaFlowFrameStats.bufferUploaded(size);
            LavaFlowFrameStats.directWriteRecorded();
            return;
        }
        // 自检交给 copyToBuffer 那一侧做：它读的是暂存区里即将被拷走的同一段字节。以前两头都扫，
        // 同一份顶点数据每笔上传被解析两遍，而区块网格的上传正在热路径上。
        LavaFlowFrameStats.bufferUploaded(size);
        GpuBufferSlice staging = transientMemory.uploadStaging(source, 1);
        copyToBuffer(staging, destination.slice(0, size), "writeToBuffer");
    }
    /**
     * uniform 缓冲不是 Minecraft 的环形缓冲，每帧重写同一块内存，不能像 MAP_WRITE 那样随时直写：
     * 有在飞提交时 GPU 可能还在读旧内容（跨帧 WAR），本帧已经录过使用它的命令时直写会改写
     * 更早命令看到的数据（帧内顺序）。任一条件成立就回落拷贝路径，由队列顺序和 WAR 屏障保证。
     */
    private boolean directWriteReady(LavaFlowGpuBuffer target) {
        if ((target.usage() & GpuBuffer.USAGE_MAP_WRITE) != 0) return true;
        if (touchedBuffersThisRecording.contains(target.handle())) return false;
        for (SubmitSlot other : slots) if (other.inFlight) return false;
        return true;
    }

    /** 登记一块缓冲本帧已被录进命令（描述符、顶点/索引、间接参数、拷贝）。 */
    void noteBufferTouched(long handle) {
        if (handle != 0) touchedBuffersThisRecording.add(handle);
    }

    @Override public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice destination) {
        copyToBuffer(source, destination, "copyToBuffer");
    }

    /**
     * @param origin 记进诊断日志的来源名：{@code writeToBuffer} 会走到这里做实际拷贝，日志里要能分清
     *               是主机写入还是纯拷贝。
     */
    private void copyToBuffer(GpuBufferSlice source, GpuBufferSlice destination, String origin) {
        // 挂起的通道还没录 vkCmdEndRenderPass，vkCmdCopyBuffer 不许出现在渲染通道内（见上面
        // closeDeferredPass 的注释：验证层会报，真机表现为 VK_ERROR_DEVICE_LOST）。97e1c1f
        // 去掉这一句会把拷贝落进还开着的通道；合并救不回来可以再查挂起原因，非法录制不能留。
        closeDeferredPass("copyToBuffer");
        if (source.length() > destination.length()) throw new IllegalArgumentException("Destination buffer slice is too small");
        noteBufferTouched(buffer(source).handle());
        noteBufferTouched(buffer(destination).handle());
        if (!LavaFlowSync.NARROW_BARRIER && !LavaFlowSync.COPY_BARRIER_EAGER) {
            long sourceHandle = buffer(source).handle();
            long destinationHandle = buffer(destination).handle();
            // 连续拷贝整段只需要一条屏障：只有这笔真的会读到刚写过的东西（同缓冲、或源/目标在
            // 本段里已经写过）时，才先把账落成屏障。
            if (sourceHandle == destinationHandle || recentlyWrittenBuffers.contains(sourceHandle)
                    || recentlyWrittenBuffers.contains(destinationHandle)) {
                flushBufferWriteBarrier();
            }
        }
        try (MemoryStack stack = stackPush()) {
            // WAR：这块目标缓冲可能刚被上一帧（或本帧更早）的绘制读过，而区块重建会把新数据写进
            // 同一片区域。写必须等那些读结束 —— 同一队列只是按序提交，执行可以重叠。缺这一条时，
            // 还在跑的旧 draw 会读到被踩掉一半的新数据，真机表现就是个别三角形被拉得极远，
            // 而且只在移动、区块重建时出现（静止时没有新分配、没有区域重用）。
            //
            // 每帧每块缓冲只要一次：之后同帧内的拷贝都排在这条屏障后面，受同一个顺序约束。
            // 只在通道外发：通道内 ALL_COMMANDS 非法（VUID-vkCmdPipelineBarrier-None-07892 只允许
            // 图形阶段），TRANSFER 也不是图形阶段，所以通道内没有合法写法表达"等上一批读结束"。
            // 通道内录拷贝本身就少见（本机 dynamicRendering=false 时主要走通道外的上传路径），
            // 这一格暂时留着，详见 LavaFlowSync.COPY_WAR_BARRIER。
            if (LavaFlowSync.COPY_WAR_BARRIER && !renderPassOpen && !warBarrierDoneThisFrame) {
                warBarrierDoneThisFrame = true;
                globalBarrier(stack);
                LavaFlowFrameStats.barrierRecorded();
            }
            VkBufferCopy.Buffer copy = VkBufferCopy.calloc(1, stack).srcOffset(source.offset())
                    .dstOffset(destination.offset()).size(source.length());
            vkCmdCopyBuffer(commandBuffer, buffer(source).handle(), buffer(destination).handle(), copy);
            // copy 只是记录，录制时目标的主机内存还是旧内容：不能再用主机捷径读它。
            if (destination.buffer() instanceof LavaFlowGpuBuffer written) written.markGpuWritten();
            // 诊断：源若是已映射的（transient staging 就是），直接读它即将被拷走的那段字节查一次。
            if (source.buffer() instanceof LavaFlowGpuBuffer readback) {
                ByteBuffer bytes = readback.mappedView(source.offset(), source.length());
                if (bytes != null) {
                    LavaFlowDataWatch.onUpload(origin, destination.buffer().usage(),
                            destination.buffer(), destination.offset(), bytes);
                }
            }
            if (LavaFlowSync.NARROW_BARRIER) {
                // 旧写法，留作对照：按目标缓冲的用途位推出 dst stage/access，并限定在那一段字节上。
                int usage = destination.buffer().usage();
                int destinationStages = bufferDestinationStages(usage);
                int destinationAccess = bufferDestinationAccess(usage);
                VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(1, stack).sType$Default()
                        .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(destinationAccess)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .buffer(buffer(destination).handle()).offset(destination.offset()).size(source.length());
                pipelineBarrier(VK_PIPELINE_STAGE_TRANSFER_BIT, destinationStages, stack,
                        null, barrier, null);
            } else if (LavaFlowSync.COPY_BARRIER_EAGER && !renderPassOpen) {
                // 4c0a957 的写法：每笔拷贝后立刻一条官方全局屏障。不推断、不记账、不延迟。
                // 通道外的 ALL_COMMANDS 合法；通道内不许用它（VUID 07892 只允许图形阶段），
                // 那种情况由 LavaFlowRenderPass.flushPendingBufferBarrier 拆通道后在通道外发。
                memoryBarrier(stack);
            } else {
                // 延迟发：只记一笔"这个缓冲被写过"，等下一个落账点再发。
                // 真机 A/B 证明窄屏障会漏同步，画面表现为半透明表面的几何扭曲，见 LavaFlowSync 的说明。
                noteBufferWritten(destination);
            }
        }
    }
    @Override public void writeToTexture(GpuTexture target, ByteBuffer source, int mip, int layer, int x, int y, int width, int height) {
        // 复用 transient 的映射 staging，而不是为每次上传单独建一个 buffer。资源重载和进世界时贴图
        // 是成批上传的，原写法每张都要走一遍 vkCreateBuffer → vkAllocateMemory → map/copy/unmap，
        // 提交之后再 vkDestroyBuffer + vkFreeMemory。staging 块本身就是 ALL_GPU_USAGES | MAP_WRITE，
        // 含 TRANSFER_SRC，且由槽位的 fence 保证在本帧提交完成前不会被回收。
        // 对齐取目标格式的 blockSize：VkBufferImageCopy.bufferOffset 必须是 texel block 的倍数。
        GpuBufferSlice staging = transientMemory.uploadStaging(source, target.getFormat().blockSize());
        copyBufferToTexture(staging, 0, 0, width, height, target, x, y, width, height, mip, layer);
    }
    @Override public void copyBufferToTexture(GpuBufferSlice source, int rowOffset, int imageOffset, int rowLength, int imageHeight, GpuTexture target, int x, int y, int width, int height, int mip, int layer) {
        closeDeferredPass("copyBufferToTexture");
        flushBufferWriteBarrier();
        LavaFlowGpuTexture texture = texture(target);
        int dstLayout = LavaFlowVk.copyDstLayout();
        transitionTo(texture, dstLayout);
        // 转换只是排队：拷贝命令按 dstLayout 录下去，屏障不先发就排在拷贝之后。默认 GENERAL
        // 多数时候是空操作所以看不出来，但新鲜纹理的 UNDEF->GENERAL 与回退模式的 TDST 都需要它。
        try (MemoryStack stack = stackPush()) { flushPendingBarriersOut(stack); }
        long offset = source.offset() + (long)(rowOffset + imageOffset * rowLength) * target.getFormat().blockSize();
        try (MemoryStack stack = stackPush()) {
            VkBufferImageCopy.Buffer copy = VkBufferImageCopy.calloc(1, stack).bufferOffset(offset)
                    .bufferRowLength(rowLength).bufferImageHeight(imageHeight);
            copy.imageSubresource().aspectMask(LavaFlowVk.aspect(target.getFormat())).mipLevel(mip).baseArrayLayer(layer).layerCount(1);
            copy.imageOffset().set(x, y, 0); copy.imageExtent().set(width, height, 1);
            vkCmdCopyBufferToImage(commandBuffer, buffer(source).handle(), texture.handle(), dstLayout, copy);
        }
        if ((target.usage() & GpuTexture.USAGE_TEXTURE_BINDING) != 0) {
            int sampled = LavaFlowVk.sampledLayout();
            if (dstLayout != sampled) transitionTo(texture, sampled);
        }
    }
    // 26.4 dropped both the Runnable callback and the whole-texture overload from CommandEncoderBackend:
    // a readback that needs to be waited on now goes through GpuFence (createFence), so there is nothing
    // left for the backend to notify. Only the rectangle form is still abstract.
    @Override public void copyTextureToBuffer(GpuTexture source, GpuBuffer target, long offset, int mip, int x, int y, int width, int height) {
        closeDeferredPass("copyTextureToBuffer");
        flushBufferWriteBarrier();
        LavaFlowGpuTexture texture = texture(source);
        boolean keepLayout = LavaFlowVk.clearGen() && texture.effectiveLayout() == VK_IMAGE_LAYOUT_GENERAL;
        if (!keepLayout) {
            transitionTo(texture, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            try (MemoryStack stack = stackPush()) { flushPendingBarriersOut(stack); }
        }
        try (MemoryStack stack = stackPush()) {
            VkBufferImageCopy.Buffer copy = VkBufferImageCopy.calloc(1, stack).bufferOffset(offset);
            copy.imageSubresource().aspectMask(LavaFlowVk.aspect(source.getFormat())).mipLevel(mip).baseArrayLayer(0).layerCount(1);
            copy.imageOffset().set(x, y, 0); copy.imageExtent().set(width, height, 1);
            vkCmdCopyImageToBuffer(commandBuffer, texture.handle(),
                    keepLayout ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    ((LavaFlowGpuBuffer)target).handle(), copy);
        }
        if (!keepLayout) restoreSampledLayout(texture);
    }
    @Override public void copyTextureToTexture(GpuTexture source, GpuTexture target, int mip, int targetX, int targetY, int sourceX, int sourceY, int width, int height) {
        closeDeferredPass("copyTextureToTexture");
        flushBufferWriteBarrier();
        LavaFlowGpuTexture src = texture(source), dst = texture(target);
        transitionTo(src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL); transitionTo(dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        try (MemoryStack stack = stackPush()) { flushPendingBarriersOut(stack); }
        try (MemoryStack stack = stackPush()) {
            VkImageCopy.Buffer copy = VkImageCopy.calloc(1, stack);
            copy.srcSubresource().aspectMask(LavaFlowVk.aspect(source.getFormat())).mipLevel(mip).baseArrayLayer(0).layerCount(1);
            copy.dstSubresource().aspectMask(LavaFlowVk.aspect(target.getFormat())).mipLevel(mip).baseArrayLayer(0).layerCount(1);
            copy.srcOffset().set(sourceX, sourceY, 0); copy.dstOffset().set(targetX, targetY, 0); copy.extent().set(width, height, 1);
            vkCmdCopyImage(commandBuffer, src.handle(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst.handle(),
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        }
        restoreSampledLayout(src);
        restoreSampledLayout(dst);
    }
    @Override public GpuFence createFence() { return new LavaFlowFence(this, recordingSerial); }

    boolean awaitSubmitCompletion(long serial, long timeout) {
        if (serial <= completedSerial) return true;
        if (serial >= recordingSerial) {
            if (timeout == 0) return false;
            throw new IllegalStateException("Cannot wait for work that has not been submitted");
        }
        for (SubmitSlot submitSlot : slots) {
            if (submitSlot.inFlight && submitSlot.serial == serial) {
                int result = vkWaitForFences(context.device(), submitSlot.fence, true, timeout);
                if (result == VK_TIMEOUT) return false;
                if (result == VK_ERROR_DEVICE_LOST) logDeviceLost("vkWaitForFences(logical fence)", serial);
                check(result, "vkWaitForFences(logical fence)");
                completedSerial = Math.max(completedSerial, serial);
                return true;
            }
        }
        return serial <= completedSerial;
    }
    @Override public void writeTimestamp(GpuQueryPool pool, int index) {
        closeDeferredPass("writeTimestamp");
        // Reset the query slot in the same command buffer before writing the timestamp.
        // Without this, the slot keeps its previous GPU tick across frames; on TBDR drivers
        // (Mali) that can be a smaller value than the next write after counter wrap-around,
        // producing a negative end - start delta and a negative GPU frequency on F3.
        // The two commands are recorded back-to-back, so the GPU executes reset before write.
        long handle = ((LavaFlowQueryPool)pool).handle();
        vkCmdResetQueryPool(commandBuffer, handle, index, 1);
        vkCmdWriteTimestamp(commandBuffer, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, handle, index);
    }

    /**
     * 发一条屏障。有 synchronization2 就换成 {@code vkCmdPipelineBarrier2}，否则走 1.1 的老入口。
     *
     * <p>结构体是 1:1 转换的：阶段与访问位在 1.1 与 sync2 之间取值相同，这里只搬运，不改语义。
     * 入口按"核心还是扩展"选——实例被 loader 限在 1.1 时，核心 1.3 的名字不会被导出，
     * 调过去就是空指针（动态渲染那边已经踩过一次）。
     */
    private void pipelineBarrier(int srcStage, int dstStage, MemoryStack stack,
                                 VkMemoryBarrier.Buffer memory,
                                 VkBufferMemoryBarrier.Buffer buffers,
                                 VkImageMemoryBarrier.Buffer images) {
        // 按携带的屏障类型归类，只在这里记一次——调用点有七八处，逐个加会漂。
        if (images != null) {
            LavaFlowFrameStats.imageBarrierRecorded();
            for (org.lwjgl.vulkan.VkImageMemoryBarrier b : images) {
                LavaFlowFrameStats.transitionPair(b.oldLayout(), b.newLayout());
            }
        }
        else if (buffers != null) LavaFlowFrameStats.bufferBarrierRecorded();
        else LavaFlowFrameStats.memoryBarrierRecorded();
        if (context.synchronization2() && !sync2Failed) {
            // 整段（结构体转换 + 调用）都圈进 try：转换那半段以前在 try 外面，
            // 一旦在那里抛异常，解码器状态被留在半截，游戏侧就会报
            // "Close the existing render pass"——真正的原因反而看不见。
            try {
                emitBarrier2(srcStage, dstStage, stack, memory, buffers, images);
                return;
            } catch (Throwable failure) {
                sync2Failed = true;
                System.err.println("[lavaflow] " + LavaFlowLog.t("sync2 失败，退回 vkCmdPipelineBarrier: ",
                        "sync2 failed, falling back to vkCmdPipelineBarrier: ") + "src=0x"
                        + Integer.toHexString(srcStage) + " dst=0x" + Integer.toHexString(dstStage)
                        + " mem=" + (memory == null ? 0 : memory.capacity())
                        + " buf=" + (buffers == null ? 0 : buffers.capacity())
                        + " img=" + (images == null ? 0 : images.capacity()));
                failure.printStackTrace();
            }
        }
        vkCmdPipelineBarrier(commandBuffer, srcStage, dstStage, 0, memory, buffers, images);
    }

    private void emitBarrier2(int srcStage, int dstStage, MemoryStack stack,
                              VkMemoryBarrier.Buffer memory,
                              VkBufferMemoryBarrier.Buffer buffers,
                              VkImageMemoryBarrier.Buffer images) {
        // 线程栈只有 64 KiB，而且是整个线程共用的（其他 mod 也在用同一根栈）。首次载入图集时
        // 一次要转 5000+ 条图片屏障，结构体一换大就撑爆——那是 OutOfMemoryError（Error），会把
        // 解码器状态留在半截。阈值定 8 KiB：LavaFlowDescriptorCache 的批释放也可能同时在栈上
        // 占一份 8 KiB，两处相加 16 KiB，离 64 KiB 还很远。超过阈值就改用原生堆。
        int imageCount = images == null ? 0 : images.capacity();
        int bufferCount = buffers == null ? 0 : buffers.capacity();
        int memoryCount = memory == null ? 0 : memory.capacity();
        long bytes = (long) VkImageMemoryBarrier2KHR.SIZEOF * imageCount
                + (long) VkBufferMemoryBarrier2KHR.SIZEOF * bufferCount
                + (long) VkMemoryBarrier2KHR.SIZEOF * memoryCount
                + VkDependencyInfoKHR.SIZEOF;
        boolean offStack = bytes > 8192;
        long heapMemory = 0;
        long heapBuffers = 0;
        long heapImages = 0;
        try {
            // VkDependencyInfoKHR 本身只有几十个字节，永远留在栈上；真正会撑爆的是它指向的数组。
            VkDependencyInfoKHR dependency = VkDependencyInfoKHR.calloc(stack).sType$Default();
            VkMemoryBarrier2KHR.Buffer memoryBarriers = null;
            VkBufferMemoryBarrier2KHR.Buffer bufferBarriers = null;
            VkImageMemoryBarrier2KHR.Buffer imageBarriers = null;
            if (memoryCount > 0) {
                if (offStack) {
                    heapMemory = MemoryUtil.nmemCalloc(memoryCount, VkMemoryBarrier2KHR.SIZEOF);
                    if (heapMemory == 0) throw new OutOfMemoryError("nmemCalloc 失败: memory barriers=" + memoryCount);
                    memoryBarriers = VkMemoryBarrier2KHR.create(heapMemory, memoryCount);
                } else {
                    memoryBarriers = VkMemoryBarrier2KHR.calloc(memoryCount, stack);
                }
                for (int i = 0; i < memoryCount; i++) {
                    memoryBarriers.get(i).sType$Default()
                            .srcStageMask(srcStage).dstStageMask(dstStage)
                            .srcAccessMask(memory.get(i).srcAccessMask())
                            .dstAccessMask(memory.get(i).dstAccessMask());
                }
                dependency.pMemoryBarriers(memoryBarriers);
            }
            if (bufferCount > 0) {
                if (offStack) {
                    heapBuffers = MemoryUtil.nmemCalloc(bufferCount, VkBufferMemoryBarrier2KHR.SIZEOF);
                    if (heapBuffers == 0) throw new OutOfMemoryError("nmemCalloc 失败: buffer barriers=" + bufferCount);
                    bufferBarriers = VkBufferMemoryBarrier2KHR.create(heapBuffers, bufferCount);
                } else {
                    bufferBarriers = VkBufferMemoryBarrier2KHR.calloc(bufferCount, stack);
                }
                for (int i = 0; i < bufferCount; i++) {
                    VkBufferMemoryBarrier source = buffers.get(i);
                    bufferBarriers.get(i).sType$Default()
                            .srcStageMask(srcStage).dstStageMask(dstStage)
                            .srcAccessMask(source.srcAccessMask()).dstAccessMask(source.dstAccessMask())
                            .srcQueueFamilyIndex(source.srcQueueFamilyIndex())
                            .dstQueueFamilyIndex(source.dstQueueFamilyIndex())
                            .buffer(source.buffer()).offset(source.offset()).size(source.size());
                }
                dependency.pBufferMemoryBarriers(bufferBarriers);
            }
            if (imageCount > 0) {
                if (offStack) {
                    heapImages = MemoryUtil.nmemCalloc(imageCount, VkImageMemoryBarrier2KHR.SIZEOF);
                    if (heapImages == 0) throw new OutOfMemoryError("nmemCalloc 失败: image barriers=" + imageCount);
                    imageBarriers = VkImageMemoryBarrier2KHR.create(heapImages, imageCount);
                } else {
                    imageBarriers = VkImageMemoryBarrier2KHR.calloc(imageCount, stack);
                }
                for (int i = 0; i < imageCount; i++) {
                    VkImageMemoryBarrier source = images.get(i);
                    imageBarriers.get(i).sType$Default()
                            .srcStageMask(srcStage).dstStageMask(dstStage)
                            .srcAccessMask(source.srcAccessMask()).dstAccessMask(source.dstAccessMask())
                            .oldLayout(source.oldLayout()).newLayout(source.newLayout())
                            .srcQueueFamilyIndex(source.srcQueueFamilyIndex())
                            .dstQueueFamilyIndex(source.dstQueueFamilyIndex())
                            .image(source.image());
                    VkImageSubresourceRange range = source.subresourceRange();
                    imageBarriers.get(i).subresourceRange()
                            .aspectMask(range.aspectMask())
                            .baseMipLevel(range.baseMipLevel())
                            .levelCount(range.levelCount())
                            .baseArrayLayer(range.baseArrayLayer())
                            .layerCount(range.layerCount());
                }
                dependency.pImageMemoryBarriers(imageBarriers);
            }
            if (!sync2Used) {
                sync2Used = true;
                System.err.println("[lavaflow] " + LavaFlowLog.t("sync2 首次调用: ", "sync2 first use: ")
                        + "src=0x" + Integer.toHexString(srcStage)
                        + " dst=0x" + Integer.toHexString(dstStage) + " core=" + context.synchronization2Core());
            }
            if (context.synchronization2Core()) org.lwjgl.vulkan.VK13.vkCmdPipelineBarrier2(commandBuffer, dependency);
            else org.lwjgl.vulkan.KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer, dependency);
        } finally {
            if (heapMemory != 0) MemoryUtil.nmemFree(heapMemory);
            if (heapBuffers != 0) MemoryUtil.nmemFree(heapBuffers);
            if (heapImages != 0) MemoryUtil.nmemFree(heapImages);
        }
    }

    /** 只发不记统计：全局屏障的公共部分。 */
    private void globalBarrier(MemoryStack stack) {
        VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        pipelineBarrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                stack, barrier, null, null);
    }

    private void memoryBarrier(MemoryStack stack) {
        globalBarrier(stack);
        // 这条以前不记统计，于是 eager 那一局报出来的 barriers_per_frame=8.4 里一条拷贝屏障
        // 都没算进去，和延迟路径的 11.4（含 copy_barriers=3.3）根本没法比。补上，两边的数
        // 才可比。
        LavaFlowFrameStats.barrierRecorded();
        LavaFlowFrameStats.copyBarrierRecorded();
    }

    /**
     * Records the barrier that makes the pending buffer writes visible to the next draw.
     *
     * <p>Outside a render pass this is the global barrier the official backend uses (ALL_COMMANDS with
     * MEMORY_READ|MEMORY_WRITE on both sides). Inside one it may only name graphics stages
     * (VUID-vkCmdPipelineBarrier-None-07892) and the pass has to have been created with a subpass self-dependency
     * whose scopes are a superset (VUID-vkCmdPipelineBarrier-None-07889) — LavaFlowVulkanContext creates that
     * one, so this form is legal here. BOTTOM_OF_PIPE as the source waits for every prior command including the
     * transfer stage the copy ran as, which TRANSFER as a source stage is not allowed to name inside a pass.
     */
    void flushBufferWriteBarrier() {
        if (!bufferWriteBarrierPending) return;
        bufferWriteBarrierPending = false;
        if (renderPassOpen) pendingBufferWriteBarriersIn++;
        else pendingBufferWriteBarriersOut++;
        recentlyWrittenBuffers.clear();
    }


    /** Flush pending image transitions and memory barriers outside render passes. */
    /** 布局名，只给诊断行用——报告里出现裸整数（1000001002 之类）读不出含义。 */
    private static String layoutName(int layout) {
        return switch (layout) {
            case 0 -> "UNDEFINED";
            case 1 -> "GENERAL";
            case 2 -> "COLOR_ATTACHMENT";
            case 3 -> "DEPTH_STENCIL_ATTACHMENT";
            case 4 -> "DEPTH_STENCIL_READ_ONLY";
            case 5 -> "SHADER_READ_ONLY";
            case 6 -> "TRANSFER_SRC";
            case 7 -> "TRANSFER_DST";
            case 1000001002 -> "PRESENT_SRC";
            default -> Integer.toString(layout);
        };
    }

    void flushPendingBarriersOut(MemoryStack stack) {
        if (pendingTransitionsOut.isEmpty() && pendingBufferWriteBarriersOut == 0) return;
        // 挂起通道（等下一份同附件通道续画）会被下面这句 endPassNow() 收掉，合并就此作废；而失败原因
        // 从外面看只是"合并没发生"。-Dlavaflow.mergeCandidates=true 时把待合的那一份和被转换的纹理点名，
        // 这是"雨天 Weather Effect 合不上"唯一能落地排查的读数。
        if (pendingPassEnd && LavaFlowLog.MERGE_CANDIDATES) {
            StringBuilder killer = new StringBuilder();
            for (PendingTransition pending : pendingTransitionsOut) {
                if (killer.length() > 0) killer.append(", ");
                killer.append(pending.texture.getLabel()).append(' ')
                        .append(layoutName(pending.sourceLayout)).append("->")
                        .append(layoutName(pending.targetLayout));
            }
            LavaFlowLog.mergeOnce("[lavaflow:merge-kill] 挂起的 " + pendingLabel
                    + " 被通道外转换收掉（否则就该等下一份同附件通道）: " + killer);
        }
        // 真要往命令流里写屏障了：挂起的通道必须先真正结束。vkCmdPipelineBarrier 录在渲染通道里
        // 只有在子通道自依赖是超集时才合法，全局 TOP_OF_PIPE -> ALL_COMMANDS 不是——验证层原话
        // VUID-vkCmdPipelineBarrier-None-07889。合并的下一份通道在这里放弃合并（有屏障就合不了），
        // 空队列上面已返回，所以正常合并路径不受影响。
        endPassNow();

        // Group transitions by (srcStage, dstStage)
        java.util.List<java.util.List<PendingTransition>> transGroups = new java.util.ArrayList<>();
        java.util.List<Integer> srcStages = new java.util.ArrayList<>();
        java.util.List<Integer> dstStages = new java.util.ArrayList<>();

        for (PendingTransition pt : pendingTransitionsOut) {
            // 入队之后才被关掉的，同样跳过。
            if (pt.texture.isClosed()) continue;
            int src = sourceStageForLayout(pt.sourceLayout);
            int dst = destinationStageForLayout(pt.targetLayout);
            int idx = -1;
            for (int i = 0; i < srcStages.size(); i++) {
                if (srcStages.get(i) == src && dstStages.get(i) == dst) { idx = i; break; }
            }
            if (idx == -1) { idx = srcStages.size(); srcStages.add(src); dstStages.add(dst);
                transGroups.add(new java.util.ArrayList<>()); }
            transGroups.get(idx).add(pt);
        }

        // Allocate all barriers upfront on HEAP (malloc), not stack, to avoid stack overflow
        int totalBarriers = 0;
        for (java.util.List<PendingTransition> group : transGroups) totalBarriers += group.size();
        if (totalBarriers > 0) {
            VkImageMemoryBarrier.Buffer allBarriers = VkImageMemoryBarrier.calloc(totalBarriers);
            int barrierIdx = 0;
            for (int g = 0; g < srcStages.size(); g++) {
                java.util.List<PendingTransition> group = transGroups.get(g);
                // Fill barriers for this group
                for (int i = 0; i < group.size(); i++) {
                    PendingTransition pt = group.get(i);
                    allBarriers.get(barrierIdx).sType$Default()
                            .oldLayout(pt.sourceLayout).newLayout(pt.targetLayout)
                            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .image(pt.texture.handle());
                    allBarriers.get(barrierIdx).subresourceRange().aspectMask(LavaFlowVk.aspect(pt.texture.getFormat())).baseMipLevel(0)
                            .levelCount(pt.texture.getMipLevels()).baseArrayLayer(0).layerCount(pt.texture.getDepthOrLayers());
                    allBarriers.get(barrierIdx).srcAccessMask(sourceAccessForLayout(pt.sourceLayout));
                    allBarriers.get(barrierIdx).dstAccessMask(destinationAccessForLayout(pt.targetLayout));
                    barrierIdx++;
                }
                // Create a proper slice for this group (Vulkan requires position=0, limit=count)
                VkImageMemoryBarrier.Buffer groupBarriers = allBarriers.slice(barrierIdx - group.size(), group.size());
                pipelineBarrier(srcStages.get(g), dstStages.get(g), stack, null, null, groupBarriers);
                LavaFlowFrameStats.barrierRecorded();
            }
            allBarriers.free();
        }

        // 同上：提交不能挂在"这次有屏障要发"上，否则一次空转就丢掉已排队的转换。
        for (PendingTransition pt : pendingTransitionsOut) {
            pt.texture.commitLayout();
        }

        if (pendingBufferWriteBarriersOut > 0) {
            // 通道外，可以用 ALL_COMMANDS 当源阶段 —— 而且必须用它。
            //
            // 以前这里源阶段写 BOTTOM_OF_PIPE。那里不执行任何命令，写在 srcStageMask 上这条
            // 屏障就不等待前面任何阶段完成，语义等于空操作：vkCmdCopyBuffer 的
            // TRANSFER_WRITE 还没落地，后面的绘制已经开始读那块缓冲。缓冲区内容本身完全合法，
            // 所以查内容、查覆盖、查越界全部通过，画面却是乱连的三角形 —— 这就是为什么所有
            // CPU 侧诊断都看不见它。真机对照（2026-11-23）：eager 版（两侧 ALL_COMMANDS）
            // 水面正常，延迟版（这个掩码）照样闪。
            //
            // 多条合并成一条：几条屏障的掩码逐字相同，且都落在同一段通道外区间（中间没有绘制，
            // 只有连续的拷贝），合并与原意等价。以前按计数发 N 条 —— 一帧 8 笔拷贝就是 8 条
            // 全屏屏障，Mali 上每条都要刷一遍 tile 状态，白付。
            VkMemoryBarrier.Buffer memBuf = VkMemoryBarrier.calloc(1, stack);
            if (NARROW_COPY_BARRIER && context.synchronization2()) {
                // 精确掩码：写的一方只有"传输写"和"着色器写"（vkCmdCopyBuffer /
                // vkCmdUpdateBuffer / vkCmdFillBuffer 都是 TRANSFER，清屏走 GRAPHICS），
                // 读的一方是顶点属性、索引、间接参数、着色器资源。
                //
                // 老的 ALL_COMMANDS + MEMORY_READ|WRITE 两侧全刷，等于每条都要把整块
                // 缓存冲一遍；这台驱动的屏障本来就不便宜（动态渲染那一局 3.2 条差 1.45 ms）。
                memBuf.get(0).sType$Default()
                        .srcAccessMask(COPY_SRC_ACCESS).dstAccessMask(COPY_DST_ACCESS);
                pipelineBarrier(COPY_SRC_STAGES, COPY_DST_STAGES, stack, memBuf, null, null);
            } else {
                memBuf.get(0).sType$Default()
                        .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
                pipelineBarrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                        stack, memBuf, null, null);
            }
            LavaFlowFrameStats.barrierRecorded();
            LavaFlowFrameStats.copyBarrierRecorded();
            pendingBufferWriteBarriersOut = 0;
        }

        pendingTransitionsOut.clear();
    }

    /** Flush pending image transitions and memory barriers inside render passes.
     *  In dynamic rendering, vkCmdPipelineBarrier cannot be called inside a render pass instance,
     *  so we accumulate and flush at endPassNow() after the render pass ends. */
    /**
     * 通道内是否有待发的屏障。
     *
     * <p>绘制路径上每笔都要调一次 {@code flushPendingBarriersIn}，而它本身的第一行就是同样的判断；
     * 真正贵的是外面那层 {@code MemoryStack.stackPush()}——几千笔 draw 就是几千次压栈/出栈。让调用方
     * 先用这个只读两个字段的方法判一下，空队列时连栈都不用碰。
     */
    boolean hasPendingBarriersIn() {
        return !pendingTransitionsIn.isEmpty() || pendingBufferWriteBarriersIn > 0;
    }

    void flushPendingBarriersIn(MemoryStack stack) {
        if (pendingTransitionsIn.isEmpty() && pendingBufferWriteBarriersIn == 0) return;

        if (context.dynamicRendering() && renderPassOpen) {
            return; // Will be flushed at endPassNow()
        }

        java.util.List<java.util.List<PendingTransition>> transGroups = new java.util.ArrayList<>();
        java.util.List<Integer> srcStages = new java.util.ArrayList<>();
        java.util.List<Integer> dstStages = new java.util.ArrayList<>();

        for (PendingTransition pt : pendingTransitionsIn) {
            // 入队之后才被关掉的，同样跳过。
            if (pt.texture.isClosed()) continue;
            int src = sourceStageForLayout(pt.sourceLayout);
            int dst = destinationStageForLayout(pt.targetLayout);
            int idx = -1;
            for (int i = 0; i < srcStages.size(); i++) {
                if (srcStages.get(i) == src && dstStages.get(i) == dst) { idx = i; break; }
            }
            if (idx == -1) { idx = srcStages.size(); srcStages.add(src); dstStages.add(dst);
                transGroups.add(new java.util.ArrayList<>()); }
            transGroups.get(idx).add(pt);
        }

        for (int g = 0; g < srcStages.size(); g++) {
            java.util.List<PendingTransition> group = transGroups.get(g);
            VkImageMemoryBarrier.Buffer barriers = VkImageMemoryBarrier.calloc(group.size(), stack);
            for (int i = 0; i < group.size(); i++) {
                PendingTransition pt = group.get(i);
                barriers.get(i).sType$Default()
                        .oldLayout(pt.sourceLayout).newLayout(pt.targetLayout)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(pt.texture.handle());
                barriers.get(i).subresourceRange().aspectMask(LavaFlowVk.aspect(pt.texture.getFormat())).baseMipLevel(0)
                        .levelCount(pt.texture.getMipLevels()).baseArrayLayer(0).layerCount(pt.texture.getDepthOrLayers());
                barriers.get(i).srcAccessMask(sourceAccessForLayout(pt.sourceLayout));
                barriers.get(i).dstAccessMask(destinationAccessForLayout(pt.targetLayout));
            }
            barriers.flip();
            pipelineBarrier(srcStages.get(g), dstStages.get(g), stack, null, null, barriers);
            LavaFlowFrameStats.barrierRecorded();
        }

        if (pendingBufferWriteBarriersIn > 0) {
            // 这里已经不在通道里了（调用点 endPassNow 先 vkCmdEndRenderPass 再调本方法），
            // 所以搬回通道外那一侧，用 ALL_COMMANDS 发 —— 不能就地用 ALL_GRAPHICS。
            //
            // 原因：写缓冲区的是 vkCmdCopyBuffer，属于 TRANSFER 阶段。ALL_GRAPHICS 只等图形
            // 阶段，覆盖不到 TRANSFER 的写，等于又一次漏同步。
            moveInPassBufferWriteBarriersOut();
            flushPendingBarriersOut(stack);
        }

        // 屏障已经记进命令缓冲，这里必须把"已排队"落成"已生效"。漏掉这一步，pendingLayout 会
        // 永远停在最后一次通道内转换的目标上：之后每次采样都把这张图判成布局不对，于是每帧都
        // 拆一次渲染通道（真机：pass_splits_per_frame 从 0.00 变成 1.00，而且永不恢复）。
        // flushPendingBarriersInAtEnd 一直是这么做的，这条通道内路径漏了。
        for (PendingTransition pt : pendingTransitionsIn) {
            pt.texture.commitLayout();
        }
        pendingTransitionsIn.clear();
    }

    /** Flush accumulated in-pass barriers at render pass end (works for both dynamic and legacy). */
    void flushPendingBarriersInAtEnd(MemoryStack stack) {
        if (pendingTransitionsIn.isEmpty() && pendingBufferWriteBarriersIn == 0) return;

        java.util.List<java.util.List<PendingTransition>> transGroups = new java.util.ArrayList<>();
        java.util.List<Integer> srcStages = new java.util.ArrayList<>();
        java.util.List<Integer> dstStages = new java.util.ArrayList<>();

        for (PendingTransition pt : pendingTransitionsIn) {
            // 与 flushPendingBarriersIn / flushPendingBarriersOut 一致：入队之后才被关掉的纹理不能再出屏障
            // （验证层报 pImageMemoryBarriers[i].image Invalid VkImage Object，真机上可能设备丢失）。
            if (pt.texture.isClosed()) continue;
            int src = sourceStageForLayout(pt.sourceLayout);
            int dst = destinationStageForLayout(pt.targetLayout);
            int idx = -1;
            for (int i = 0; i < srcStages.size(); i++) {
                if (srcStages.get(i) == src && dstStages.get(i) == dst) { idx = i; break; }
            }
            if (idx == -1) { idx = srcStages.size(); srcStages.add(src); dstStages.add(dst);
                transGroups.add(new java.util.ArrayList<>()); }
            transGroups.get(idx).add(pt);
        }

        for (int g = 0; g < srcStages.size(); g++) {
            java.util.List<PendingTransition> group = transGroups.get(g);
            VkImageMemoryBarrier.Buffer barriers = VkImageMemoryBarrier.calloc(group.size(), stack);
            for (int i = 0; i < group.size(); i++) {
                PendingTransition pt = group.get(i);
                barriers.get(i).sType$Default()
                        .oldLayout(pt.sourceLayout).newLayout(pt.targetLayout)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(pt.texture.handle());
                barriers.get(i).subresourceRange().aspectMask(LavaFlowVk.aspect(pt.texture.getFormat())).baseMipLevel(0)
                        .levelCount(pt.texture.getMipLevels()).baseArrayLayer(0).layerCount(pt.texture.getDepthOrLayers());
                barriers.get(i).srcAccessMask(sourceAccessForLayout(pt.sourceLayout));
                barriers.get(i).dstAccessMask(destinationAccessForLayout(pt.targetLayout));
            }
            barriers.flip();
            pipelineBarrier(srcStages.get(g), dstStages.get(g), stack, null, null, barriers);
            LavaFlowFrameStats.barrierRecorded();
        }

        // 缓冲写屏障不在这里发。
        //
        // 这里可能真的在通道内：legacy 通道（本机 dynamicRendering=false）时绘制调用会在
        // renderPassOpen 期间调本方法。而通道内只许命名图形阶段，写缓冲区的是 vkCmdCopyBuffer，
        // 属于 TRANSFER 阶段，图形阶段覆盖不到它的写 —— 这条依赖在通道内没有合法写法。
        //
        // 所以账留在 pendingBufferWriteBarriersIn 上不动，由调用方先拆通道再发：
        // LavaFlowRenderPass.flushPendingBufferBarrier 发现 inPassBufferWritePending 就拆，
        // 拆完 moveInPassBufferWriteBarriersOut 把它搬到通道外那侧，用 ALL_COMMANDS 发。
        //
        // 以前这里是 BOTTOM_OF_PIPE → ALL_GRAPHICS：BOTTOM_OF_PIPE 不等待前面任何阶段，
        // 等于空操作；ALL_GRAPHICS 又覆盖不到 TRANSFER。两头都不成立，真机上就是个别三角形
        // 被拉得极远。改成 ALL_GRAPHICS → ALL_GRAPHICS 也没用，源端仍不是 TRANSFER。

        // Commit layouts after barriers are recorded
        for (PendingTransition pt : pendingTransitionsIn) {
            pt.texture.commitLayout();
        }
        pendingTransitionsIn.clear();
    }



    /** 通道内记下的缓冲写屏障条数 > 0 时，下一个绘制前必须先把通道拆开。 */
    boolean inPassBufferWritePending() { return pendingBufferWriteBarriersIn > 0; }

    /**
     * 把通道内记下的缓冲写屏障挪到通道外那一侧。
     *
     * <p>通道内的屏障只许命名图形阶段（VUID-vkCmdPipelineBarrier-None-07892），而缓冲区是被
     * {@code vkCmdCopyBuffer} 写的，那是 TRANSFER 阶段 —— 图形阶段覆盖不到它的写。所以"拷贝
     * 落地到可以被读"这件事在通道内根本表达不出来，只能在拆开通道后、在通道外用 ALL_COMMANDS
     * 发。这里只搬账，真正发屏障还是 flushPendingBarriersOut。
     */
    void moveInPassBufferWriteBarriersOut() {
        if (pendingBufferWriteBarriersIn == 0) return;
        pendingBufferWriteBarriersOut += pendingBufferWriteBarriersIn;
        pendingBufferWriteBarriersIn = 0;
    }

    boolean bufferWriteBarrierPending() { return bufferWriteBarrierPending; }

    /** 间接参数写了，但 DRAW_INDIRECT 侧的依赖还没建立（只能在通道外建立）。 */
    boolean indirectBarrierPending() { return indirectBarrierPending; }
    void clearIndirectBarrierPending() { indirectBarrierPending = false; }
    void markRenderPassOpen() {
        renderPassOpen = true;
        renderPassEpoch++;
    }


    /** 记下这笔拷贝写过的缓冲：之后若有拷贝要读它、或者要开始绘制，先补屏障。 */
    private void noteBufferWritten(GpuBufferSlice destination) {
        recentlyWrittenBuffers.add(buffer(destination).handle());
        bufferWriteBarrierPending = true;
        if ((destination.buffer().usage() & GpuBuffer.USAGE_INDIRECT_PARAMETERS) != 0) {
            indirectBarrierPending = true;
        }
        // 通道内记一笔，等绘制前拆通道时发（LavaFlowRenderPass.flushPendingBufferBarrier）。
        // 不能在通道内就地发：写缓冲区的是 vkCmdCopyBuffer，TRANSFER 阶段，而通道内的屏障只许
        // 命名图形阶段 —— 覆盖不到，等于没发。也不能等通道结束才发：同一通道里后面那个绘制
        // 已经在读这块缓冲了。
        if (renderPassOpen) flushBufferWriteBarrier();
    }

    private static LavaFlowGpuBuffer buffer(GpuBufferSlice slice) { return (LavaFlowGpuBuffer)slice.buffer(); }
    private static LavaFlowGpuTexture texture(GpuTexture texture) { return (LavaFlowGpuTexture)texture; }

    /**
     * 清屏后回到清之前的布局，而不是一律转回 SAMPLED。
     *
     * <p>清屏只是借 {@code TRANSFER_DST} 走一趟。真机实测（快照-8，Mali-G76）：主深度缓冲每帧两次
     * “清深度 → 采样深度 → 再当深度附件用”，一律转回 SAMPLED 会让每一次清屏都多出
     * {@code XFER_DST→SAMPLED→DEPTH_STENCIL} 两趟整图屏障；回到清之前的布局只要
     * {@code XFER_DST→DEPTH_STENCIL} 一趟，每帧省两个。确实要被采样的目标，frontend 采样时
     * 会照常触发转换，这里不需要提前替它决定。
     *
     * <p>刚建出来（{@code UNDEFINED}）的纹理不能“回到 UNDEFINED”——那不是一个合法的目标布局，
     * 这种只在第一次清屏时出现的场合退回到原来的采样布局。
     */
    private void restoreAfterClear(LavaFlowGpuTexture texture, int previousLayout) {
        if (previousLayout == VK_IMAGE_LAYOUT_UNDEFINED) restoreSampledLayout(texture);
        else transitionTo(texture, previousLayout);
    }

    private void restoreSampledLayout(LavaFlowGpuTexture texture) {
        if ((texture.usage() & GpuTexture.USAGE_TEXTURE_BINDING) != 0) {
            transitionTo(texture, LavaFlowVk.sampledLayout());
        }
    }

    private static int sourceStageForLayout(int layout) {
        return switch (layout) {
            case VK_IMAGE_LAYOUT_UNDEFINED -> VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL ->
                    VK_PIPELINE_STAGE_TRANSFER_BIT;
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
                    VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL ->
                    VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            default -> VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        };
    }

    private static int destinationStageForLayout(int layout) {
        return switch (layout) {
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL ->
                    VK_PIPELINE_STAGE_TRANSFER_BIT;
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
                    VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL ->
                    VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            default -> VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        };
    }

    private static int sourceAccessForLayout(int layout) {
        return switch (layout) {
            case VK_IMAGE_LAYOUT_UNDEFINED -> 0;
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> VK_ACCESS_TRANSFER_READ_BIT;
            case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> VK_ACCESS_TRANSFER_WRITE_BIT;
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL ->
                    VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL ->
                    VK_ACCESS_SHADER_READ_BIT;
            default -> VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
        };
    }

    private static int destinationAccessForLayout(int layout) {
        return switch (layout) {
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> VK_ACCESS_TRANSFER_READ_BIT;
            case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> VK_ACCESS_TRANSFER_WRITE_BIT;
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL ->
                    VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL ->
                    VK_ACCESS_SHADER_READ_BIT;
            default -> VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
        };
    }

    private static int bufferDestinationStages(int usage) {
        int stages = 0;
        if ((usage & (GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX)) != 0) {
            stages |= VK_PIPELINE_STAGE_VERTEX_INPUT_BIT;
        }
        if ((usage & (GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER)) != 0) {
            stages |= VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
        }
        if ((usage & GpuBuffer.USAGE_INDIRECT_PARAMETERS) != 0) stages |= VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT;
        if ((usage & (GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_COPY_DST)) != 0) stages |= VK_PIPELINE_STAGE_TRANSFER_BIT;
        if ((usage & GpuBuffer.USAGE_MAP_READ) != 0) stages |= VK_PIPELINE_STAGE_HOST_BIT;
        return stages == 0 ? VK_PIPELINE_STAGE_ALL_COMMANDS_BIT : stages;
    }

    private static int bufferDestinationAccess(int usage) {
        int access = 0;
        if ((usage & GpuBuffer.USAGE_VERTEX) != 0) access |= VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT;
        if ((usage & GpuBuffer.USAGE_INDEX) != 0) access |= VK_ACCESS_INDEX_READ_BIT;
        if ((usage & GpuBuffer.USAGE_UNIFORM) != 0) access |= VK_ACCESS_UNIFORM_READ_BIT;
        if ((usage & GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER) != 0) access |= VK_ACCESS_SHADER_READ_BIT;
        if ((usage & GpuBuffer.USAGE_INDIRECT_PARAMETERS) != 0) access |= VK_ACCESS_INDIRECT_COMMAND_READ_BIT;
        if ((usage & GpuBuffer.USAGE_COPY_SRC) != 0) access |= VK_ACCESS_TRANSFER_READ_BIT;
        if ((usage & GpuBuffer.USAGE_COPY_DST) != 0) access |= VK_ACCESS_TRANSFER_WRITE_BIT;
        if ((usage & GpuBuffer.USAGE_MAP_READ) != 0) access |= VK_ACCESS_HOST_READ_BIT;
        return access == 0 ? VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT : access;
    }
}
