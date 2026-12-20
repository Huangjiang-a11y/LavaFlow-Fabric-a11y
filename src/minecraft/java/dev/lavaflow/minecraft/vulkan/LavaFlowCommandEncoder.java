package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.commands.*;
import com.mojang.renderpearl.backend.api.*;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import org.joml.Vector4fc;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.function.Supplier;
import dev.lavaflow.vulkan.VulkanException;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.NULL;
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
    private boolean warnedInPassBufferBarrier;
    /** 有缓冲被拷贝写过、但还没发屏障。 */
    private boolean bufferWriteBarrierPending;
    /**
     * 通道内录过一笔缓冲写、还没建立"写入对后续读取可见"的屏障。
     *
     * <p>通道内没有合法写法表达这条依赖：通道里的屏障只许命名图形阶段
     * （VUID-vkCmdPipelineBarrier-None-07892），而写缓冲区的是 vkCmdCopyBuffer，属于 TRANSFER 阶段。
     * ALL_GRAPHICS 覆盖不到它，BOTTOM_OF_PIPE 又什么都不等，所以只能把账搬到通道外，
     * 由 LavaFlowRenderPass 在下一个绘制前拆开通道、用 ALL_COMMANDS 发出去。
     */
    private boolean inPassBufferWritePending;
    /** 同一批连续转换合成一条屏障（-Dlavaflow.noTransitionBatch=true 退回逐条发）。 */
    private static final boolean TRANSITION_BATCH = !Boolean.getBoolean("lavaflow.noTransitionBatch");
    /** 通道外转换的分组发送；-Dlavaflow.noTransitionOutBatch=true 退回逐条。 */
    private static final boolean TRANSITION_OUT_BATCH = !Boolean.getBoolean("lavaflow.noTransitionOutBatch");
    private final java.util.List<PendingTransition> transitionBatch = new java.util.ArrayList<>(8);
    // 通道外的转换攒在这里，flush 时按阶段对分组，一组一条 vkCmdPipelineBarrier。
    private final java.util.List<PendingTransition> pendingTransitionsOut = new java.util.ArrayList<>(16);
    private boolean transitionBatching;
    /** 本帧是否已经为拷贝发过 WAR 屏障（见 LavaFlowSync.COPY_WAR_BARRIER）。 */
    private boolean warBarrierDoneThisFrame;
    /**
     * 通道合并：机制与 26.2/26.4 同源，但白名单按 26.3 的真实通道名走运行期属性
     * {@code -Dlavaflow.passMergeLabels=标签1,标签2}，默认是 Sky + 模糊链 + Immediate→Blit（见 parseMergeableLabels）。26.2 的 Sky_disc 等名字
     * 在 26.3 的 Minecraft 里不存在，照搬白名单等于死代码；候选对由 noteMergeCandidate 报出来再定。
     */
    private static final boolean PASS_MERGE = !Boolean.getBoolean("lavaflow.noPassMerge");
    // 默认空：全量放开在 26.4 真机 15 秒丢设备（VK_ERROR_DEVICE_LOST），窄名单量过也是 0 次合并。
    // 机制保留，白名单用开关开：-Dlavaflow.passMergeLabels=Item in hand,3d crosshair。
    private static final java.util.Set<String> MERGEABLE = parseMergeableLabels();

    /** 默认只放一对：界面模糊链最后一环 blur/5 -> GUI after blur（26.4 同源，d2e1a91 实测省约 0.85ms）。 */
    private static final String DEFAULT_MERGE_LABEL = "Post pass minecraft:blur/5";

    private static java.util.Set<String> parseMergeableLabels() {
        String v = System.getProperty("lavaflow.passMergeLabels");
        // 真机实测（26.3，23b982c）：默认放两对——Sky -> Main（世界内每帧一次，Sky 的
        // 整屏 load/store 省掉）与 blur/5 -> GUI after blur（界面模糊链最后一环）。
        // Main -> Item in hand、Item in hand -> GUI before blur 形状上可合，但中间有布局转换，
        // 白名单放进去也不生效，所以不写。
        // 12-19 26.2 真机：Immediate draw with minecraft:pipeline/entity_translucent -> Blit render target
        // 每帧相邻可合（该标签同时含空格与真下划线，此前 whiteli 比对永远对不上）。本支标签名未单独在真机验证，
        // 但同属 26.x 的 pipeline 标签体系；若真机报 merge-candidate 名字不同，按报告改名即可。
        if (v == null) return java.util.Set.of("Sky", DEFAULT_MERGE_LABEL);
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

    /** 已经打过日志的合并对，避免每帧刷屏。 */
    private final java.util.Set<String> mergePairsLogged = new java.util.HashSet<>();

    private boolean pendingPassEnd;
    private boolean pendingPassDynamic;
    private long pendingRenderPass = -1;
    private long pendingFramebuffer = -1;
    private int pendingX, pendingY, pendingW, pendingH;
    private String pendingLabel = "";
    /** 挂起通道的计时槽：vkCmdWriteTimestamp 只许在通道外，推迟结束时不能照常写，留到 endPassNow。 */
    private int pendingPassTimed = -1;
    // 上一个已结束通道（未挂起时用），供 beginLegacy 的候选诊断比对；submit 后清零。
    private String lastMergeLabel = "";
    private long lastMergeRenderPass = -1;
    private long lastMergeFramebuffer = -1;
    private int lastMergeX, lastMergeY, lastMergeW, lastMergeH;
    private boolean lastMergeDynamic;
    private boolean lastMergeStored;
    private final java.util.Set<String> mergeCandidatesReported = new java.util.HashSet<>();
    private final java.util.Set<String> mergeDeferNotes = new java.util.HashSet<>();
    private final java.util.Set<String> mergeKeepNotes = new java.util.HashSet<>();
    /** -Dlavaflow.noMergeAcrossDepthClear=true 退回旧路径（深度清屏收掉挂起合并）。 */
    private static final boolean MERGE_ACROSS_DEPTH_CLEAR =
            !Boolean.getBoolean("lavaflow.noMergeAcrossDepthClear");
    /**
     * {@code -Dlavaflow.forceIndirectExpand=true}：间接参数不走设备拷贝，直接写进它自己的常驻映射，
     * 绘制时在 CPU 上读出来展开成普通绘制。与 26.4 同源。
     */
    private static final boolean FORCE_INDIRECT_EXPAND = Boolean.getBoolean("lavaflow.forceIndirectExpand");
    /** -Dlavaflow.narrowCopyBarrier=true 时把通道外延迟屏障换成精确掩码，用来做 A/B。与 26.4 同源。 */
    private static final boolean NARROW_COPY_BARRIER =
            Boolean.getBoolean("lavaflow.narrowCopyBarrier");
    /** 精确掩码写侧：传输、图形、计算。 */
    private static final int COPY_SRC_STAGES = VK_PIPELINE_STAGE_TRANSFER_BIT
            | VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
    /** 精确掩码读侧：顶点/索引拉取、间接参数、各着色器阶段、传输。 */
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
    /** sync2 入口第一次被用到时打一行；失败过就整帧改走老入口。 */
    private boolean sync2Used;
    private boolean sync2Failed;
    /** 自上次屏障以来被拷贝写过的缓冲句柄（整缓冲粒度，保守）。 */
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet recentlyWrittenBuffers =
            new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    /** 本提交槽已经录进命令、可能被 GPU 读写的缓冲句柄；每次 prepareSlot 清空。 */
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet touchedBuffersThisRecording =
            new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private long waitSemaphore;
    private long signalSemaphore;
    private LavaFlowRenderPass activeRenderPass;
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
        touchedBuffersThisRecording.clear();
        for (int i = 0; i < vertexSlotBound.length; i++) vertexSlotBound[i] = false;
        boundIndexHandle = 0;
        boundIndexType = -1;
        lastDepthCleared = 0;
        depthClearPassEpoch = renderPassEpoch;
        warBarrierDoneThisFrame = false;
        inPassBufferWritePending = false;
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
    private final long[] boundVertexHandles = new long[RenderPass.MAX_VERTEX_BUFFERS];
    private final long[] boundVertexOffsets = new long[RenderPass.MAX_VERTEX_BUFFERS];
    private final boolean[] vertexSlotBound = new boolean[RenderPass.MAX_VERTEX_BUFFERS];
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
        if (renderPassOpen) submitRenderPass();
        endPassNow();
        lastMergeLabel = ""; lastMergeRenderPass = -1; lastMergeFramebuffer = -1;
        flushPendingBarriersOut();
        // 这一帧没有任何通道用到的深度清屏，按旧写法补上，保证清屏语义不丢。
        if (!pendingDepthClears.isEmpty()) {
            for (var entry : new java.util.ArrayList<>(pendingDepthClears.entrySet())) clearDepthImmediate(entry.getKey(), entry.getValue());
            pendingDepthClears.clear();
        }
        try (MemoryStack stack = stackPush()) {
            memoryBarrier(stack);
        }
        // 与 26.4 对齐：提交尾部屏障此前不计数。
        LavaFlowFrameStats.barrierRecorded();
        LavaFlowFrameStats.copyBarrierRecorded();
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

    void destroy() {
        if (destroyed) return;
        if (renderPassOpen) submitRenderPass();
        flushPendingBarriersOut();
        destroyed = true;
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
        if (renderPassOpen) throw new IllegalStateException("A render pass is already open");
        renderPassEpoch++;
        // 有缓冲写挂着时，先把挂起通道真正结束：通道外屏障不能在开着的通道里发。
        // 没有挂账时保留挂起状态，留给 beginLegacy 的 resumeIntoPass 判断。
        if (bufferWriteBarrierPending) endPassNow();
        // 开启新通道前先把欠的缓冲写屏障发掉：通道外那条是官方式的全局屏障。
        flushBufferWriteBarrier();
        renderPassOpen = true;
        activeRenderPass = new LavaFlowRenderPass(this, descriptor);
        return activeRenderPass;
    }
    @Override public void submitRenderPass() {
        if (renderPassOpen) {
            renderPassOpen = false;
            LavaFlowRenderPass pass = activeRenderPass;
            activeRenderPass = null;
            pass.end();
        }
    }

    /**
     * 通道结束时问一句：能不能先不结束、留给下一份白名单内、同附件同区域还不带清屏的通道接着画。
     * 只有 legacy 路径挂起（dynamic 不参与，与 26.2/26.4 一致）。
     */
    boolean closePassForMerge(boolean dynamic, long renderPass, long framebuffer,
                              int x, int y, int width, int height, boolean allStored, String label) {
        lastMergeDynamic = dynamic; lastMergeRenderPass = renderPass; lastMergeFramebuffer = framebuffer;
        lastMergeX = x; lastMergeY = y; lastMergeW = width; lastMergeH = height;
        lastMergeLabel = label; lastMergeStored = allStored;
        if (!PASS_MERGE || dynamic || !allStored || !mergeable(label)) {
            if (LavaFlowLog.MERGE_CANDIDATES && mergeDeferNotes.add("skip:" + label)) {
                LavaFlowLog.mergeOnce("[lavaflow:merge-defer-skip] " + label + " noPassMerge=" + !PASS_MERGE
                        + " dynamic=" + dynamic + " allStored=" + allStored + " whitelisted=" + mergeable(label));
            }
            endPassNow();
            return false;
        }
        if (LavaFlowLog.MERGE_CANDIDATES && mergeDeferNotes.add("defer:" + label)) {
            LavaFlowLog.mergeOnce("[lavaflow:merge-defer] " + label + " 结束时先不结束（等下一份同附件通道）");
        }
        pendingPassEnd = true; pendingPassDynamic = dynamic; pendingRenderPass = renderPass;
        pendingFramebuffer = framebuffer; pendingX = x; pendingY = y; pendingW = width; pendingH = height;
        pendingLabel = label;
        return true;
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
                    : label.equals(pendingLabel) ? "same-label" : "whitelist";
            if (mergeDeferNotes.add("resume-fail:" + why + ":" + pendingLabel + "->" + label)) {
                LavaFlowLog.mergeOnce("[lavaflow:merge-skip] " + pendingLabel + " -> " + label + " 接不上：" + why);
            }
        }
        // 不能先清 pendingPassEnd 再调 endPassNow：它开头就检查该标志（26.4 同源 bug，ac388e0）。
        endPassNow();
        return false;
    }

    void deferTimedPass(int pass) {
        if (pendingPassTimed < 0) pendingPassTimed = pass;
    }

    /** 真正结束挂起的那份通道；布局转换的屏障真正发出之前、提交之前都必须先调。 */
    /**
     * 通道外限定的命令（拷贝、清屏、写时间戳）录进命令流之前必须先收尾挂起的通道。
     * 合并把上一份通道的结束推迟时（pendingPassEnd=true，renderPassOpen 仍为真），这些命令照常录
     * 就会落在还开着的渲染通道里 —— 验证层报错，真机是 VK_ERROR_DEVICE_LOST（26.4 12-14 实测）。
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
            if (context.core13()) org.lwjgl.vulkan.VK13.vkCmdEndRendering(commandBuffer);
            else org.lwjgl.vulkan.KHRDynamicRendering.vkCmdEndRenderingKHR(commandBuffer);
        } else {
            vkCmdEndRenderPass(commandBuffer);
        }
        // 通道真正结束了，现在才允许写时间戳。
        if (pendingPassTimed >= 0) {
            int pass = pendingPassTimed;
            pendingPassTimed = -1;
            endTimedPass(pass);
        }
    }

    /**
     * 候选对诊断：当前通道与刚结束的上一份通道同 renderPass/framebuffer/区域、上一份全 STORE、
     * 当前不带清屏、且两个标签都不在白名单里时，报一次"这一对可以试着合并"。只报告，不改变行为；
     * 拿到名单后把标签写进 -Dlavaflow.passMergeLabels 做 A/B。
     */
    void noteMergeCandidate(boolean dynamic, long renderPass, long framebuffer,
                            int x, int y, int width, int height, String label, boolean hasClears) {
        if (!LavaFlowLog.MERGE_CANDIDATES || dynamic != lastMergeDynamic || renderPass != lastMergeRenderPass
                || framebuffer != lastMergeFramebuffer || x != lastMergeX || y != lastMergeY
                || width != lastMergeW || height != lastMergeH || !lastMergeStored || hasClears
                || label.equals(lastMergeLabel)
                || mergeable(label) || mergeable(lastMergeLabel)) return;
        String pair = lastMergeLabel + "->" + label;
        if (mergeCandidatesReported.add(pair)) {
            LavaFlowLog.mergeOnce("[lavaflow:merge-candidate] " + pair
                    + " 同附件同区域、下一份无清屏（仅形状上可合；下一份若采样上一份写过的附件，"
                    + "合了会被采样交接立刻拆开，等于白合）");
        }
    }

    void markRenderPassClosed() { renderPassOpen = false; }

    boolean renderPassOpen() { return renderPassOpen; }

    void transition(LavaFlowGpuTexture texture, int targetLayout) {
        // 已销毁的纹理不再入队：它可能是在转换之后、屏障发出之前被关掉的（切画质、关世界、
        // 单测的回收阶段都是这个形状），那样的屏障会引用一张失效的 VkImage。
        if (texture.isClosed()) return;
        int sourceLayout = texture.layout();
        if (sourceLayout == targetLayout) return;
        if (transitionBatching) {
            // 同一张图在一批里出现第二次时先把这批发掉：分组发送会打乱顺序，链式的两次转换
            // 必须保持先后。这种情况实际不会出现，留着是为了不依赖"不会出现"。
            for (PendingTransition pending : transitionBatch) {
                if (pending.texture == texture) { flushTransitionBatch(); break; }
            }
            transitionBatch.add(new PendingTransition(texture, sourceLayout, targetLayout));
            texture.layout(targetLayout);
            return;
        }
        // 通道外：入队等 flush。同一张图重复时要先把队发掉，链式转换必须保持先后。
        // 例外：如果这次要求正好回到队首那条的来源布局，两次都还没落地，可以互相抵消——否则会在两个
        // 通道之间凭空多出一对屏障，而"通道外屏障"会把待合并的挂起通道收掉（flushPendingBarriersOut），
        // 于是合并被一条根本不需要的往返转换挡死。
        for (int i = 0; i < pendingTransitionsOut.size(); i++) {
            PendingTransition pending = pendingTransitionsOut.get(i);
            if (pending.texture != texture) continue;
            if (pending.sourceLayout == targetLayout) {
                pendingTransitionsOut.remove(i);
                // sourceLayout 来自 texture.layout()，已是上一条排队转换的目标布局（B）；
                // 反向抵消后两次转换都没发，纹理实际仍是 A，必须写回本条排队的来源布局。
                texture.layout(pending.sourceLayout);
                if (LavaFlowLog.MERGE_CANDIDATES) {
                    LavaFlowLog.mergeOnce("[lavaflow:merge-cancel] " + texture.getLabel() + " "
                            + layoutName(sourceLayout) + "->" + layoutName(targetLayout)
                            + " 与排队中的反向转换互相抵消（不发屏障）");
                }
                return;
            }
            flushPendingBarriersOut();
            break;
        }
        pendingTransitionsOut.add(new PendingTransition(texture, sourceLayout, targetLayout));
        texture.layout(targetLayout);
    }

    /**
     * 把通道外攒下的转换一次发完：同 (源阶段, 目的阶段) 的合成一条 vkCmdPipelineBarrier。
     */
    /** 布局名，只给诊断行用——报告里出现裸整数（1000001002 之类）读不出含义。 */
    /** 白名单比对：空格与下划线视为同一种分隔（"Sky disc" ≡ "Sky_disc"）。
     *  有的通道标签同时含空格和真下划线（"Immediate draw with minecraft:pipeline/entity_translucent"），
     *  只在白名单里存一种形态永远对不上，所以比对前把标签的空格也换成下划线。 */
    private static boolean mergeable(String label) {
        return MERGEABLE.contains(label) || MERGEABLE.contains(label.replace(' ', '_'));
    }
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

    void flushPendingBarriersOut() {
        if (pendingTransitionsOut.isEmpty()) return;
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
        // 真要发通道外屏障了：挂起通道先结束。空队列在上面直接返回，合并的下一份通道不受影响。
        endPassNow();
        java.util.LinkedHashMap<Long, java.util.List<PendingTransition>> groups = new java.util.LinkedHashMap<>();
        for (PendingTransition pending : pendingTransitionsOut) {
            // 入队之后到 flush 之前被关掉的，跳过：验证层会报 Invalid VkImage Object。
            if (pending.texture.isClosed()) continue;
            int srcStage = sourceStageForLayout(pending.sourceLayout);
            int dstStage = destinationStageForLayout(pending.targetLayout);
            long key = ((long) srcStage << 32) | (dstStage & 0xffffffffL);
            groups.computeIfAbsent(key, k -> new java.util.ArrayList<>(4)).add(pending);
        }
        pendingTransitionsOut.clear();
        try (MemoryStack stack = stackPush()) {
            for (java.util.Map.Entry<Long, java.util.List<PendingTransition>> group : groups.entrySet()) {
                long key = group.getKey();
                int srcStage = (int) (key >>> 32);
                int dstStage = (int) (key & 0xffffffffL);
                java.util.List<PendingTransition> list = group.getValue();
                VkImageMemoryBarrier.Buffer barriers = VkImageMemoryBarrier.calloc(list.size(), stack);
                for (int i = 0; i < list.size(); i++) {
                    PendingTransition pending = list.get(i);
                    VkImageMemoryBarrier barrier = barriers.get(i).sType$Default()
                            .oldLayout(pending.sourceLayout).newLayout(pending.targetLayout)
                            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .image(pending.texture.handle());
                    barrier.subresourceRange().aspectMask(LavaFlowVk.aspect(pending.texture.getFormat())).baseMipLevel(0)
                            .levelCount(pending.texture.getMipLevels()).baseArrayLayer(0).layerCount(pending.texture.getDepthOrLayers());
                    barrier.srcAccessMask(sourceAccessForLayout(pending.sourceLayout));
                    barrier.dstAccessMask(destinationAccessForLayout(pending.targetLayout));
                }
                if (TRANSITION_OUT_BATCH) {
                    pipelineBarrier(srcStage, dstStage, stack, null, null, barriers);
                    LavaFlowFrameStats.barrierRecorded();
                } else {
                    for (int i = 0; i < list.size(); i++) {
                        VkImageMemoryBarrier.Buffer one = VkImageMemoryBarrier.calloc(1, stack);
                        one.get(0).set(barriers.get(i));
                        pipelineBarrier(srcStage, dstStage, stack, null, null, one);
                        LavaFlowFrameStats.barrierRecorded();
                    }
                }
            }
        }
    }

    @Override public void clearColorTexture(GpuTexture gpuTexture, Vector4fc color) {
        closeDeferredPass("clearColorTexture");
        LavaFlowGpuTexture texture = texture(gpuTexture);
        boolean keepLayout = LavaFlowVk.clearGen() && texture.layout() == VK_IMAGE_LAYOUT_GENERAL;
        if (!keepLayout) {
            transition(texture, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            flushPendingBarriersOut();
        }
        try (MemoryStack stack = stackPush()) {
            VkClearColorValue clear = VkClearColorValue.calloc(stack).float32(stack.floats(color.x(), color.y(), color.z(), color.w()));
            VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(texture.getMipLevels()).baseArrayLayer(0).layerCount(texture.getDepthOrLayers());
            vkCmdClearColorImage(commandBuffer, texture.handle(),
                    keepLayout ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range);
        }
        if (!keepLayout) restoreSampledLayout(texture);
    }
    @Override public void clearColorAndDepthTextures(GpuTexture color, Vector4fc value, GpuTexture depth, double depthValue) {
        clearColorTexture(color, value); clearDepthTexture(depth, depthValue);
    }
    // 26.3 adds a mipLevel: the clear applies to one mip of both textures, so the attachment views,
    // the render area and the bounds check are all expressed in that mip's dimensions (as vanilla does).
    @Override public void clearColorAndDepthTextures(GpuTexture color, Vector4fc value, GpuTexture depth, double depthValue, int x, int y, int width, int height, int mipLevel) {
        LavaFlowGpuTexture colorTexture = texture(color);
        LavaFlowGpuTexture depthTexture = texture(depth);
        if (width <= 0 || height <= 0) return;
        if (x < 0 || y < 0 || x + width > color.getWidth(mipLevel) || y + height > color.getHeight(mipLevel)) {
            throw new IllegalArgumentException("Clear rectangle exceeds texture bounds");
        }
        // LavaFlowFrameStats.partialClear(); // dead code: partialClear never called in production
        // The two attachment views are reused, not created here and destroyed on the way out. This is the
        // only view churn LavaFlow manufactured itself, and a device run showed it was all of it: retired
        // views were exactly twice the partial clears, all of them labeled "UI items atlas" and
        // "UI items atlas depth". See LavaFlowGpuTexture.cachedClearView for the lifetime rule.
        GpuTextureView colorView = colorTexture.cachedClearView(mipLevel);
        GpuTextureView depthView = depthTexture.cachedClearView(mipLevel);
        RenderPassDescriptor descriptor = RenderPassDescriptor.builder(() -> "LavaFlow partial color/depth clear")
                .withColorAttachment(colorView)
                .withDepthAttachment(depthView)
                .withRenderArea(new RenderPass.RenderArea(0, 0, color.getWidth(mipLevel), color.getHeight(mipLevel)))
                .build();
        createRenderPass(descriptor);
        // vkCmdClearAttachments is recorded directly rather than through a draw, so the pass has
        // to be begun explicitly.
        activeRenderPass.ensureBegun();
        try (MemoryStack stack = stackPush()) {
            VkClearRect.Buffer rect = VkClearRect.calloc(1, stack).baseArrayLayer(0).layerCount(1);
            rect.rect().offset().set(x, y);
            rect.rect().extent().set(width, height);

            VkClearAttachment.Buffer attachments = VkClearAttachment.calloc(2, stack);
            attachments.get(0).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).colorAttachment(0);
            attachments.get(0).clearValue().color()
                    .float32(stack.floats(value.x(), value.y(), value.z(), value.w()));
            attachments.get(1).aspectMask(LavaFlowVk.aspect(depthTexture.getFormat()));
            attachments.get(1).clearValue().depthStencil().depth((float) depthValue).stencil(0);
            vkCmdClearAttachments(commandBuffer, attachments, rect);
        } finally {
            submitRenderPass();
        }
    }
    /** 同一帧内同一张深度图第二次清屏直接跳过（-Dlavaflow.noSkipRepeatDepthClear=true 退回）。 */
    /**
     * 曾经用来省掉"同帧第二次清同一张深度图"：只比 handle。但同一帧里两次清屏之间隔着一份通道，
     * 第二次（画手持物品前那一次）被跳过之后，手臂就拿世界的深度去做深度测试，近处方块会在手臂上
     * 切一刀。要跳过必须能证明"这张深度图自上次清屏后没有被任何东西写过"，26.3 没有那个记账
     * （26.4 用 depthClearPassEpoch 做），所以这里干脆不清不跳。
     */
    private static final boolean SKIP_REPEAT_DEPTH_CLEAR = !Boolean.getBoolean("lavaflow.noSkipRepeatDepthClear");
    private long lastDepthCleared;
    /**
     * 上次清深度之后开过几次通道。跳过重复清屏必须带上这一条：两次清之间若开过任何通道
     * （世界、实体、粒子），深度图里就有新内容，那一清必须发——否则第一人称手臂会拿世界的
     * 深度做测试，被近处方块切出一道口子。26.4 同源判据。
     */
    private long depthClearPassEpoch;
    private long renderPassEpoch;
    /** 深度清屏诊断，默认关闭：{@code -Dlavaflow.depthDebug=true} 才打，且只打前若干行。 */
    private static final boolean DEPTH_DEBUG = Boolean.getBoolean("lavaflow.depthDebug");
    private int depthDebugBudget = 40;

    void depthDebug(String message) {
        if (!DEPTH_DEBUG || depthDebugBudget-- <= 0) return;
        LavaFlowLog.info("depth", message);
    }

    private final java.util.LinkedHashMap<LavaFlowGpuTexture, Double> pendingDepthClears = new java.util.LinkedHashMap<>();
    /** 上一次当深度附件用的纹理；清它就能推迟到通道里做。 */
    private long lastDepthAttachment;

    void noteDepthAttachment(long handle) { lastDepthAttachment = handle; }

    boolean hasPendingDepthClear(LavaFlowGpuTexture texture) { return pendingDepthClears.containsKey(texture); }

    Double takePendingDepthClear(LavaFlowGpuTexture texture) { return pendingDepthClears.remove(texture); }

    /** 通道用不上这笔清屏时的退路：按旧写法立刻清掉（此时还没开通道，转换是合法的）。 */
    void flushPendingDepthClear(LavaFlowGpuTexture texture) {
        Double value = pendingDepthClears.remove(texture);
        if (value != null) clearDepthImmediate(texture, value);
    }

    /** 能当渲染目标的深度图：清屏推迟到通道里用 vkCmdClearAttachments 做，省掉两次整图布局转换。 */
    @Override public void clearDepthTexture(GpuTexture gpuTexture, double value) {
        LavaFlowGpuTexture texture = texture(gpuTexture);
        // 合并挂起时（上一份通道只是推迟结束），如果挂起通道的深度附件正是这张图，就在通道里用
        // vkCmdClearAttachments 清：对当前渲染通道的深度附件合法，语义不变（颜色保留、深度置 value），
        // 而合并不被收掉，省掉一次"结束通道+重开通道"的边界。26.3 真机日志里 clearDepthTexture
        // 收掉挂起合并约 2000 次/5s，是合并最大的杀手（Main / Item in hand / GUI before blur 各一份）。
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
        // 推迟到通道里清只在通道已经开着时才必要（通道内不能做布局转换）。通道没开就直接清掉：
        // 这样"画手持物品前清深度"一定发生在手持物品那份通道之前，不依赖"下一个用它的通道"是谁。
        boolean defer = renderPassOpen && texture.handle() == lastDepthAttachment;
        depthDebug("clear handle=" + Long.toHexString(texture.handle()) + " value=" + value
                + " passOpen=" + renderPassOpen + " lastDepthAttachment=" + Long.toHexString(lastDepthAttachment)
                + " -> " + (defer ? "deferred" : "immediate"));
        if (defer) {
            pendingDepthClears.put(texture, value);
            return;
        }
        clearDepthImmediate(texture, value);
    }

    /** 在挂起的（还开着的）通道里清深度，合并不收。清屏区域用挂起通道自己的渲染区域。 */
    private void clearDepthInsidePendingPass(LavaFlowGpuTexture texture, double value) {
        if (SKIP_REPEAT_DEPTH_CLEAR && lastDepthCleared == texture.handle()
                && depthClearPassEpoch == renderPassEpoch) {
            depthDebug("pending-pass repeat clear skipped");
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
        depthDebug("in-pass clear (merge kept) handle=" + Long.toHexString(texture.handle()) + " value=" + value);
        if (LavaFlowLog.MERGE_CANDIDATES && mergeKeepNotes.add("keep:" + pendingLabel)) {
            LavaFlowLog.mergeOnce("[lavaflow:merge-keep] 挂起的 " + pendingLabel + " 的深度清屏改为通道内清，合并不收");
        }
    }

    void clearDepthImmediate(LavaFlowGpuTexture texture, double value) {
        // 每帧两次整屏深度清各带两条整图布局转换；第二次清之后没有读者，直接跳过。
        if (SKIP_REPEAT_DEPTH_CLEAR && lastDepthCleared == texture.handle()
                && depthClearPassEpoch == renderPassEpoch) return;
        lastDepthCleared = texture.handle();
        depthClearPassEpoch = renderPassEpoch;
        boolean keepLayout = LavaFlowVk.clearGen() && texture.layout() == VK_IMAGE_LAYOUT_GENERAL;
        if (!keepLayout) {
            transition(texture, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            flushPendingBarriersOut();
        }
        try (MemoryStack stack = stackPush()) {
            VkClearDepthStencilValue clear = VkClearDepthStencilValue.calloc(stack).depth((float)value).stencil(0);
            VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack).aspectMask(LavaFlowVk.aspect(texture.getFormat()))
                    .baseMipLevel(0).levelCount(texture.getMipLevels()).baseArrayLayer(0).layerCount(texture.getDepthOrLayers());
            vkCmdClearDepthStencilImage(commandBuffer, texture.handle(),
                    keepLayout ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range);
        }
        if (!keepLayout) restoreSampledLayout(texture);
    }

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
        // 挂起的通道还没录 vkCmdEndRenderPass，vkCmdCopyBuffer 不许出现在渲染通道内（验证层会报，
        // 真机表现为 VK_ERROR_DEVICE_LOST）。deeba96 去掉这一句会让拷贝落进还开着的通道；
        // 合并救不回来可以再查挂起原因，非法录制不能留。
        closeDeferredPass("copyToBuffer");
        if (source.length() > destination.length()) throw new IllegalArgumentException("Destination buffer slice is too small");
        noteBufferTouched(buffer(source).handle());
        noteBufferTouched(buffer(destination).handle());
        if (!LavaFlowSync.NARROW_BARRIER) {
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
            // 同一片区域，写必须等那些读结束。只在通道外发：通道内 ALL_COMMANDS 非法（只允许图形
            // 阶段），TRANSFER 也不是图形阶段，通道内没有合法写法表达"等上一批读结束"。
            if (LavaFlowSync.COPY_WAR_BARRIER && !renderPassOpen && !warBarrierDoneThisFrame) {
                warBarrierDoneThisFrame = true;
                memoryBarrier(stack);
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
                pipelineBarrier(VK_PIPELINE_STAGE_TRANSFER_BIT, destinationStages, stack, null, barrier, null);
            } else if (LavaFlowSync.COPY_BARRIER_EAGER && !renderPassOpen) {
                // 每笔拷贝后立刻发一条全局屏障（官方写法）。与 26.4 同源，默认关。
                memoryBarrier(stack);
                LavaFlowFrameStats.barrierRecorded();
                LavaFlowFrameStats.copyBarrierRecorded();
            } else {
                // 默认：不再当场发全局屏障，只记下这笔写过的缓冲；下一个落账点（开通道、各类拷贝、
                // 或通道内立刻补）再发。真机 A/B 证明窄屏障会漏同步，画面表现为半透明表面的几何
                // 扭曲，见 LavaFlowSync 的说明。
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
        transition(texture, dstLayout);
        flushPendingBarriersOut();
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
            if (dstLayout != sampled) transition(texture, sampled);
        }
    }
    @Override public void copyTextureToBuffer(GpuTexture source, GpuBuffer target, long offset, Runnable callback, int mip) {
        copyTextureToBuffer(source, target, offset, callback, mip, 0, 0, source.getWidth(mip), source.getHeight(mip));
    }
    @Override public void copyTextureToBuffer(GpuTexture source, GpuBuffer target, long offset, Runnable callback, int mip, int x, int y, int width, int height) {
        closeDeferredPass("copyTextureToBuffer");
        flushBufferWriteBarrier();
        LavaFlowGpuTexture texture = texture(source);
        boolean keepLayout = LavaFlowVk.clearGen() && texture.layout() == VK_IMAGE_LAYOUT_GENERAL;
        if (!keepLayout) {
            transition(texture, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            flushPendingBarriersOut();
        }
        try (MemoryStack stack = stackPush()) {
            VkBufferImageCopy.Buffer copy = VkBufferImageCopy.calloc(1, stack).bufferOffset(offset);
            copy.imageSubresource().aspectMask(LavaFlowVk.aspect(source.getFormat())).mipLevel(mip).baseArrayLayer(0).layerCount(1);
            copy.imageOffset().set(x, y, 0); copy.imageExtent().set(width, height, 1);
            vkCmdCopyImageToBuffer(commandBuffer, texture.handle(),
                    keepLayout ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    ((LavaFlowGpuBuffer)target).handle(), copy);
        }
        restoreSampledLayout(texture);
        if (callback != null) device.afterSubmit(callback);
    }
    @Override public void copyTextureToTexture(GpuTexture source, GpuTexture target, int mip, int targetX, int targetY, int sourceX, int sourceY, int width, int height) {
        closeDeferredPass("copyTextureToTexture");
        flushBufferWriteBarrier();
        LavaFlowGpuTexture src = texture(source), dst = texture(target);
        transition(src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL); transition(dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        flushPendingBarriersOut();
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
     * 发一条屏障。有 synchronization2 就走 {@code vkCmdPipelineBarrier2KHR}，否则走 1.1 老入口。
     *
     * <p>26.3 的实例被 loader 限在 1.1，核心 1.3 的入口名不会被导出，所以这里只走扩展入口——
     * 这正是 41114be 在 26.4 上学到的：按"核心还是扩展"选入口，而不是按设备报的版本号。
     */
    private void pipelineBarrier(int srcStage, int dstStage, MemoryStack stack,
                                 VkMemoryBarrier.Buffer memory,
                                 VkBufferMemoryBarrier.Buffer buffers,
                                 VkImageMemoryBarrier.Buffer images) {
        // 按携带的屏障类型归类，只在这里记一次——调用点有七八处，逐个加会漂。与 26.4/26.2 同源。
        if (images != null) {
            LavaFlowFrameStats.imageBarrierRecorded();
            for (org.lwjgl.vulkan.VkImageMemoryBarrier b : images) {
                LavaFlowFrameStats.transitionPair(b.oldLayout(), b.newLayout());
            }
        }
        else if (buffers != null) LavaFlowFrameStats.bufferBarrierRecorded();
        else LavaFlowFrameStats.memoryBarrierRecorded();
        if (context.synchronization2() && !sync2Failed) {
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
        // 线程栈默认很小（真机设了 -Dorg.lwjgl.system.stackSize=320，即 320 KiB），首次载入图集
        // 一次要转 5742 条图片屏障，VkImageMemoryBarrier2KHR 一个 96 字节就是 538 KiB。超过阈值
        // 就改在后端堆上分配，否则 OutOfMemoryError 会从 createRenderPass 冲出去把游戏搞崩。
        int imageCount = images == null ? 0 : images.capacity();
        int bufferCount = buffers == null ? 0 : buffers.capacity();
        int memoryCount = memory == null ? 0 : memory.capacity();
        long bytes = (long) VkImageMemoryBarrier2KHR.SIZEOF * imageCount
                + (long) VkBufferMemoryBarrier2KHR.SIZEOF * bufferCount
                + (long) VkMemoryBarrier2KHR.SIZEOF * memoryCount
                + VkDependencyInfoKHR.SIZEOF;
        // 阈值 8 KiB（原来是 24 KiB）：线程栈 64 KiB 是整个线程共用的，LavaFlowDescriptorCache
        // 的批释放也可能同时在栈上占 8 KiB，两处各 8 KiB、合计 16 KiB，留足余量。
        boolean offStack = bytes > 8192;
        long heapMemory = 0;
        long heapBuffers = 0;
        long heapImages = 0;
        try {
            VkDependencyInfoKHR dependency = VkDependencyInfoKHR.calloc(stack).sType$Default();
            if (memoryCount > 0) {
                VkMemoryBarrier2KHR.Buffer converted;
                if (offStack) {
                    heapMemory = MemoryUtil.nmemCalloc(memoryCount, VkMemoryBarrier2KHR.SIZEOF);
                    if (heapMemory == 0) throw new OutOfMemoryError("nmemCalloc 失败: memory barriers=" + memoryCount);
                    converted = VkMemoryBarrier2KHR.create(heapMemory, memoryCount);
                } else {
                    converted = VkMemoryBarrier2KHR.calloc(memoryCount, stack);
                }
                for (int i = 0; i < memoryCount; i++) {
                    converted.get(i).sType$Default()
                            .srcStageMask(srcStage).dstStageMask(dstStage)
                            .srcAccessMask(memory.get(i).srcAccessMask())
                            .dstAccessMask(memory.get(i).dstAccessMask());
                }
                dependency.pMemoryBarriers(converted);
            }
            if (bufferCount > 0) {
                VkBufferMemoryBarrier2KHR.Buffer converted;
                if (offStack) {
                    heapBuffers = MemoryUtil.nmemCalloc(bufferCount, VkBufferMemoryBarrier2KHR.SIZEOF);
                    if (heapBuffers == 0) throw new OutOfMemoryError("nmemCalloc 失败: buffer barriers=" + bufferCount);
                    converted = VkBufferMemoryBarrier2KHR.create(heapBuffers, bufferCount);
                } else {
                    converted = VkBufferMemoryBarrier2KHR.calloc(bufferCount, stack);
                }
                for (int i = 0; i < bufferCount; i++) {
                    VkBufferMemoryBarrier source = buffers.get(i);
                    converted.get(i).sType$Default()
                            .srcStageMask(srcStage).dstStageMask(dstStage)
                            .srcAccessMask(source.srcAccessMask()).dstAccessMask(source.dstAccessMask())
                            .srcQueueFamilyIndex(source.srcQueueFamilyIndex())
                            .dstQueueFamilyIndex(source.dstQueueFamilyIndex())
                            .buffer(source.buffer()).offset(source.offset()).size(source.size());
                }
                dependency.pBufferMemoryBarriers(converted);
            }
            if (imageCount > 0) {
                VkImageMemoryBarrier2KHR.Buffer converted;
                if (offStack) {
                    heapImages = MemoryUtil.nmemCalloc(imageCount, VkImageMemoryBarrier2KHR.SIZEOF);
                    if (heapImages == 0) throw new OutOfMemoryError("nmemCalloc 失败: image barriers=" + imageCount);
                    converted = VkImageMemoryBarrier2KHR.create(heapImages, imageCount);
                } else {
                    converted = VkImageMemoryBarrier2KHR.calloc(imageCount, stack);
                }
                for (int i = 0; i < imageCount; i++) {
                    VkImageMemoryBarrier source = images.get(i);
                    converted.get(i).sType$Default()
                            .srcStageMask(srcStage).dstStageMask(dstStage)
                            .srcAccessMask(source.srcAccessMask()).dstAccessMask(source.dstAccessMask())
                            .oldLayout(source.oldLayout()).newLayout(source.newLayout())
                            .srcQueueFamilyIndex(source.srcQueueFamilyIndex())
                            .dstQueueFamilyIndex(source.dstQueueFamilyIndex())
                            .image(source.image());
                    VkImageSubresourceRange range = source.subresourceRange();
                    converted.get(i).subresourceRange()
                            .aspectMask(range.aspectMask())
                            .baseMipLevel(range.baseMipLevel())
                            .levelCount(range.levelCount())
                            .baseArrayLayer(range.baseArrayLayer())
                            .layerCount(range.layerCount());
                }
                dependency.pImageMemoryBarriers(converted);
            }
            if (!sync2Used) {
                sync2Used = true;
                System.err.println("[lavaflow] sync2 首次调用: src=0x" + Integer.toHexString(srcStage)
                        + " dst=0x" + Integer.toHexString(dstStage) + " core=false");
            }
            if (context.core13()) org.lwjgl.vulkan.VK13.vkCmdPipelineBarrier2(commandBuffer, dependency);
            else org.lwjgl.vulkan.KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer, dependency);
        } finally {
            if (heapMemory != 0) MemoryUtil.nmemFree(heapMemory);
            if (heapBuffers != 0) MemoryUtil.nmemFree(heapBuffers);
            if (heapImages != 0) MemoryUtil.nmemFree(heapImages);
        }
    }

    private void memoryBarrier(MemoryStack stack) {
        VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        pipelineBarrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, stack, barrier, null, null);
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
        try (MemoryStack stack = stackPush()) {
            if (renderPassOpen) {
                VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                        .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
                pipelineBarrier(VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT, stack, barrier, null, null);
            } else if (NARROW_COPY_BARRIER && context.synchronization2()) {
                // 精确掩码，与 26.4 同源（5f28cdb）：只对通道外的延迟屏障生效。
                VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                        .srcAccessMask(COPY_SRC_ACCESS)
                        .dstAccessMask(COPY_DST_ACCESS);
                pipelineBarrier(COPY_SRC_STAGES, COPY_DST_STAGES, stack, barrier, null, null);
            } else {
                memoryBarrier(stack);
            }
        }
        // 26.3 此前这两条都不计数（copy= 恒为 0）；与 26.4 对齐：发过就记。
        LavaFlowFrameStats.barrierRecorded();
        LavaFlowFrameStats.copyBarrierRecorded();
        bufferWriteBarrierPending = false;
        recentlyWrittenBuffers.clear();
    }

    boolean bufferWriteBarrierPending() { return bufferWriteBarrierPending; }

    boolean inPassBufferWritePending() { return inPassBufferWritePending; }

    /** 拆开通道后调用：把通道内记下的那几笔搬到通道外那一侧，交给 flushBufferWriteBarrier 发。 */
    void moveInPassBufferWriteBarriersOut() {
        if (!inPassBufferWritePending) return;
        inPassBufferWritePending = false;
        bufferWriteBarrierPending = true;
    }

    void markRenderPassOpen() { renderPassOpen = true; }

    /** 记下这笔拷贝写过的缓冲：之后若有拷贝要读它、或者要开始绘制，先补屏障。 */
    private void noteBufferWritten(GpuBufferSlice destination) {
        recentlyWrittenBuffers.add(buffer(destination).handle());
        bufferWriteBarrierPending = true;
        // 通道内不能就地发：写缓冲区的是 vkCmdCopyBuffer（TRANSFER），而通道内的屏障只许命名图形
        // 阶段，覆盖不到它的写。只记一笔，等下一个绘制前由 LavaFlowRenderPass 拆通道搬到外面发 ——
        // 等通道结束也不行，同一通道里后面那个绘制读的就是刚写过的缓冲。
        if (renderPassOpen) inPassBufferWritePending = true;
    }

    private static LavaFlowGpuBuffer buffer(GpuBufferSlice slice) { return (LavaFlowGpuBuffer)slice.buffer(); }
    private static LavaFlowGpuTexture texture(GpuTexture texture) { return (LavaFlowGpuTexture)texture; }

    private void restoreSampledLayout(LavaFlowGpuTexture texture) {
        if ((texture.usage() & GpuTexture.USAGE_TEXTURE_BINDING) != 0) {
            transition(texture, LavaFlowVk.sampledLayout());
        }
    }

    /**
     * 开始一批连续转换。批内的 {@link #transition} 只记账不发命令，由 {@link #transitionBatchEnd}
     * 按"源阶段→目的阶段"分组，每组只发一条 vkCmdPipelineBarrier。
     *
     * <p>为什么能合：一张通道开始前要转的附件/采样纹理是连着的几条转换，彼此之间没有数据依赖，
     * 位置也一样（都在同一个 vkCmdBeginRenderPass 之前）。逐条发时每一条都是一次全图转换 + 一次
     * tile 冲刷，合起来只是把同样的事一次说完。
     */
    void transitionBatchBegin() {
        if (!TRANSITION_BATCH) return;
        transitionBatching = true;
        transitionBatch.clear();
    }

    /** 结束一批：把攒下的转换按阶段对分组发掉。 */
    void transitionBatchEnd() {
        if (!transitionBatching) return;
        transitionBatching = false;
        flushTransitionBatch();
    }

    private void flushTransitionBatch() {
        if (transitionBatch.isEmpty()) return;
        endPassNow();
        try (MemoryStack stack = stackPush()) {
            emitTransitionGroups(stack, transitionBatch);
        }
        transitionBatch.clear();
    }

    private void emitTransitionGroups(MemoryStack stack, java.util.List<PendingTransition> batch) {
        java.util.List<java.util.List<PendingTransition>> groups = new java.util.ArrayList<>();
        java.util.List<Integer> srcStages = new java.util.ArrayList<>();
        java.util.List<Integer> dstStages = new java.util.ArrayList<>();
        for (PendingTransition pt : batch) {
            if (pt.texture.isClosed()) continue;
            int src = sourceStageForLayout(pt.sourceLayout);
            int dst = destinationStageForLayout(pt.targetLayout);
            int group = -1;
            for (int i = 0; i < srcStages.size(); i++) {
                if (srcStages.get(i) == src && dstStages.get(i) == dst) { group = i; break; }
            }
            if (group == -1) {
                group = srcStages.size();
                srcStages.add(src);
                dstStages.add(dst);
                groups.add(new java.util.ArrayList<>());
            }
            groups.get(group).add(pt);
        }
        for (int g = 0; g < groups.size(); g++) {
            java.util.List<PendingTransition> members = groups.get(g);
            if (members.isEmpty()) continue;
            VkImageMemoryBarrier.Buffer barriers = VkImageMemoryBarrier.calloc(members.size(), stack);
            for (int i = 0; i < members.size(); i++) {
                PendingTransition pt = members.get(i);
                barriers.get(i).sType$Default()
                        .oldLayout(pt.sourceLayout).newLayout(pt.targetLayout)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(pt.texture.handle());
                barriers.get(i).subresourceRange().aspectMask(LavaFlowVk.aspect(pt.texture.getFormat()))
                        .baseMipLevel(0).levelCount(pt.texture.getMipLevels())
                        .baseArrayLayer(0).layerCount(pt.texture.getDepthOrLayers());
                barriers.get(i).srcAccessMask(sourceAccessForLayout(pt.sourceLayout));
                barriers.get(i).dstAccessMask(destinationAccessForLayout(pt.targetLayout));
            }
            barriers.flip();
            pipelineBarrier(srcStages.get(g), dstStages.get(g), stack, null, null, barriers);
            LavaFlowFrameStats.barrierRecorded();
        }
    }

    /** 一笔待发的布局转换。 */
    private static final class PendingTransition {
        final LavaFlowGpuTexture texture;
        final int sourceLayout;
        final int targetLayout;

        PendingTransition(LavaFlowGpuTexture texture, int sourceLayout, int targetLayout) {
            this.texture = texture;
            this.sourceLayout = sourceLayout;
            this.targetLayout = targetLayout;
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
