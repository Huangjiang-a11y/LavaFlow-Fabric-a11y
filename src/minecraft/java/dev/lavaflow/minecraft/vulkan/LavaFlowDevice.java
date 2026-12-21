package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.*;
import com.mojang.renderpearl.api.commands.*;
import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.backend.api.*;
import com.mojang.renderpearl.api.textures.*;
import org.lwjgl.vulkan.VkPhysicalDeviceLimits;
import net.minecraft.client.Minecraft;

import java.nio.ByteBuffer;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.VK_API_VERSION_1_1;

/** Minecraft-facing device backed only by LavaFlow-owned Vulkan objects. */
public final class LavaFlowDevice implements GpuDeviceBackend {
    private static final System.Logger LOGGER = System.getLogger("LavaFlow");
    private final LavaFlowVulkanContext context;
    private final DeviceInfo deviceInfo;
    private final LavaFlowCommandEncoder commandEncoder;
    private List<AutoCloseable> deferred = new ArrayList<>();
    // 诊断事件（buffer 退休/销毁、indirect 主机路径）：-Dlavaflow.debugBuffers 打开时写进
    // logs/lavaflow-debug.log。以前是 16 条环形缓冲直接画到 F3 上，每帧被覆盖成一片刷屏，
    // 既看不清也留不下；改成落盘后 F3 只留一行汇总（条数 + 文件路径）。
    // 文件每次启动重建，写满 DEBUG_FILE_CAP 就停写并在末尾留一行说明，避免长时间会话把存储写爆。
    public static final boolean DEBUG_BUFFERS = Boolean.getBoolean("lavaflow.debugBuffers");
    private static final int DEBUG_QUEUE_CAP = 8192;
    private static final int DEBUG_BATCH_MAX = 4096;
    private static final long DEBUG_FILE_CAP = 32L << 20;
    // 收件箱与写盘分开：recordDebug 在渲染线程上被每笔 buffer 关闭调用，只允许往队列里塞一行就返回；
    // 开文件、拼接、flush 全在 DEBUG_WRITER 线程上做。这两件事以前在同一个 synchronized 方法里，
    // 开着 debugBuffers 去量帧时间，量到的其实是渲染线程在等磁盘。
    private static final Deque<String> debugQueue = new ArrayDeque<>();
    private static Thread debugWriterThread;
    private static Path debugLogPath;
    private static long debugEventCount;
    private static long debugDropped;
    private static boolean debugCapped;
    private static boolean debugStopRequested;
    private List<Runnable> callbacks = new ArrayList<>();
    // A batch in flight keeps the lists it was handed until its fence signals, so the fields cannot
    // simply be swapped: the replacements are recycled here instead. Only frames that actually retire
    // something used to pay for these, and now they do not — see detachSubmitBatch.
    private final Deque<List<AutoCloseable>> freeResourceLists = new ArrayDeque<>();
    private final Deque<List<Runnable>> freeCallbackLists = new ArrayDeque<>();
    private SubmitBatch completingBatch;
    private LavaFlowDescriptorCache descriptorCache;
    private boolean closed;

    static final class SubmitBatch {
        final List<AutoCloseable> resources;
        final List<Runnable> callbacks;

        SubmitBatch(List<AutoCloseable> resources, List<Runnable> callbacks) {
            this.resources = resources;
            this.callbacks = callbacks;
        }
    }

