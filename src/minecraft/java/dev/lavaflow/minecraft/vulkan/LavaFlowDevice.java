package dev.lavaflow.minecraft.vulkan;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.systems.*;
import com.mojang.blaze3d.textures.*;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.lwjgl.vulkan.VkPhysicalDeviceLimits;

import java.nio.ByteBuffer;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.function.Supplier;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.VK_API_VERSION_1_1;

/** Minecraft-facing device backed only by LavaFlow-owned Vulkan objects. */
public final class LavaFlowDevice implements GpuDeviceBackend {
    private static final System.Logger LOGGER = System.getLogger("LavaFlow");
    private final LavaFlowVulkanContext context;
    private final ShaderSource shaderSource;
    private final DeviceInfo deviceInfo;
    private final LavaFlowCommandEncoder commandEncoder;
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
    private List<AutoCloseable> deferred = new ArrayList<>();
    private List<Runnable> callbacks = new ArrayList<>();
    // A batch in flight keeps the lists it was handed until its fence signals, so the fields cannot
    // simply be swapped: the replacements are recycled here instead. Only frames that actually retire
    // something used to pay for these, and now they do not — see detachSubmitBatch.
    private final Deque<List<AutoCloseable>> freeResourceLists = new ArrayDeque<>();
    private final Deque<List<Runnable>> freeCallbackLists = new ArrayDeque<>();
    private SubmitBatch completingBatch;
    private final Map<RenderPipeline, LavaFlowRenderPipeline> pipelines = new IdentityHashMap<>();
    private final Map<ShaderKey, String> shaderSources = new HashMap<>();
    private RenderPipeline lastPipelineInfo;
    private LavaFlowRenderPipeline lastPipeline;
    private LavaFlowDescriptorCache descriptorCache;
    private boolean closed;

    private record ShaderKey(Identifier id, ShaderType type) {}
    static final class SubmitBatch {
        final List<AutoCloseable> resources;
        final List<Runnable> callbacks;

        SubmitBatch(List<AutoCloseable> resources, List<Runnable> callbacks) {
            this.resources = resources;
            this.callbacks = callbacks;
        }
    }