    public LavaFlowDevice() {
        // 启动时说明这一局用哪种绑定去重组合：日志自己回答"这是开着去重跑的，还是关着跑的"。
        LavaFlowLog.configSummary();
        LavaFlowElision.logConfiguration();
        // 布局实验的开关必须在日志里能看见，否则 A/B 跑完分不清哪一局是哪种模式。
        LavaFlowLog.info("config", "attachmentGeneral=" + LavaFlowVk.attachmentGeneral());
        LavaFlowLog.info("config", "clearGen=" + LavaFlowVk.clearGen());
        LavaFlowSync.logConfiguration();
        this.context = new LavaFlowVulkanContext();
        context.attachDevice(this);
        this.descriptorCache = new LavaFlowDescriptorCache(context, this);
        VkPhysicalDeviceLimits limits = context.properties().limits();
        int maxAnisotropy = Math.max(1, (int)limits.maxSamplerAnisotropy());
        long maxMemoryAllocationSize = context.maxMemoryAllocationSize();
        // Interleaved multi-draw is emulated as a loop of single indexed draws, so no device limit
        // constrains how many draws one call may carry.
        int maxInterleavedDraws = Integer.MAX_VALUE;
        int physMaxTex = limits.maxImageDimension2D();
        // Trust the hardware-reported maxImageDimension2D when it is at least 4096. On modern
        // desktop GPUs (GTX 1080 Ti / RTX 4090 etc.) that value is 16384; clamping to 8192 here
        // would waste VRAM headroom. Fall back to 4096 only when the driver reports something
        // smaller (the Mali-G76 bug returns 0 here) — 4096 is the lowest value that still covers
        // every vanilla texture, so the fallback costs less memory if the report was wrong.
        //
        // -Dlavaflow.forceMaxTextureSize=N 直接指定，绕过驱动自报（N 仍会被设备上限夹住：
        // 强制超过驱动能力只会在分配时失败）。
        int forcedTex = Integer.getInteger("lavaflow.forceMaxTextureSize", 0);
        int maxTex;
        if (forcedTex > 0) {
            maxTex = physMaxTex > 0 ? Math.min(forcedTex, physMaxTex) : forcedTex;
            if (maxTex != forcedTex) {
                LOGGER.log(System.Logger.Level.WARNING, "lavaflow.forceMaxTextureSize=" + forcedTex
                        + LavaFlowLog.t(" 超过设备上限，已夹到 ", " exceeds the device limit, clamped to ") + maxTex);
            }
        } else {
            maxTex = physMaxTex >= 4096 ? physMaxTex : 4096;
        }
        LOGGER.log(System.Logger.Level.INFO, "LavaFlow maxTextureSize=" + maxTex
                + (forcedTex > 0 ? LavaFlowLog.t("（强制指定）", " (forced)") : "")
                + "; device raw limits.maxImageDimension2D=" + physMaxTex);
        // 只有原生 multiDrawIndirect 才值得让 MC 走间接地形路。Minecraft 的
        // LevelRenderer.multiDrawIndirectAvailable 只看这个上限 > 0 且 nonZeroFirstInstance，
        // 报 Integer.MAX_VALUE 会让它在没有原生多绘制的设备（Mali-G76：feature=false、
        // raw limit=1）上仍选 prepareChunkRendersIndirect：CPU 先把命令写进映射缓冲，后端
        // 读回再逐条展开成 vkCmdDrawIndexed，与直接路下标数量相同却多了打包/回读。
        // 报 0 让它退回 DrawSeparate，前端直接逐条 drawIndexed，没有间接参数缓冲。
        // 后端对显式 drawIndexedIndirect(count>1) 的展开仍保留，供其他调用方使用。
        int maxIndirectDraws = context.multiDrawIndirect()
                ? Math.max(1, limits.maxDrawIndirectCount())
                : 0;
        // 这一行是给"驱动少报 feature"这件事留的证据：multiDrawIndirect 报 false 时我们并排打出设备
        // 自报的 limits.maxDrawIndirectCount。它大于 1 说明硬件层面允许一个间接命令带多条，只是驱动
        // 没把那个 feature 报成 true——两者不一致时，能不能用就是实测问题了，不是推断问题。
        LOGGER.log(System.Logger.Level.INFO,
                "LavaFlow multiDrawIndirect feature={0}, raw limits.maxDrawIndirectCount={1}",
                context.multiDrawIndirect(), limits.maxDrawIndirectCount());
        // 26.4-snapshot-8 给 DeviceLimits 追加了 maxTexelBufferElements（放在最后）；官方 Vulkan 后端
        // 直接报 VkPhysicalDeviceLimits.maxTexelBufferElements，这里照做，不做裁剪。
        DeviceLimits blazeLimits = new DeviceLimits(maxAnisotropy, (int)limits.minUniformBufferOffsetAlignment(),
                maxTex, maxMemoryAllocationSize, maxInterleavedDraws,
                maxIndirectDraws, (int)limits.maxTexelBufferElements());
        // The multi-draw capabilities describe what LavaFlow's render pass accepts, not what the Vulkan
        // device exposes natively. Each is emulated with a loop of core Vulkan commands when the device
        // lacks the corresponding feature, so the Blaze3D-level capability holds on every supported
        // device. Advertising multiDrawDirectInterleaved matters for throughput: it lets callers pack
        // draws into a plain CPU array instead of an indirect-parameter buffer, which on tile-based GPUs
        // is host-visible memory the GPU has to read back once per draw.
        boolean multiDrawDirectInterleaved = !Boolean.getBoolean("lavaflow.forceNoMultiDrawDirect");
        // 26.4-snapshot-5 prepended dxgiSurface to DeviceFeatures; the remaining eight keep their
        // 26.3 meaning and values. dxgiSurface reports whether a D3D12 swapchain can be presented,
        // and LavaFlow only ever presents a plain Vulkan swapchain, so it stays false.
        // wireframeFillMode reports the Vulkan fillModeNonSolid capability, which
        // is what actually gates PolygonMode.LINE pipelines in LavaFlowRenderPipeline.
        // 照实报设备的 drawIndirectFirstInstance。以前这一位写死 false，而 MC 的
        // RenderSystem.isMultidrawIndirectAvailable() 要求它为 true 才走打包的间接地形路，
        // 所以真机 F3 一直是 Multi-draw: Off。要退回旧行为：-Dlavaflow.forceNoNonZeroFirstInstance=true。
        boolean nonZeroFirstInstance = context.drawIndirectFirstInstance();
        DeviceFeatures features = new DeviceFeatures(false, context.fillModeNonSolid(), false,
                multiDrawDirectInterleaved, false, true, true, nonZeroFirstInstance, true);
        // 诊断（只打日志）：把我们报给 Blaze3D 的那几位原样打出来，和设备真值并列看。
        // nonZeroFirstInstance 已改为照设备真值报（见上面的声明），MC 的
        // RenderSystem.isMultidrawIndirectAvailable() 要求它为 true 才走打包的间接地形路。
        LOGGER.log(System.Logger.Level.INFO,
                "LavaFlow reports to Blaze3D: multiDrawIndirect={0}, nonZeroFirstInstance={1}, "
                        + "maxDrawIndirectDrawCount={2}, multiDrawDirectInterleaved={3}, persistentMapping={4}",
                features.multiDrawIndirect(), features.nonZeroFirstInstance(),
                blazeLimits.maxDrawIndirectDrawCount(), features.multiDrawDirectInterleaved(),
                features.persistentMapping());
        // Reported to Minecraft as HintsAndWorkarounds.writeToBufferIsSlow, which StagingBuffer.create
        // reads together with DeviceFeatures.persistentMapping to choose between its persistently mapped
        // ring buffer and its CPU staging buffer. (See the argument below for the bytecode: the mapped
        // path needs this hint true.)
        //
        // It defaults to false, i.e. the CPU staging buffer, because the first device run with it enabled
        // lost the device a few seconds after entering the world and the cause is not yet isolated. An
        // unverified path does not get to be the default; -Dlavaflow.persistentStaging=true turns it on for
        // the comparison run that will tell us whether the hint is implicated at all.
        // 默认让 MC 走常驻映射的环形缓冲（快路）：只有这一位为 true 且 DeviceFeatures.persistentMapping
        // 也为 true，StagingBuffer 才会选它；否则每笔顶点上传都走 MC 自己的 CPU 暂存缓冲，一次临时分配
        // 加一次设备侧拷贝。26.4 曾因怀疑它与设备丢失有关而收回默认，后查明真凶是纹理视图缓存
        // （26.3/26.2 从无此物，见 33650dc 那条回退），故两边统一恢复为默认开。
        // 退回旧路：-Dlavaflow.forceCpuStagingBuffer=true（26.3 发布过的开关名），
        // -Dlavaflow.persistentStaging=true 亦认（26.4 用的名字，显式置 true 即维持默认）。
        boolean writeToBufferIsSlow = !Boolean.getBoolean("lavaflow.forceCpuStagingBuffer")
                || Boolean.getBoolean("lavaflow.persistentStaging");
        DeviceType type = switch (context.properties().deviceType()) {
            case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU -> DeviceType.INTEGRATED;
            case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU -> DeviceType.DISCRETE;
            case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU -> DeviceType.VIRTUAL;
            case VK_PHYSICAL_DEVICE_TYPE_CPU -> DeviceType.CPU;
            default -> DeviceType.OTHER;
        };
        Set<String> backendExtensions = new HashSet<>();
        backendExtensions.add("VK_KHR_swapchain");
        if (context.pushDescriptors()) backendExtensions.add("VK_KHR_push_descriptor");
        if (context.dynamicRendering()) backendExtensions.add("VK_KHR_dynamic_rendering");
        if (context.vertexAttributeDivisor()) backendExtensions.add("VK_EXT_vertex_attribute_divisor");
        LOGGER.log(System.Logger.Level.INFO,
                "Vulkan capabilities: featureLevel={0}.{1} (device reports {2}.{3}.{4}), "
                        + "dynamicRendering={5}, synchronization2={6} (core={7}), pushDescriptors={8}, "
                        + "multiDrawIndirect={9}, fillModeNonSolid={10}, vertexAttributeDivisor={11}",
                context.featureLevel() >>> 22, (context.featureLevel() >>> 12) & 0x3FF,
                context.probedApiVersion() >>> 22, (context.probedApiVersion() >>> 12) & 0x3FF,
                context.probedApiVersion() & 0xFFF,
                context.dynamicRendering(),
                context.synchronization2(), context.synchronization2Core(),
                context.pushDescriptors(), context.multiDrawIndirect(),
                context.fillModeNonSolid(), context.vertexAttributeDivisor());
        deviceInfo = new DeviceInfo(context.deviceName(), vendorName(context.properties().vendorID()),
                driverInfo(context), true,
                // Exactly "Vulkan", matching the name Minecraft's own backend reports. Mods select
                // their Vulkan code paths by comparing this string with equals — Distant Horizons
                // picks its OpenGL renderer for anything else — so a distinctive name here would
                // route them onto paths that cannot run. LavaFlow identifies itself in driverInfo.
                "Vulkan", limits.timestampPeriod(), blazeLimits, features,
                Set.copyOf(backendExtensions),
                // The first hint decides where vertex uploads go. StagingBuffer.create reads it together
                // with DeviceFeatures.persistentMapping and only then picks its persistently mapped ring
                // buffer; with it false Minecraft uses its CPU staging buffer instead, which calls
                // writeToBuffer for every upload — a transient allocation plus a device-side copy each
                // time. LavaFlow's mappable memory is HOST_COHERENT, so the ring buffer is the cheaper
                // path when it works — but the first device run with it enabled lost the device seconds
                // after entering the world and the cause is not isolated yet, so it is off by default and
                // -Dlavaflow.persistentStaging=true is the switch that turns it on for the A/B run.
                // The third is 26.4's isExplicitDepthRequired: LavaFlow's legacy render-pass path accepts
                // a pass with no depth attachment, which is exactly the case that hint exists to flag. The
                // indirect-draw hint stays false too, because that emulation is exercised by the
                // baselineDevice switch rather than being a known-bad path.
                // 26.4-snapshot-5 dropped needsImeFullscreenWorkaround, the one that used to be
                // first: it flags that the IME needs a fullscreen workaround, a Windows input
                // concern a Vulkan backend never reports.
                new HintsAndWorkarounds(writeToBufferIsSlow, false, false, false), type);
        LOGGER.log(System.Logger.Level.INFO, "LavaFlow hints: writeToBufferIsSlow=" + writeToBufferIsSlow
                + ", anisotropyHasKnownIssues=false,"
                + " isExplicitDepthRequired=false, multiDrawIndirectHasKnownIssues=false");
        commandEncoder = new LavaFlowCommandEncoder(this);
    }

    private static String vendorName(int id) {
        return switch (id) {
            case 0x1002 -> "AMD"; case 0x10DE -> "NVIDIA"; case 0x8086 -> "Intel";
            case 0x13B5 -> "ARM"; case 0x5143 -> "Qualcomm"; default -> "0x" + Integer.toHexString(id);
        };
    }

    /**
     * The debug-screen driver line. Minecraft's debug overlay prints {@code backendName + " " +
     * driverInfo}, and the backend name is fixed to exactly "Vulkan" (see the constructor), so this
     * method supplies everything after that: the instance version LavaFlow requested, the highest
     * version the physical device actually supports, the driver version, and LavaFlow's own identity,
     * e.g. "1.1 (device 1.4.341) driver 610.43.3 LavaFlow 0.1.0-alpha".
     */
    private static String driverInfo(LavaFlowVulkanContext context) {
        int deviceApi = context.properties().apiVersion();
        int driver = context.properties().driverVersion();
        // NVIDIA packs its driver version 10.8.8.6 instead of Vulkan's standard 10.10.12 split.
        String driverVersion = context.properties().vendorID() == 0x10DE
                ? (driver >>> 22) + "." + ((driver >>> 14) & 0xFF) + "." + ((driver >>> 6) & 0xFF)
                : VK_VERSION_MAJOR(driver) + "." + VK_VERSION_MINOR(driver) + "." + VK_VERSION_PATCH(driver);
        return VK_VERSION_MAJOR(context.instanceApiVersion()) + "." + VK_VERSION_MINOR(context.instanceApiVersion())
                + " (device " + VK_VERSION_MAJOR(deviceApi) + "." + VK_VERSION_MINOR(deviceApi) + "."
                + VK_VERSION_PATCH(deviceApi) + ") driver " + driverVersion
                + " LavaFlow " + LavaFlowVersion.version() + " (" + LavaFlowVersion.commit() + ")";
    }