    public LavaFlowDevice(long window, ShaderSource shaderSource) {
        // 启动时说明这一局用的是哪种拷贝后屏障：日志自己回答"这是开着旧窄屏障跑的，还是默认的全局屏障"。
        LavaFlowLog.configSummary();
        LavaFlowElision.logConfiguration();
        LavaFlowLog.info("config", "attachmentGeneral=" + LavaFlowVk.attachmentGeneral());
        LavaFlowLog.info("config", "clearGen=" + LavaFlowVk.clearGen());
        LavaFlowSync.logConfiguration();
        this.context = new LavaFlowVulkanContext(window);
        this.shaderSource = shaderSource;
        this.descriptorCache = new LavaFlowDescriptorCache(context, this);
        VkPhysicalDeviceLimits limits = context.properties().limits();
        int maxAnisotropy = Math.max(1, (int)limits.maxSamplerAnisotropy());
        long maxMemoryAllocationSize = context.maxMemoryAllocationSize();
        // Interleaved multi-draw is emulated as a loop of single indexed draws, so no device limit
        // constrains how many draws one call may carry.
        int maxInterleavedDraws = Integer.MAX_VALUE;
        int physMaxTex = limits.maxImageDimension2D();
        // Trust the hardware-reported maxImageDimension2D when it is at least 4096. On modern
        // desktop GPUs that value is 16384; clamping lower would waste VRAM headroom. Fall back to
        // 4096 only when the driver reports something smaller (the Mali-G76 bug returns 0 here) —
        // 4096 still covers every vanilla texture and costs less than 8192 if the report was wrong.
        //
        // -Dlavaflow.forceMaxTextureSize=N 直接指定，仍被设备自报上限夹住并打日志。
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
        DeviceLimits blazeLimits = new DeviceLimits(maxAnisotropy, (int)limits.minUniformBufferOffsetAlignment(),
                maxTex, maxMemoryAllocationSize, maxInterleavedDraws,
                limits.maxColorAttachments());
        // The multi-draw capabilities describe what LavaFlow's render pass accepts, not what the Vulkan
        // device exposes natively. Each is emulated with a loop of core Vulkan commands when the device
        // lacks the corresponding feature, so the Blaze3D-level capability holds on every supported
        // device. Advertising multiDrawDirectInterleaved matters for throughput: it lets callers pack
        // draws into a plain CPU array instead of an indirect-parameter buffer, which on tile-based GPUs
        // is host-visible memory the GPU has to read back once per draw.
        boolean multiDrawDirectInterleaved = !Boolean.getBoolean("lavaflow.forceNoMultiDrawDirect");
        // 照实报设备的 drawIndirectFirstInstance。以前这一位写死 false，而 MC 的
        // RenderSystem.isMultidrawIndirectAvailable() 要求它为 true 才走打包的间接地形路，
        // 所以真机 F3 一直是 Multi-draw: Off，间接参数的 CPU 展开也就永远等不到多命令批次。
        // 要退回旧行为：-Dlavaflow.forceNoNonZeroFirstInstance=true。
        boolean nonZeroFirstInstance = context.drawIndirectFirstInstance();
        DeviceFeatures features = new DeviceFeatures(false, multiDrawDirectInterleaved, false, true, true,
                nonZeroFirstInstance, true);
        // 第一个提示位决定顶点上传走哪条路：MC 的 StagingBuffer.create 会连同 DeviceFeatures.persistentMapping
        // 一起读它，为真才选常驻映射的环形缓冲（memcpy 进环形缓冲 + 设备侧 copyToBuffer），为假则用 MC 自身的
        // CPU staging 缓冲。默认开（真机验收过：70 条 vertex upload copyToBuffer、writeToBuffer 零条），
        // 两个开关名都认：-Dlavaflow.forceCpuStagingBuffer=true 退回旧路、-Dlavaflow.persistentStaging=true 亦然。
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
                        + "multiDrawIndirect={9}, nonZeroFirstInstance={10}, "
                        + "fillModeNonSolid={11}, vertexAttributeDivisor={12}, "
                        + "rawLimits.maxDrawIndirectCount={13}",
                context.featureLevel() >>> 22, (context.featureLevel() >>> 12) & 0x3FF,
                context.probedApiVersion() >>> 22, (context.probedApiVersion() >>> 12) & 0x3FF,
                context.probedApiVersion() & 0xFFF,
                context.dynamicRendering(), context.synchronization2(), context.synchronization2Core(),
                context.pushDescriptors(), context.multiDrawIndirect(), context.drawIndirectFirstInstance(),
                context.fillModeNonSolid(), context.vertexAttributeDivisor(),
                limits.maxDrawIndirectCount());
        deviceInfo = new DeviceInfo(context.deviceName(), vendorName(context.properties().vendorID()),
                driverInfo(context), true,
                // Exactly "Vulkan", matching the name Minecraft's own backend reports. Mods select
                // their Vulkan code paths by comparing this string with equals — Distant Horizons
                // picks its OpenGL renderer for anything else — so a distinctive name here would
                // route them onto paths that cannot run. LavaFlow identifies itself in driverInfo.
                "Vulkan", limits.timestampPeriod(), blazeLimits, features,
                Set.copyOf(backendExtensions),
                new HintsAndWorkarounds(writeToBufferIsSlow, false), type);
        LOGGER.log(System.Logger.Level.INFO, "LavaFlow hints: writeToBufferIsSlow=" + writeToBufferIsSlow
                + ", anisotropyHasKnownIssues=false");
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
        return VK_VERSION_MAJOR(VK_API_VERSION_1_1) + "." + VK_VERSION_MINOR(VK_API_VERSION_1_1)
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
        for (Runnable callback : batch.callbacks) callback.run();
        // 回调里若又 defer() 了什么，它落在本批 resources 的尾部，而上面那轮遍历已经过去了；
        // 这里补收一遍，否则下面的 clear() 会连列表一起把它们丢掉（泄漏）。先置空 completingBatch
        // 再收，close() 期间新来的 defer 才会落到下一个批次而不是这个即将被清空的列表。
        completingBatch = null;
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
        if (failure != null) throw failure;
    }
    synchronized void completePending() { completeSubmit(detachSubmitBatch(null)); }

    @Override public GpuSurfaceBackend createSurface(long window) {
        if (window == 0) throw new IllegalArgumentException("window must be valid");
        return new LavaFlowGpuSurface(this, window);
    }
    @Override public CommandEncoderBackend createCommandEncoder() { ensureOpen(); return commandEncoder; }
    @Override public GpuSampler createSampler(AddressMode u, AddressMode v, FilterMode min, FilterMode mag, int anisotropy, OptionalDouble maxLod) {
        ensureOpen(); return new LavaFlowGpuSampler(this, u, v, min, mag, anisotropy, maxLod);
    }
    @Override public GpuTexture createTexture(Supplier<String> label, int usage, GpuFormat format, int width, int height, int layers, int mips) {
        return createTexture(label == null ? "" : label.get(), usage, format, width, height, layers, mips);
    }
    @Override public GpuTexture createTexture(String label, int usage, GpuFormat format, int width, int height, int layers, int mips) {
        ensureOpen(); return new LavaFlowGpuTexture(this, usage, label, format, width, height, layers, mips);
    }
    @Override public GpuTextureView createTextureView(GpuTexture texture) { return createTextureView(texture, 0, texture.getMipLevels()); }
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
    /**
     * Whether the frontend resolves the names of the objects it asks us to create.
     *
     * <p>This is not a hint we are free to ignore: the frontend resolves a texture's label supplier only
     * when this is true, and passes null otherwise. Returning false -- as this did -- therefore makes every
     * texture created through the frontend anonymous. That went unnoticed until the churn report needed
     * names for the views it was retiring and could only say
     * {@code [unlabeled 16x16 RGBA8_UNORM mips=1 layers=1 usage=0x5]}.
     *
     * <p>Tied to the diagnostics that read those names rather than left always-on, so a normal run does no
     * label formatting it will never look at. The frontend's only other use of this flag is Minecraft's F3
     * report, which appends {@link #getLastDebugMessages()} -- empty here either way.
     */
    @Override public boolean isDebuggingEnabled() { return LavaFlowFrameStats.enabled(); }
    @Override public CompiledRenderPipeline precompilePipeline(RenderPipeline pipeline, ShaderSource source) {
        ensureOpen();
        return pipelines.computeIfAbsent(pipeline,
                ignored -> new LavaFlowRenderPipeline(this, pipeline, source == null ? shaderSource : source));
    }

    synchronized String shaderText(Identifier id, ShaderType type, ShaderSource preferredSource) {
        ShaderKey key = new ShaderKey(id, type);
        String text = preferredSource == null ? null : preferredSource.get(id, type);
        if (text == null && preferredSource != shaderSource && shaderSource != null) {
            text = shaderSource.get(id, type);
        }
        if (text != null) {
            shaderSources.put(key, text);
            return text;
        }
        return shaderSources.get(key);
    }
    LavaFlowRenderPipeline pipeline(RenderPipeline pipeline) {
        if (pipeline == lastPipelineInfo) return lastPipeline;
        return findPipeline(pipeline);
    }
    private synchronized LavaFlowRenderPipeline findPipeline(RenderPipeline pipeline) {
        ensureOpen();
        LavaFlowRenderPipeline result = pipelines.computeIfAbsent(pipeline,
                ignored -> new LavaFlowRenderPipeline(this, pipeline, shaderSource));
        lastPipelineInfo = pipeline;
        lastPipeline = result;
        return result;
    }
    @Override public synchronized void clearPipelineCache() {
        lastPipelineInfo = null;
        lastPipeline = null;
        for (LavaFlowRenderPipeline pipeline : pipelines.values()) pipeline.close();
        pipelines.clear();
        // Closing each pipeline above retired the cache entries keyed on its descriptor-set layout,
        // which is what a cache-wide invalidation used to do here.
    }
    @Override public GpuQueryPool createTimestampQueryPool(int size) { return new LavaFlowQueryPool(context, size); }
    @Override public long getTimestampNow() { return System.nanoTime(); }
    @Override public DeviceInfo getDeviceInfo() { return deviceInfo; }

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

    private void ensureOpen() { if (closed) throw new IllegalStateException("LavaFlow device is closed"); }
    @Override public synchronized void close() {
        if (closed) return; closed = true;
        commandEncoder.destroy();
        stopDebugWriter();
        clearPipelineCache();
        completePending();
        descriptorCache.destroy();
        context.close();
    }
}