    LavaFlowVulkanContext context() { return context; }
    LavaFlowDescriptorCache descriptorCache() { return descriptorCache; }

    /**
     * Retires the cached descriptor sets and buffer views that reference {@code handle}, because
     * that resource is going away. Called from resource destruction.
     */
    void invalidateDescriptorCache(long handle) { descriptorCache.invalidate(handle); }

    synchronized void defer(AutoCloseable resource) {
        (completingBatch == null ? deferred : completingBatch.resources).add(resource);
    }
    synchronized void afterSubmit(Runnable callback) { callbacks.add(callback); }
    synchronized SubmitBatch detachSubmitBatch(AutoCloseable transientResources) {
        if (transientResources != null) deferred.add(transientResources);
        if (deferred.isEmpty() && callbacks.isEmpty()) return null;
        SubmitBatch batch = new SubmitBatch(deferred, callbacks);
        deferred = freeResourceLists.isEmpty() ? new ArrayList<>() : freeResourceLists.pop();
        callbacks = freeCallbackLists.isEmpty() ? new ArrayList<>() : freeCallbackLists.pop();
        return batch;
    }
    synchronized void completeSubmit(SubmitBatch batch) {
        if (batch == null) return;
        RuntimeException failure = null;
        completingBatch = batch;
        // 索引遍历而非 for-each：close() 可能在同一线程内重入 defer()，
        // 而 defer() 在 completingBatch!=null 时会向本批 resources 追加，
        // 改变 ArrayList 结构。索引遍历不触发 Iterator 的 fail-fast，
        // 且能照原意把遍历期追加的资源一并回收。
        int closedResources = 0;
        for (int i = 0; i < batch.resources.size(); i++) {
            try {
                batch.resources.get(i).close();
            } catch (Exception e) {
                if (failure == null) failure = new RuntimeException(e);
            }
            closedResources = i + 1;
        }
        try {
            for (int i = 0; i < batch.callbacks.size(); i++) {
                try {
                    batch.callbacks.get(i).run();
                } catch (Exception e) {
                    if (failure == null) failure = new RuntimeException(e);
                }
            }
        } finally {
            // 必须无条件执行：回调一旦抛异常而这里被跳过，completingBatch 会永远停在非 null，
            // 之后的 defer() 会把资源塞进一个已经回收完的批次，两个列表也再不会回到池里。
            completingBatch = null;
            // 回调里若又 defer() 了什么，它落在本批 resources 的尾部，而上面那轮遍历已经过去了；
            // 这里补收一遍，否则下面的 clear() 会连列表一起把它们丢掉（泄漏）。先置空 completingBatch
            // 再收，close() 期间新来的 defer 才会落到下一个批次而不是这个即将被清空的列表。今天
            // afterSubmit 没有调用者，这一步是防住将来。
            for (int i = closedResources; i < batch.resources.size(); i++) {
                try {
                    batch.resources.get(i).close();
                } catch (Exception e) {
                    if (failure == null) failure = new RuntimeException(e);
                }
            }
            // The only holder of a batch is the submit slot, and it drops its reference the moment this
            // returns, so the lists are free to hand out again. Clearing is part of that: a recycled list
            // must not carry the previous batch's contents.
            batch.resources.clear();
            batch.callbacks.clear();
            freeResourceLists.push(batch.resources);
            freeCallbackLists.push(batch.callbacks);
        }
        if (failure != null) throw failure;
    }
    synchronized void completePending() { completeSubmit(detachSubmitBatch(null)); }

    @Override public GpuSurfaceBackend createSurface(long window, BooleanSupplier isIconified, boolean dxgi) {
        if (window == 0) throw new IllegalArgumentException("window must be valid");
        // 26.4-snapshot-5 added the dxgi flag: the caller asks for a D3D12 swapchain rather than a
        // plain window surface. LavaFlow has only the latter, and DeviceFeatures.dxgiSurface is
        // false, so the request is refused the way Minecraft's own Vulkan backend refuses it.
        if (dxgi) throw new IllegalArgumentException("DXGI surface unavailable");
        // isIconified is unused: LavaFlow throttles through the swapchain present mode instead.
        return new LavaFlowGpuSurface(this, window);
    }
    @Override public CommandEncoderBackend createCommandEncoder() { ensureOpen(); return commandEncoder; }
    @Override public GpuSampler createSampler(AddressMode u, AddressMode v, FilterMode min, FilterMode mag, int anisotropy, OptionalDouble maxLod) {
        ensureOpen(); return new LavaFlowGpuSampler(this, u, v, min, mag, anisotropy, maxLod);
    }
    // 26.3 dropped createTexture(Supplier) from GpuDeviceBackend; the frontend now unwraps the
    // label and calls createTexture(String, ...) below. Removed rather than kept as a local
    // convenience because nothing inside LavaFlow calls it either.
    @Override public GpuTexture createTexture(String label, int usage, GpuFormat format, int width, int height, int layers, int mips) {
        ensureOpen(); return new LavaFlowGpuTexture(this, usage, label, format, width, height, layers, mips);
    }
    // No longer part of GpuDeviceBackend (the frontend owns the single-argument overload in 26.3),
    // but LavaFlowCommandEncoder still calls it, so it stays as an ordinary method.
    public GpuTextureView createTextureView(GpuTexture texture) { return createTextureView(texture, 0, texture.getMipLevels()); }
    @Override public GpuTextureView createTextureView(GpuTexture texture, int baseMip, int mips) {
        ensureOpen(); return new LavaFlowGpuTextureView(this, (LavaFlowGpuTexture)texture, baseMip, mips);
    }
    @Override public GpuBuffer createBuffer(Supplier<String> label, int usage, long size) {
        ensureOpen(); return new LavaFlowGpuBuffer(this, usage, size);
    }
    @Override public GpuBuffer createBuffer(Supplier<String> label, int usage, ByteBuffer initialData) {
        LavaFlowGpuBuffer buffer = new LavaFlowGpuBuffer(this, usage | GpuBuffer.USAGE_COPY_DST,
                initialData.remaining());
        commandEncoder.writeToBuffer(buffer.slice(), initialData);
        return buffer;
    }
    @Override public List<String> getLastDebugMessages() { return List.of(); }

    public static synchronized void recordDebug(String message) {
        debugEventCount++;
        if (debugCapped) return;
        if (debugQueue.size() >= DEBUG_QUEUE_CAP) {
            // 写盘跟不上就不再排队：丢掉的条数会出现在 F3 汇总里，好过让渲染线程陪着堆内存。
            debugDropped++;
            return;
        }
        boolean wasEmpty = debugQueue.isEmpty();
        debugQueue.addLast(message);
        if (debugWriterThread == null) {
            debugWriterThread = new Thread(LavaFlowDevice::runDebugWriter, "LavaFlow debug log");
            debugWriterThread.setDaemon(true);
            debugWriterThread.start();
        }
        // 只有从空变非空才叫醒写线程：每笔 buffer 关闭都通知一次的话，通知本身就成了新开销。
        if (wasEmpty) LavaFlowDevice.class.notifyAll();
    }

    /** Number of diagnostic events emitted this session, for the one-line F3 summary. */
    public static synchronized long debugEventCount() { return debugEventCount; }

    /** Where this session's diagnostic events are being written. */
    public static synchronized Path debugLogPath() { return pathOfDebugLog(); }

    private static Path pathOfDebugLog() {
        if (debugLogPath != null) return debugLogPath;
        Path base;
        try {
            Minecraft minecraft = Minecraft.getInstance();
            // 没拿到实例前不缓存：那时还没有 gameDirectory，缓存下来会让整局日志落错地方。
            if (minecraft == null) return Path.of(".").resolve("logs").resolve("lavaflow-debug.log");
            base = minecraft.gameDirectory.toPath();
        } catch (Throwable ignored) {
            return Path.of(".").resolve("logs").resolve("lavaflow-debug.log");
        }
        debugLogPath = base.resolve("logs").resolve("lavaflow-debug.log");
        return debugLogPath;
    }

    /** 写线程主体：攒一批再 flush 一次，队列空时睡在监视器上，不空转。 */
    private static void runDebugWriter() {
        Path path = pathOfDebugLog();
        try {
            Files.createDirectories(path.getParent());
            try (BufferedWriter writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                writer.write("=== " + java.time.OffsetDateTime.now().withNano(0) + " debugBuffers session ===");
                writer.write(System.lineSeparator());
                writer.flush();
                long bytes = 0;
                List<String> batch = new ArrayList<>(DEBUG_BATCH_MAX);
                while (true) {
                    boolean closing;
                    synchronized (LavaFlowDevice.class) {
                        while (debugQueue.isEmpty() && !debugStopRequested) LavaFlowDevice.class.wait();
                        closing = debugQueue.isEmpty();
                        while (!debugQueue.isEmpty() && batch.size() < DEBUG_BATCH_MAX) batch.add(debugQueue.pollFirst());
                    }
                    if (!batch.isEmpty()) {
                        for (String line : batch) {
                            writer.write(line);
                            writer.write(System.lineSeparator());
                            bytes += line.length() + 1;
                        }
                        batch.clear();
                        writer.flush();
                    }
                    if (closing) {
                        // 队列已空且被要求退出：留一行收尾，正常关闭时这一段总会出现在文件末尾。
                        writer.write("=== " + java.time.OffsetDateTime.now().withNano(0) + " session end ===");
                        writer.write(System.lineSeparator());
                        writer.flush();
                        return;
                    }
                    if (bytes >= DEBUG_FILE_CAP) {
                        writer.write("=== 已达 " + (DEBUG_FILE_CAP >> 20) + " MiB 上限，后续事件不再写入 ===");
                        writer.write(System.lineSeparator());
                        writer.flush();
                        synchronized (LavaFlowDevice.class) {
                            debugCapped = true;
                            debugQueue.clear();
                        }
                        return;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopDebugWriter(e);
        } catch (IOException e) {
            stopDebugWriter(e);
        }
    }

    /**
     * 停止写线程：让它把队列里剩下的写完再退出，最多等 2 秒——半截日志也比没有强，但不能为了
     * 收尾把游戏关不掉。
     */
    private static void stopDebugWriter() {
        Thread thread;
        synchronized (LavaFlowDevice.class) {
            debugStopRequested = true;
            LavaFlowDevice.class.notifyAll();
            thread = debugWriterThread;
        }
        if (thread == null) return;
        try {
            thread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void stopDebugWriter(Exception cause) {
        synchronized (LavaFlowDevice.class) {
            debugCapped = true;
            debugQueue.clear();
        }
        LOGGER.log(System.Logger.Level.WARNING,
                LavaFlowLog.t("LavaFlow 诊断日志写入失败，后续事件只计数不落盘",
                        "LavaFlow diagnostic log write failed; later events are counted only"), cause);
    }

    /** Events dropped because the writer could not keep up, for the one-line F3 summary. */
    public static synchronized long debugDropped() { return debugDropped; }
    /**
     * Whether the frontend resolves the names of the objects it asks us to create.
     *
     * <p>This is not a hint we are free to ignore: {@code FrontendGpuDevice.createTexture} resolves a
     * texture's label supplier only when this is true, and passes null otherwise. Returning false --
     * as this did -- therefore makes every texture created through the frontend anonymous. That went
     * unnoticed until the churn report needed names for the views it was retiring and could only say
     * {@code [unlabeled 16x16 RGBA8_UNORM mips=1 layers=1 usage=0x5]}.
     *
     * <p>Tied to the diagnostics that read those names rather than left always-on, so a normal run
     * does no label formatting it will never look at. The frontend's only other use of this flag is
     * Minecraft's F3 report, which appends {@link #getLastDebugMessages()} -- empty here either way.
     */
    @Override public boolean isDebuggingEnabled() { return LavaFlowFrameStats.enabled(); }
    /**
     * Compiles a backend render pipeline.
     *
     * <p>The work is deferred into the returned {@code Pending}: the frontend holds the compiled SPIR-V
     * until it calls {@code finishCompile()}, and releases the modules once that returns. The frontend
     * also owns pipeline caching (its {@code PipelineCache}, keyed by {@code RenderPipeline}), so no
     * cache lives here -- a backend pipeline exists exactly as long as the frontend keeps it.
     */
    @Override public BackendRenderPipeline.Pending compilePipeline(CompiledRenderPipeline.CreateInfo pipelineCreateInfo) {
        // Compiled here rather than inside the returned lambda, matching the vanilla Vulkan backend: the
        // frontend calls this from its shader-compilation executor, and its "complete compile" step is then
        // only bookkeeping. Deferring the work to finishCompile() would instead do it on whichever thread
        // asks for the pipeline, which for the frontend means the render thread mid-frame.
        LavaFlowRenderPipeline pipeline = LavaFlowRenderPipeline.compile(this, pipelineCreateInfo);
        return () -> pipeline;
    }

    @Override public GpuQueryPool createTimestampQueryPool(int size) { return new LavaFlowQueryPool(context, size); }

    /**
     * Offset that converts a query-pool timestamp into {@link System#nanoTime()} space.
     *
     * <p>LavaFlow has no device-clock read and does not use {@code VK_EXT_calibrated_timestamps}, so
     * there is no honest offset to report; 0 is what the frontend gets. Timestamp queries still
     * produce usable <em>relative</em> durations, which is what LavaFlow's own frame stats use.
     */
    @Override public long getTimestampCalibrationOffset() { return 0L; }
    @Override public DeviceInfo getDeviceInfo() { return deviceInfo; }

    private void ensureOpen() { if (closed) throw new IllegalStateException("LavaFlow device is closed"); }
    @Override public synchronized void close() {
        if (closed) return; closed = true;
        commandEncoder.destroy();
        stopDebugWriter();
        completePending();
        descriptorCache.destroy();
        context.close();
    }
}
