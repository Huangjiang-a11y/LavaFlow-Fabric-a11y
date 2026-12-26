package dev.lavaflow.minecraft.vulkan;

import org.lwjgl.PointerBuffer;
import org.lwjgl.sdl.SDLError;
import org.lwjgl.sdl.SDLVulkan;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import dev.lavaflow.vulkan.VulkanException;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.vulkan.KHRSurface.*;
import static org.lwjgl.vulkan.KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME;
import static org.lwjgl.vulkan.KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME;
import static org.lwjgl.vulkan.KHRDynamicRendering.VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME;
import static org.lwjgl.vulkan.KHRDepthStencilResolve.VK_KHR_DEPTH_STENCIL_RESOLVE_EXTENSION_NAME;
import static org.lwjgl.vulkan.KHRCreateRenderpass2.VK_KHR_CREATE_RENDERPASS_2_EXTENSION_NAME;
import static org.lwjgl.vulkan.EXTVertexAttributeDivisor.VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME;
import static org.lwjgl.vulkan.VK10.*;

/** LavaFlow-owned Vulkan 1.0/1.1+ instance, device, queues, and allocation policy. */
public final class LavaFlowVulkanContext implements AutoCloseable {
    /**
     * The Khronos validation layer's name. The bindings export no constant for it: the layer is not
     * part of the Vulkan API, only an identifier the SDK and the loader agree on.
     */
    private static final String VK_LAYER_KHRONOS_VALIDATION = "VK_LAYER_KHRONOS_validation";

    private static final System.Logger LOGGER = System.getLogger("LavaFlow");

    private VkInstance instance;
    private VkDebugUtilsMessengerCallbackEXT debugCallback;
    private long debugMessenger;
    private long surface;
    private VkPhysicalDevice physicalDevice;
    private VkDevice device;
    private VkQueue graphicsQueue;
    private VkQueue presentQueue;
    private int graphicsFamily = -1;
    private int presentFamily = -1;
    // Whether the graphics queue can time work at all, and the tick length the device reports for it. Both
    // are read while the device is being selected: a graphics family that reports no timestamp bits cannot
    // be timed, and the encoder has to know that before it creates a query pool it could never read.
    private boolean timestampsSupported;
    private float timestampPeriod;
    // Memory heaps and types are fixed for the device's lifetime, so they are read once and kept:
    // findMemoryType scans this table on every buffer and texture allocation, and it used to pay a driver
    // call plus a stack-allocated property struct for each one. Keyed on the device it was read from, so
    // a caller that asks before the device is selected cannot freeze another device's table.
    private VkPhysicalDevice memoryPropertiesSource;
    private int[] memoryTypeFlags = new int[0];
    private int memoryTypeCount;
    private long largestDeviceLocalHeap;
    /** 是否存在 DEVICE_LOCAL|HOST_VISIBLE|HOST_COHERENT 的显存类型（UMA 或可映射显存）。 */
    private boolean unifiedMemory;
    private long commandPool;
    private String deviceName;
    private VkPhysicalDeviceProperties properties;
    private long maxMemoryAllocationSize;
    private boolean pushDescriptors;
    private boolean dynamicRendering;
    /** 动态渲染是该设备的核心能力（Vulkan 1.3）而非扩展，启用时不能把扩展名塞进列表。 */
    private boolean dynamicRenderingCore;
    /** synchronization2 可用，以及它是核心能力还是扩展。 */
    private boolean synchronization2;
    private boolean synchronization2Core;
    /** 设备自报的 apiVersion 原始值，以及夹到 [1.0, 1.4] 之后的实际使用级别。 */
    private int instanceApiVersion = VK_API_VERSION_1_0;
    private int probedApiVersion;
    private int featureLevel;
    /** 1.0 实例上启用 VK_KHR_get_physical_device_properties2 后才有 features2/properties2 查询。 */
    private boolean khrPhysicalDeviceProperties2;

    /** Vulkan 版本号编码：major << 22 | minor << 12 | patch。 */
    /** LWJGL 没有导出这个常量（部分扩展的 *_EXTENSION_NAME 缺失），只能写字面量。 */
    private static final String SYNC2_EXTENSION = "VK_KHR_synchronization2";
    private static final String DYNAMIC_RENDERING_EXTENSION = "VK_KHR_dynamic_rendering";
    private static final String DEPTH_STENCIL_RESOLVE_EXTENSION = "VK_KHR_depth_stencil_resolve";
    private static final String CREATE_RENDERPASS2_EXTENSION = "VK_KHR_create_renderpass2";
    private static final String MULTIVIEW_EXTENSION = "VK_KHR_multiview";
    private static final String MAINTENANCE2_EXTENSION = "VK_KHR_maintenance2";
    private static final String MAINTENANCE3_EXTENSION = "VK_KHR_maintenance3";

    private static final int API_1_0 = (1 << 22);
    private static final int API_1_1 = (1 << 22) | (1 << 12);
    private static final int API_1_2 = (1 << 22) | (2 << 12);
    private static final int API_1_3 = (1 << 22) | (3 << 12);
    private static final int API_1_4 = (1 << 22) | (4 << 12);
    private boolean fillModeNonSolid;
    private boolean multiDrawIndirect;
    /** 一次 vkCmdDrawIndexedIndirect 能带的批数上限；打包时按它夹取。 */
    private int maxDrawIndirectCount = 1;
    private boolean drawIndirectFirstInstance;
    private boolean vertexAttributeDivisor;
    private Set<String> enabledExtensions = Set.of();
    private final Map<LegacyRenderPassKey, Long> legacyRenderPasses = new HashMap<>();
    private final Map<LegacyFramebufferKey, Long> legacyFramebuffers = new HashMap<>();
    /** 多子通道通道按子通道结构签名缓存：OIT 这类 layout 不能塌成单子通道。 */
    private final Map<String, Long> legacyLayoutPasses = new HashMap<>();
    // Reverse index from an attachment view to the cached framebuffers naming it. Releasing a view
    // then touches only the entries that mention it; this used to walk the whole table, once per
    // destroyed view, while the lookup side next to it has always been a plain get().
    private final Map<Long, List<LegacyFramebufferKey>> framebuffersByView = new HashMap<>();
    private boolean closed;
    // Whether the validation layer really answered for this instance, and every message it reported.
    // Both are kept so a test can assert on them: "the run exited 0" is also true of a run that
    // validated nothing, and a switch that silently does nothing answers the wrong question.
    private boolean validationEnabled;
    private final List<String> validationMessages = Collections.synchronizedList(new ArrayList<>());

    private record DeviceCapabilities(int apiVersion, int featureLevel,
                                      boolean swapchain, boolean pushDescriptors, boolean dynamicRendering,
                                      boolean dynamicRenderingCore,
                                      boolean synchronization2, boolean synchronization2Core,
                                      boolean fillModeNonSolid, boolean multiDrawIndirect,
                                      boolean drawIndirectFirstInstance,
                                      boolean vertexAttributeDivisor, Set<String> extensions) {}

    private static final class LegacyRenderPassKey {
        final int[] colorFormats;
        final int[] colorLoadOps;
        final boolean[] colorStores;
        final int depthFormat;
        final int depthLoadOp;
        final boolean depthStore;
        final int hash;

        /** Returns a key that owns its arrays, so a caller may reuse the arrays it passed in. */
        LegacyRenderPassKey copy() {
            return new LegacyRenderPassKey(colorFormats.clone(), colorLoadOps.clone(), colorStores.clone(),
                    depthFormat, depthLoadOp, depthStore);
        }

        LegacyRenderPassKey(int[] colorFormats, int[] colorLoadOps, boolean[] colorStores,
                            int depthFormat, int depthLoadOp, boolean depthStore) {
            // Borrowed: this key is only read on lookup, and a stored key owns its arrays — see copy().
            // The caller builds these arrays per render pass, so cloning them on every lookup was two
            // allocations per pass for nothing.
            this.colorFormats = colorFormats;
            this.colorLoadOps = colorLoadOps;
            this.colorStores = colorStores;
            this.depthFormat = depthFormat;
            this.depthLoadOp = depthLoadOp;
            this.depthStore = depthStore;
            this.hash = 31 * (31 * (31 * Arrays.hashCode(this.colorFormats) + Arrays.hashCode(this.colorLoadOps))
                    + Arrays.hashCode(this.colorStores)) + 31 * depthFormat + depthLoadOp
                    + (depthStore ? 1 : 0);
        }

        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof LegacyRenderPassKey key
                    && depthFormat == key.depthFormat && depthLoadOp == key.depthLoadOp
                    && Arrays.equals(colorFormats, key.colorFormats)
                    && Arrays.equals(colorLoadOps, key.colorLoadOps)
                    && Arrays.equals(colorStores, key.colorStores)
                    && depthStore == key.depthStore;
        }
    }

    private static final class LegacyFramebufferKey {
        final long renderPass;
        final long[] views;
        final int width;
        final int height;
        final int hash;

        /** Returns a key that owns its array, so a caller may reuse the array it passed in. */
        LegacyFramebufferKey copy() {
            return new LegacyFramebufferKey(renderPass, views.clone(), width, height);
        }

        LegacyFramebufferKey(long renderPass, long[] views, int width, int height) {
            this.renderPass = renderPass;
            // Borrowed: see LegacyRenderPassKey.copy().
            this.views = views;
            this.width = width;
            this.height = height;
            this.hash = 31 * (31 * (31 * Long.hashCode(renderPass) + Arrays.hashCode(this.views)) + width) + height;
        }

        boolean contains(long view) {
            for (long candidate : views) if (candidate == view) return true;
            return false;
        }

        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof LegacyFramebufferKey key && renderPass == key.renderPass
                    && width == key.width && height == key.height && Arrays.equals(views, key.views);
        }
    }

    /**
     * Brings up the instance, device, and queues.
     *
     * <p>No window parameter: Minecraft calls {@code GpuBackend.createDevice} before it creates the
     * window, so the device has to come up without one. The surface is created later, through
     * {@link #createSurface(long)}, once {@code GpuBackend.createWindow} has produced a handle.
     */
    public LavaFlowVulkanContext() {
        try {
            createInstance();
            selectDevice();
            createDevice();
            createCommandPool();
        } catch (Throwable failure) {
            close();
            throw failure;
        }
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(VulkanException.describe(operation, result));
    }

    /**
     * Creates the Vulkan 1.0+ instance.
     *
     * <p>The surface extensions come from SDL instead of from a window, because no window exists
     * yet at this point. Asking SDL rather than hardcoding one extension per OS also keeps a single
     * build working under both X11 and Wayland, which {@code VK_KHR_xlib_surface} alone would not.
     *
     * <p>SDL's Vulkan library is loaded first, because every SDL Vulkan call below depends on it and
     * at this point no Vulkan window exists to have loaded it implicitly.
     *
     * <p>Validation is a diagnostic, so it must never be the reason a launch dies: the layer and the
     * reporting extension are requested only when the loader actually offers them, and a request that
     * cannot be honoured is reported rather than dropped. The switch exists to answer "is validation
     * running?", and one that silently does nothing answers it wrongly.
     */
    private void createInstance() {
        // SDL's Vulkan entry points are only usable once SDL has loaded the Vulkan loader library.
        // Without it SDL_Vulkan_GetPresentationSupport answers false for every queue family, and
        // findFamilies rejects every device before the window that would have loaded it
        // implicitly exists. Idempotent, so the second caller costs nothing.
        if (!SDLVulkan.SDL_Vulkan_LoadLibrary((CharSequence)null)) {
            LOGGER.log(System.Logger.Level.WARNING, "SDL_Vulkan_LoadLibrary failed: {0}",
                    SDLError.SDL_GetError());
        }
        PointerBuffer sdlExtensions = SDLVulkan.SDL_Vulkan_GetInstanceExtensions();
        if (sdlExtensions == null) {
            throw new IllegalStateException("SDL supplied no Vulkan surface extensions");
        }
        List<String> extensions = new ArrayList<>();
        while (sdlExtensions.remaining() > 0) {
            String extension = MemoryUtil.memUTF8(sdlExtensions.get());
            // Portability enumeration makes MoltenVK reject the instance unless the matching create
            // flag is also set, and none of LavaFlow's targets need it.
            if (!extension.equals("VK_KHR_portability_enumeration")) extensions.add(extension);
        }
        boolean requested = Boolean.getBoolean("lavaflow.validation");
        boolean validation = requested && instanceLayerAvailable(VK_LAYER_KHRONOS_VALIDATION);
        validationEnabled = validation;
        boolean debugUtils = requested
                && instanceExtensionAvailable(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME);
        // No apostrophes in these messages: System.Logger formats through MessageFormat, which eats
        // them (see 503df81).
        if (requested && !validation) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "lavaflow.validation is set, but the {0} layer is not available, so this run will not "
                            + "be validated. Install vulkan-validationlayers (or the Vulkan SDK) to enable it.",
                    VK_LAYER_KHRONOS_VALIDATION);
        }
        if (requested && !debugUtils) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "{0} is unavailable, so validation messages have no way of reaching the log",
                    EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME);
        }
        if (debugUtils) extensions.add(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME);
        instanceApiVersion = probeInstanceApiVersion();
        boolean minimalExtensions = Boolean.getBoolean("lavaflow.minimalExtensions");
        if (minimalExtensions) {
            LOGGER.log(System.Logger.Level.INFO,
                    LavaFlowLog.t("lavaflow.minimalExtensions=true：只启用 Vulkan {0}.{1} 核心能力与必需的 surface/swapchain 扩展，禁用可选扩展",
                            "lavaflow.minimalExtensions=true: only Vulkan {0}.{1} core capabilities and required surface/swapchain extensions are enabled; optional extensions are disabled"),
                    instanceApiVersion >>> 22, (instanceApiVersion >>> 12) & 0x3FF);
        }
        // A 1.0 instance has no core vkGetPhysicalDeviceFeatures2/Properties2; the KHR extension is
        // the only way to query feature bits or maintenance3 there, and only if the loader offers it.
        // Under minimalExtensions it is skipped: it is optional, and without it the 1.0 core feature
        // query and legacy paths are exactly what should be exercised.
        khrPhysicalDeviceProperties2 = instanceApiVersion < API_1_1
                && !minimalExtensions
                && instanceExtensionAvailable(
                        org.lwjgl.vulkan.KHRGetPhysicalDeviceProperties2
                                .VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME);
        if (khrPhysicalDeviceProperties2) {
            extensions.add(org.lwjgl.vulkan.KHRGetPhysicalDeviceProperties2
                    .VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME);
            LOGGER.log(System.Logger.Level.INFO,
                    "Vulkan 1.0 instance: enabling VK_KHR_get_physical_device_properties2 for feature/property queries");
        } else if (instanceApiVersion < API_1_1) {
            LOGGER.log(System.Logger.Level.INFO,
                    "Vulkan 1.0 instance without VK_KHR_get_physical_device_properties2: feature and maintenance3 queries limited to core");
        }
        try (MemoryStack stack = stackPush()) {
            PointerBuffer enabledExtensions = stack.mallocPointer(extensions.size());
            for (String extension : extensions) enabledExtensions.put(stack.UTF8(extension));
            enabledExtensions.flip();
            VkApplicationInfo app = VkApplicationInfo.calloc(stack).sType$Default()
                    .pApplicationName(stack.UTF8("LavaFlow")).applicationVersion(VK_MAKE_VERSION(0, 1, 0))
                    .pEngineName(stack.UTF8("LavaFlow")).engineVersion(VK_MAKE_VERSION(0, 1, 0))
                    .apiVersion(instanceApiVersion);
            VkInstanceCreateInfo info = VkInstanceCreateInfo.calloc(stack).sType$Default()
                    .pApplicationInfo(app).ppEnabledExtensionNames(enabledExtensions);
            if (validation) {
                info.ppEnabledLayerNames(stack.pointers(stack.UTF8(VK_LAYER_KHRONOS_VALIDATION)));
                LOGGER.log(System.Logger.Level.INFO, "Vulkan validation enabled through the {0} layer",
                        VK_LAYER_KHRONOS_VALIDATION);
            }
            PointerBuffer out = stack.mallocPointer(1);
            check(vkCreateInstance(info, null, out), "vkCreateInstance");
            instance = new VkInstance(out.get(0), info);
            if (debugUtils) createDebugMessenger(stack);
        }
    }

    /**
     * Whether the loader offers {@code name} as an instance layer. Failure to enumerate counts as
     * absent: a diagnostic probe must not be what kills a launch.
     */
    private static boolean instanceLayerAvailable(String name) {
        try (MemoryStack stack = stackPush()) {
            IntBuffer count = stack.ints(0);
            check(vkEnumerateInstanceLayerProperties(count, null), "vkEnumerateInstanceLayerProperties(count)");
            VkLayerProperties.Buffer layers = VkLayerProperties.malloc(count.get(0));
            try {
                check(vkEnumerateInstanceLayerProperties(count, layers), "vkEnumerateInstanceLayerProperties");
                for (int i = 0; i < layers.capacity(); i++) {
                    if (name.equals(layers.get(i).layerNameString())) return true;
                }
            } finally {
                layers.free();
            }
        } catch (RuntimeException unavailable) {
            // Absence is an empty list, not an exception: an exception here is the enumeration
            // itself failing (out of memory, a driver error, a bad argument) and saying the layer is
            // absent would be a wrong answer that leaves no trace. Logged so the two can be told
            // apart in a device log.
            LOGGER.log(System.Logger.Level.WARNING,
                    "Could not enumerate instance layers; treating the layer as absent", unavailable);
            return false;
        }
        return false;
    }

    /** Whether the loader offers {@code name} as an instance extension. */
    private static boolean instanceExtensionAvailable(String name) {
        try (MemoryStack stack = stackPush()) {
            IntBuffer count = stack.ints(0);
            check(vkEnumerateInstanceExtensionProperties((String)null, count, null),
                    "vkEnumerateInstanceExtensionProperties(count)");
            VkExtensionProperties.Buffer properties = VkExtensionProperties.malloc(count.get(0));
            try {
                check(vkEnumerateInstanceExtensionProperties((String)null, count, properties),
                        "vkEnumerateInstanceExtensionProperties");
                for (int i = 0; i < properties.capacity(); i++) {
                    if (name.equals(properties.get(i).extensionNameString())) return true;
                }
            } finally {
                properties.free();
            }
        } catch (RuntimeException unavailable) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "Could not enumerate instance extensions; treating the extension as absent",
                    unavailable);
            return false;
        }
        return false;
    }

    private void createDebugMessenger(MemoryStack stack) {
        debugCallback = VkDebugUtilsMessengerCallbackEXT.create((severity, types, callbackData, userData) -> {
            String message = VkDebugUtilsMessengerCallbackDataEXT.create(callbackData).pMessageString();
            validationMessages.add(message);
            System.err.println("[LavaFlow Vulkan validation] " + message);
            return VK_FALSE;
        });
        VkDebugUtilsMessengerCreateInfoEXT info = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack).sType$Default()
                .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT
                        | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                .messageType(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT
                        | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT
                        | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT)
                .pfnUserCallback(debugCallback);
        LongBuffer out = stack.mallocLong(1);
        check(EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, info, null, out),
                "vkCreateDebugUtilsMessengerEXT");
        debugMessenger = out.get(0);
    }

    /**
     * Creates the presentation surface for {@code window}, once.
     *
     * <p>Called by {@link LavaFlowGpuSurface}, which only comes into existence after Minecraft has
     * created the window via {@code GpuBackend.createWindow}. The context keeps ownership because
     * its {@link #close()} is what destroys the surface.
     */
    synchronized long createSurface(long window) {
        if (surface != NULL) return surface;
        if (window == NULL) throw new IllegalArgumentException("window must be a valid SDL window handle");
        try (MemoryStack stack = stackPush()) {
            LongBuffer out = stack.mallocLong(1);
            if (!SDLVulkan.SDL_Vulkan_CreateSurface(window, instance, null, out)) {
                String error = SDLError.SDL_GetError();
                throw new IllegalStateException("SDL_Vulkan_CreateSurface failed: "
                        + (error == null ? "<no error>" : error));
            }
            surface = out.get(0);
        }
        return surface;
    }

    private void selectDevice() {
        try (MemoryStack stack = stackPush()) {
            IntBuffer count = stack.ints(0);
            check(vkEnumeratePhysicalDevices(instance, count, null), "vkEnumeratePhysicalDevices(count)");
            PointerBuffer devices = stack.mallocPointer(count.get(0));
            check(vkEnumeratePhysicalDevices(instance, count, devices), "vkEnumeratePhysicalDevices");
            int best = Integer.MIN_VALUE;
            DeviceCapabilities selectedCapabilities = null;
            for (int i = 0; i < devices.capacity(); i++) {
                VkPhysicalDevice candidate = new VkPhysicalDevice(devices.get(i), instance);
                int[] families = findFamilies(candidate);
                DeviceCapabilities candidateCapabilities = queryCapabilities(candidate);
                if (families[0] < 0 || families[1] < 0 || !candidateCapabilities.swapchain()) continue;
                VkPhysicalDeviceProperties candidateProperties = VkPhysicalDeviceProperties.calloc();
                vkGetPhysicalDeviceProperties(candidate, candidateProperties);
                int api = candidateProperties.apiVersion();
                if (VK_VERSION_MAJOR(api) < 1) {
                    candidateProperties.free();
                    continue;
                }
                int score = candidateProperties.limits().maxImageDimension2D();
                if (candidateProperties.deviceType() == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) score += 1_000_000;
                if (score > best) {
                    if (properties != null) properties.free();
                    best = score; physicalDevice = candidate;
                    // These may be the same family or two; see findFamilies.
                    graphicsFamily = families[0];
                    presentFamily = families[1];
                    timestampPeriod = candidateProperties.limits().timestampPeriod();
                    timestampsSupported = families[2] > 0 && timestampPeriod > 0;
                    properties = candidateProperties; deviceName = properties.deviceNameString();
                    selectedCapabilities = candidateCapabilities;
                } else candidateProperties.free();
            }
            if (selectedCapabilities != null) {
                pushDescriptors = selectedCapabilities.pushDescriptors();
                probedApiVersion = selectedCapabilities.apiVersion();
                featureLevel = selectedCapabilities.featureLevel();
                dynamicRendering = selectedCapabilities.dynamicRendering();
                dynamicRenderingCore = selectedCapabilities.dynamicRenderingCore();
                synchronization2 = selectedCapabilities.synchronization2();
                synchronization2Core = selectedCapabilities.synchronization2Core();
                fillModeNonSolid = selectedCapabilities.fillModeNonSolid();
                multiDrawIndirect = selectedCapabilities.multiDrawIndirect();
                // 上限来自 VkPhysicalDeviceLimits，`properties` 在选择阶段已经落地。
                maxDrawIndirectCount = Math.max(1, properties.limits().maxDrawIndirectCount());
                drawIndirectFirstInstance = selectedCapabilities.drawIndirectFirstInstance();
                vertexAttributeDivisor = selectedCapabilities.vertexAttributeDivisor();
                enabledExtensions = selectedCapabilities.extensions();
            }
        }
        if (physicalDevice == null) {
            throw new IllegalStateException(
                    "No Vulkan 1.0+ device with a graphics queue family and a presentable queue family "
                            + "found; SDL reported no presentable family, which on desktop means the Vulkan "
                            + "loader was not loaded (see SDL_Vulkan_LoadLibrary)");
        }
        // lavaflow.baselineDevice emulates a device that exposes nothing beyond VK_KHR_swapchain, which is
        // what the ARM64 Android targets report. It exists so the fallback paths can be exercised and
        // profiled on a desktop GPU that would otherwise take every extension path.
        boolean baselineDevice = Boolean.getBoolean("lavaflow.baselineDevice");
        if (baselineDevice || Boolean.getBoolean("lavaflow.forceDescriptorSets")) pushDescriptors = false;
        if (baselineDevice || Boolean.getBoolean("lavaflow.forceLegacyRenderPass")) dynamicRendering = false;


        if (baselineDevice || Boolean.getBoolean("lavaflow.forceNoMultiDrawIndirect")) multiDrawIndirect = false;
        // nonZeroFirstInstance 现在照设备真值报（VkPhysicalDeviceFeatures.drawIndirectFirstInstance），
        // baselineDevice 与下面这个开关都能把它按回旧的 false。
        if (baselineDevice || Boolean.getBoolean("lavaflow.forceNoNonZeroFirstInstance"))
            drawIndirectFirstInstance = false;
        if (baselineDevice || Boolean.getBoolean("lavaflow.forceNoVertexAttributeDivisor")) vertexAttributeDivisor = false;
        if (baselineDevice || Boolean.getBoolean("lavaflow.forceNoFillModeNonSolid")) fillModeNonSolid = false;
        // lavaflow.minimalExtensions keeps only core capabilities of the effective Vulkan version;
        // every optional extension path is turned off (including KHR properties2 on 1.0, see createInstance).
        boolean minimalExtensions = Boolean.getBoolean("lavaflow.minimalExtensions");
        if (minimalExtensions) {
            pushDescriptors = keepWithMinimalExtensions(true, false, pushDescriptors);
            dynamicRendering = keepWithMinimalExtensions(true, dynamicRenderingCore, dynamicRendering);
            synchronization2 = keepWithMinimalExtensions(true, synchronization2Core, synchronization2);
            vertexAttributeDivisor = keepWithMinimalExtensions(true, false, vertexAttributeDivisor);
            LOGGER.log(System.Logger.Level.INFO,
                    "lavaflow.minimalExtensions=true: dynamicRendering={0} (core={1}), synchronization2={2} (core={3}), pushDescriptors=false, vertexAttributeDivisor=false",
                    dynamicRendering, dynamicRenderingCore, synchronization2, synchronization2Core);
        }
        queryMaxMemoryAllocationSize();
    }

    public long largestDeviceLocalHeapSize() {
        ensureMemoryProperties();
        return largestDeviceLocalHeap;
    }

    /**
     * Reads the device's memory heaps and types once, and keeps the table.
     *
     * <p>Both are static properties of a physical device, so asking again per allocation was pure
     * overhead. Everything here comes out of the one query, so a caller that wants only the largest
     * device-local heap pays for it exactly once as well.
     */
    private void ensureMemoryProperties() {
        if (physicalDevice == memoryPropertiesSource) return;
        try (MemoryStack stack = stackPush()) {
            VkPhysicalDeviceMemoryProperties memory = VkPhysicalDeviceMemoryProperties.calloc(stack);
            vkGetPhysicalDeviceMemoryProperties(physicalDevice, memory);
            int typeCount = memory.memoryTypeCount();
            if (memoryTypeFlags.length < typeCount) memoryTypeFlags = new int[typeCount];
            boolean unified = false;
            int unifiedFlags = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT | VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
                    | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
            for (int i = 0; i < typeCount; i++) {
                memoryTypeFlags[i] = memory.memoryTypes(i).propertyFlags();
                if ((memoryTypeFlags[i] & unifiedFlags) == unifiedFlags) unified = true;
            }
            long largest = 0;
            for (int i = 0; i < memory.memoryHeapCount(); i++) {
                VkMemoryHeap heap = memory.memoryHeaps(i);
                if ((heap.flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                    largest = Math.max(largest, heap.size());
                }
            }
            memoryTypeCount = typeCount;
            largestDeviceLocalHeap = largest;
            unifiedMemory = unified;
            memoryPropertiesSource = physicalDevice;
        }
    }

    private boolean forceLegacyRenderPass() {
        return Boolean.getBoolean("lavaflow.baselineDevice") || Boolean.getBoolean("lavaflow.forceLegacyRenderPass");
    }

    /**
     * Reads the driver's cap on a single allocation when the instance/device can legally ask for it.
     *
     * <p>On Vulkan 1.1+ this comes from {@code VK_KHR_maintenance3}, promoted to core in 1.1, and lives in
     * {@link VkPhysicalDeviceMaintenance3Properties}. A Vulkan 1.0 instance can only query it through
     * {@code VK_KHR_get_physical_device_properties2} (and only when the device lists maintenance3); a 1.0
     * instance without properties2 has no way to ask at all and falls back to the largest device-local heap.
     *
     * <p>Not {@code VkPhysicalDeviceVulkan11Properties}. That structure is named for 1.1 but was
     * introduced in Vulkan 1.2 as a bundle of everything 1.1 promoted, and putting it in this chain
     * against an instance created at 1.1 is a spec violation — a validation layer reports
     * {@code VUID-VkPhysicalDeviceProperties2-pNext-pNext}, which is how it was found. The value is
     * the same either way; only the structure carrying it is version-legal here.
     */
    private void queryMaxMemoryAllocationSize() {
        long reported = 0;
        if (maintenance3QueryAvailable(instanceApiVersion, khrPhysicalDeviceProperties2,
                featureLevel, enabledExtensions)) {
            try (MemoryStack stack = stackPush()) {
                VkPhysicalDeviceMaintenance3Properties maintenance3 = VkPhysicalDeviceMaintenance3Properties
                        .calloc(stack).sType$Default();
                VkPhysicalDeviceProperties2 properties2 = VkPhysicalDeviceProperties2.calloc(stack)
                        .sType$Default().pNext(maintenance3.address());
                if (instanceApiVersion >= API_1_1) {
                    org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceProperties2(physicalDevice, properties2);
                } else {
                    org.lwjgl.vulkan.KHRGetPhysicalDeviceProperties2.vkGetPhysicalDeviceProperties2KHR(
                            physicalDevice, properties2);
                }
                reported = maintenance3.maxMemoryAllocationSize();
            }
        }
        // Some drivers (e.g. Mali) report 0 here, which per the Vulkan spec means the limit is
        // bounded by the heap rather than a fixed value. Fall back to the largest device-local
        // heap size instead of a fabricated huge ceiling, so allocation sizing stays within what
        // the device can actually satisfy. A 256 GiB ceiling made texture/staging memory land in
        // regions the driver could not honor, causing intermittent texture corruption.
        if (reported <= 0 || reported > (1L << 40)) {
            long heap = largestDeviceLocalHeapSize();
            reported = heap > 0 ? heap : (4L << 30);
        }
        maxMemoryAllocationSize = reported;
    }

    /** Whether a vulkan 1.1-style features2/properties2 query is available for this instance. */
    static boolean properties2QueryAvailable(int instanceApiVersion, boolean khrProperties2Enabled) {
        return instanceApiVersion >= API_1_1 || khrProperties2Enabled;
    }

    /**
     * Whether a capability survives {@code lavaflow.minimalExtensions}: when enabled, only core
     * capabilities of the effective Vulkan version are kept and every optional extension path is
     * disabled. With the switch off this is simply whether the device supports the capability.
     */
    static boolean keepWithMinimalExtensions(boolean minimalExtensions, boolean core, boolean supported) {
        return supported && (!minimalExtensions || core);
    }

    /**
     * Whether the extension dependency chain for {@code VK_KHR_dynamic_rendering} is complete for a
     * physical device reporting {@code deviceApiVersion}. Promoted extensions are not required to be
     * listed by the driver once the device's own version includes them, even when the instance was
     * created at a lower version (Android loaders cap the instance at 1.1 while the device reports 1.2
     * or 1.3). Above 1.2 all former dependencies are core; at 1.1 multiview and maintenance2 are core
     * but create_renderpass2 and depth_stencil_resolve are still extensions; at 1.0 all four are needed.
     */
    static boolean dynamicRenderingDependenciesMet(int deviceApiVersion, Set<String> extensions) {
        if (deviceApiVersion >= API_1_2) return true;
        if (!extensions.contains(DEPTH_STENCIL_RESOLVE_EXTENSION)
                || !extensions.contains(CREATE_RENDERPASS2_EXTENSION)) {
            return false;
        }
        if (deviceApiVersion >= API_1_1) return true;
        return extensions.contains(MULTIVIEW_EXTENSION) && extensions.contains(MAINTENANCE2_EXTENSION);
    }

    /** Whether {@code VK_KHR_maintenance3} properties can be queried through properties2. */
    static boolean maintenance3QueryAvailable(int instanceApiVersion, boolean khrProperties2Enabled,
                                              int featureLevel, Set<String> extensions) {
        return properties2QueryAvailable(instanceApiVersion, khrProperties2Enabled)
                && (featureLevel >= API_1_1 || extensions.contains(MAINTENANCE3_EXTENSION));
    }

    /** Gets the features2 result through the entry point the instance version actually exported. */
    private void queryFeatures2(VkPhysicalDevice candidate, VkPhysicalDeviceFeatures2 features2) {
        if (instanceApiVersion >= API_1_1) {
            org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceFeatures2(candidate, features2);
        } else {
            org.lwjgl.vulkan.KHRGetPhysicalDeviceProperties2.vkGetPhysicalDeviceFeatures2KHR(candidate, features2);
        }
    }

    /**
     * 实例声明的 Vulkan 版本。
     *
     * <p>这个值决定了驱动会填哪一档的特性结构体：实例按 1.1 创建时，问 {@code
     * VkPhysicalDeviceVulkan13Features} 只会拿回全 false，跟设备支持不支持无关。以前固定写
     * {@code VK_API_VERSION_1_1}，于是在 PanVK（设备报 1.3.368）上永远看不到动态渲染。
     *
     * <p>区间是 1.0 ~ 1.4：1.0 走扩展/回退路径，高于 1.4 的版本没验证过，
     * 不把探测推向没走过的分支。
     */
    private static int probeInstanceApiVersion() {
        int forced = forcedInstanceApiVersion();
        if (forced != 0) {
            System.getLogger("LavaFlow").log(System.Logger.Level.INFO,
                    LavaFlowLog.t("[vulkan] 实例 API 版本被 lavaflow.forceVulkanVersion 指定为 {0}.{1}",
                            "[vulkan] instance API version forced by lavaflow.forceVulkanVersion to {0}.{1}"),
                    forced >>> 22, (forced >>> 12) & 0x3FF);
            return forced;
        }
        int loader = API_1_0;
        try {
            // vkEnumerateInstanceVersion 是 1.1 才有的全局命令，由 loader / 驱动决定导出与否。
            // 不能用 libvulkan 的原始 dlsym 结果代替 vkGetInstanceProcAddr(NULL, ...) 的解析：
            // Android 等 loader 上两者并不保证一致，误判为 0 会把 1.2/1.3 设备静默降到 1.0。
            // LWJGL 的 getInstanceVersionSupported 正是按规范走 vkGetInstanceProcAddr，并在命令
            // 缺失（真正的 1.0 loader）或调用失败时返回 VK_API_VERSION_1_0。
            int reported = org.lwjgl.vulkan.VK.getInstanceVersionSupported();
            if (reported > 0) loader = reported;
        } catch (Throwable failure) {
            // 正常情况下 1.0 loader 只会让 getInstanceVersionSupported() 返回 1.0，不会抛异常；
            // 走到这里说明探测本身出了问题，必须留下证据而不是悄悄退回 1.0。
            System.getLogger("LavaFlow").log(System.Logger.Level.WARNING,
                    "Vulkan instance version probe failed; assuming 1.0", failure);
        }
        int effective = Math.max(API_1_0, Math.min(loader, API_1_4));
        System.getLogger("LavaFlow").log(System.Logger.Level.INFO,
                LavaFlowLog.t("[vulkan] 实例 API 版本：loader 报 {0}.{1}.{2}，实际使用 {3}.{4}",
                        "[vulkan] instance API version: loader reports {0}.{1}.{2}, using {3}.{4}"),
                loader >>> 22, (loader >>> 12) & 0x3FF, loader & 0xFFF,
                effective >>> 22, (effective >>> 12) & 0x3FF);
        return effective;
    }

    /**
     * {@code -Dlavaflow.forceVulkanVersion=1.2} 强制实例声明的 API 版本，绕过 loader 探测。
     *
     * <p>用处是复现/规避驱动差异：实例声明的版本决定驱动填哪一档特性结构体，1.1 时问 1.3
     * 特性只会拿回全 false。接受 {@code 1.0}～{@code 1.4}（{@code 1.2.0} 这种带补丁号的也行），
     * 超出区间会夹住并打一行日志；取值无法解析时忽略，退回探测。
     */
    private static int forcedInstanceApiVersion() {
        String raw = System.getProperty("lavaflow.forceVulkanVersion", "").trim();
        if (raw.isEmpty()) return 0;
        try {
            String[] parts = raw.split("\\.");
            int major = Integer.parseInt(parts[0]);
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            if (major != 1) {
                System.getLogger("LavaFlow").log(System.Logger.Level.WARNING,
                        "lavaflow.forceVulkanVersion=" + raw
                                + LavaFlowLog.t(" 不支持（只认 1.x），已忽略", " unsupported (1.x only), ignored"));
                return 0;
            }
            int version = (1 << 22) | (minor << 12);
            return Math.max(API_1_0, Math.min(version, API_1_4));
        } catch (RuntimeException ignored) {
            System.getLogger("LavaFlow").log(System.Logger.Level.WARNING,
                    "lavaflow.forceVulkanVersion=" + raw
                            + LavaFlowLog.t(" 无法解析（形如 1.2），已忽略", " could not be parsed (e.g. 1.2), ignored"));
            return 0;
        }
    }

    /**
     * Finds the queue family to render from and the one to present from.
     *
     * <p>The surface does not exist yet — Minecraft calls {@code GpuBackend.createDevice} before it
     * creates the window — so presentation support is asked of SDL, per family, rather than of
     * {@code vkGetPhysicalDeviceSurfaceSupportKHR}. SDL answers for the display rather than for a
     * particular surface, so this is the closest question available, not an equally strong one.
     *
     * <p>Both families are returned because a queue family cannot be added to a device after
     * {@code vkCreateDevice}: accepting only a family that does both would reject every device that
     * exposes graphics and presentation separately, which {@code LavaFlowGpuSurface} already handles
     * (it creates the swapchain in concurrent mode when the two differ).
     *
     * @return {@code {graphicsFamily, presentFamily}}, either {@code -1} when the device has none
     */
    private int[] findFamilies(VkPhysicalDevice candidate) {
        try (MemoryStack stack = stackPush()) {
            IntBuffer count = stack.ints(0);
            vkGetPhysicalDeviceQueueFamilyProperties(candidate, count, null);
            VkQueueFamilyProperties.Buffer props = VkQueueFamilyProperties.malloc(count.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(candidate, count, props);
            int graphics = -1;
            int present = -1;
            int graphicsTimestampBits = 0;
            for (int i = 0; i < props.capacity(); i++) {
                if ((props.get(i).queueFlags() & VK_QUEUE_GRAPHICS_BIT) != 0) {
                    graphics = i;
                    graphicsTimestampBits = props.get(i).timestampValidBits();
                }
                if (SDLVulkan.SDL_Vulkan_GetPresentationSupport(instance, candidate, i)) present = i;
                if (graphics >= 0 && present >= 0) break;
            }
            return new int[] {graphics, present, graphicsTimestampBits};
        }
    }

    private DeviceCapabilities queryCapabilities(VkPhysicalDevice candidate) {
        try (MemoryStack stack = stackPush()) {
            IntBuffer count = stack.ints(0);
            check(vkEnumerateDeviceExtensionProperties(candidate, (String)null, count, null), "vkEnumerateDeviceExtensionProperties(count)");
            VkExtensionProperties.Buffer extensionProperties = VkExtensionProperties.malloc(count.get(0));
            Set<String> extensions = new HashSet<>(extensionProperties.capacity());
            try {
                check(vkEnumerateDeviceExtensionProperties(candidate, (String)null, count, extensionProperties),
                        "vkEnumerateDeviceExtensionProperties");
                for (int i = 0; i < extensionProperties.capacity(); i++) {
                    extensions.add(extensionProperties.get(i).extensionNameString());
                }
            } finally {
                extensionProperties.free();
            }

            VkPhysicalDeviceProperties deviceProperties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(candidate, deviceProperties);
            int apiVersion = deviceProperties.apiVersion();
            int effectiveApiVersion = Math.max(API_1_0,
                    Math.min(Math.min(instanceApiVersion, apiVersion), API_1_4));
            boolean core12 = effectiveApiVersion >= API_1_2;
            boolean core13 = effectiveApiVersion >= API_1_3;
            boolean dynamicCore = core13;
            boolean properties2 = properties2QueryAvailable(instanceApiVersion, khrPhysicalDeviceProperties2);
            boolean dynamicExt = extensions.contains(DYNAMIC_RENDERING_EXTENSION);
            boolean sync2Ext = extensions.contains(SYNC2_EXTENSION);
            boolean divisorExt = extensions.contains(VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME);
            LOGGER.log(System.Logger.Level.INFO,
                    "LavaFlow capability probe: apiVersion={0}.{1}.{2} featureLevel={3}.{4} "
                            + "core1.2={5} core1.3={6} dynamicRenderingCore={7} khrExt={8} "
                            + "properties2={9} (khr={10})",
                    apiVersion >>> 22, (apiVersion >>> 12) & 0x3FF, apiVersion & 0xFFF,
                    effectiveApiVersion >>> 22, (effectiveApiVersion >>> 12) & 0x3FF,
                    core12, core13, dynamicCore, dynamicExt,
                    properties2, khrPhysicalDeviceProperties2);

            // 1.3 设备只填核心 VkPhysicalDeviceVulkan13Features；1.0~1.2 设备上的
            // dynamic rendering / synchronization2 必须扩展开启，而且特性位只能通过 features2 查询。
            // 1.0 实例没有 features2 时不能凭扩展名猜，直接关闭。
            boolean canQueryDynamic = !core13 && properties2 && dynamicExt
                    && dynamicRenderingDependenciesMet(apiVersion, extensions);
            boolean canQuerySync2 = !core13 && properties2 && sync2Ext;
            boolean canQueryDivisor = properties2 && divisorExt;
            VkPhysicalDeviceDynamicRenderingFeaturesKHR dynamicFeatures =
                    canQueryDynamic
                            ? VkPhysicalDeviceDynamicRenderingFeaturesKHR.calloc(stack).sType$Default() : null;
            VkPhysicalDeviceSynchronization2FeaturesKHR sync2Features =
                    canQuerySync2
                            ? VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack).sType$Default() : null;
            VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT divisorFeatures = canQueryDivisor
                    ? VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT.calloc(stack).sType$Default() : null;
            // Vulkan 1.1 的特性位只有 1.2 引入的 VkPhysicalDeviceVulkan11Features 能读，
            // 挂在 1.0/1.1 实例的链上不是合法结构；这些字段只用于诊断日志，低版本直接不求。
            VkPhysicalDeviceVulkan11Features vulkan11 = properties2 && effectiveApiVersion >= API_1_2
                    ? VkPhysicalDeviceVulkan11Features.calloc(stack).sType$Default() : null;
            if (properties2) {
                long featureChain = NULL;
                if (vulkan11 != null) {
                    vulkan11.pNext(featureChain);
                    featureChain = vulkan11.address();
                }
                if (dynamicFeatures != null) {
                    dynamicFeatures.pNext(featureChain);
                    featureChain = dynamicFeatures.address();
                }
                if (sync2Features != null) {
                    sync2Features.pNext(featureChain);
                    featureChain = sync2Features.address();
                }
                if (divisorFeatures != null) {
                    divisorFeatures.pNext(featureChain);
                    featureChain = divisorFeatures.address();
                }
                if (featureChain != NULL) {
                    VkPhysicalDeviceFeatures2 features2 = VkPhysicalDeviceFeatures2.calloc(stack)
                            .sType$Default().pNext(featureChain);
                    queryFeatures2(candidate, features2);
                }
            }
            VkPhysicalDeviceFeatures core = VkPhysicalDeviceFeatures.calloc(stack);
            vkGetPhysicalDeviceFeatures(candidate, core);
            // 诊断（只打日志，不影响任何取值）：设备真实能力与扩展名。FCL 自检只报扩展数量，而从驱动
            // .so 里 grep 扩展名不可靠（自检时连 VK_KHR_swapchain 都命中不到），所以只能问驱动本人。
            LOGGER.log(System.Logger.Level.INFO, "LavaFlow device extensions ({0}): {1}",
                    count.get(0), String.join(", ", new java.util.TreeSet<>(extensions)));
            LOGGER.log(System.Logger.Level.INFO,
                    "LavaFlow device core features: multiDrawIndirect={0}, drawIndirectFirstInstance={1}, "
                            + "fillModeNonSolid={2}, wideLines={3}, depthClamp={4}",
                    core.multiDrawIndirect(), core.drawIndirectFirstInstance(), core.fillModeNonSolid(),
                    core.wideLines(), core.depthClamp());
            if (vulkan11 != null) {
                LOGGER.log(System.Logger.Level.INFO,
                        "LavaFlow device Vulkan 1.1 features: shaderDrawParameters={0}, multiview={1}, "
                                + "variablePointers={2}, storageBuffer16BitAccess={3}",
                        vulkan11.shaderDrawParameters(), vulkan11.multiview(), vulkan11.variablePointers(),
                        vulkan11.storageBuffer16BitAccess());
            } else {
                LOGGER.log(System.Logger.Level.INFO,
                        "LavaFlow device Vulkan 1.1 features: not queried (instance {0}, features2 unavailable or API below 1.2)",
                        instanceApiVersion);
            }
            // 核心 1.3 与 KHR 别名结构体的 sType 相同，不挂同一条链；这里分开问，日志里两个值都打出来。
            boolean coreDynamicFeature = false;
            boolean coreSync2Feature = false;
            if (core13 && properties2) {
                VkPhysicalDeviceVulkan13Features probeCore = VkPhysicalDeviceVulkan13Features.calloc(stack)
                        .sType$Default();
                VkPhysicalDeviceFeatures2 coreQuery = VkPhysicalDeviceFeatures2.calloc(stack)
                        .sType$Default().pNext(probeCore.address());
                queryFeatures2(candidate, coreQuery);
                coreDynamicFeature = probeCore.dynamicRendering();
                coreSync2Feature = probeCore.synchronization2();
            }
            boolean khrDynamicFeature = dynamicFeatures != null && dynamicFeatures.dynamicRendering();
            boolean khrSync2Feature = sync2Features != null && sync2Features.synchronization2();
            LOGGER.log(System.Logger.Level.INFO,
                    "LavaFlow dynamic rendering probe: core13Features={0}, khrFeatures={1}, "
                            + "coreSync2={2}, khrSync2={3}",
                    coreDynamicFeature, khrDynamicFeature, coreSync2Feature, khrSync2Feature);
            boolean dynamicRendering = coreDynamicFeature || khrDynamicFeature;
            boolean synchronization2 = coreSync2Feature || khrSync2Feature;
            boolean pushDescriptors = properties2
                    && extensions.contains(VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME);
            boolean vertexAttributeDivisor = divisorFeatures != null
                    && divisorFeatures.vertexAttributeInstanceRateDivisor();
            return new DeviceCapabilities(apiVersion, effectiveApiVersion,
                    extensions.contains(VK_KHR_SWAPCHAIN_EXTENSION_NAME),
                    pushDescriptors,
                    dynamicRendering,
                    dynamicCore,
                    synchronization2,
                    core13,
                    core.fillModeNonSolid(), core.multiDrawIndirect(),
                    core.drawIndirectFirstInstance(),
                    vertexAttributeDivisor,
                    Set.copyOf(extensions));
        }
    }

    private void createDevice() {
        try {
            createDeviceOnce();
        } catch (RuntimeException failure) {
            // Android 的 loader 只认到 1.1，却有的驱动把 1.2/1.3 的特性照实报上来。这种组合下
            // vkCreateDevice 可能因为版本不匹配拒绝启用——那就按"先少要一点、再不要求"的顺序重试，
            // 别让整个后端建不起来。
            // 重试梯子：先关 synchronization2，再关动态渲染，最后才把原始异常抛出去。
            // CI 上的软件驱动能列出 sync2 扩展却拒绝启用对应特性，那一步失败会把设备整个建不起来。
            if (synchronization2) {
                LOGGER.log(System.Logger.Level.WARNING,
                        LavaFlowLog.t("启用 synchronization2 失败（{0}），关掉后重试",
                                "enabling synchronization2 failed ({0}); retrying without it"),
                        failure.getMessage());
                synchronization2 = false;
                try {
                    createDeviceOnce();
                    return;
                } catch (RuntimeException second) {
                    failure = second;
                }
            }
            if (!dynamicRendering || forceLegacyRenderPass()) throw failure;
            LOGGER.log(System.Logger.Level.WARNING,
                    LavaFlowLog.t("启用动态渲染失败（{0}），改走 legacy 渲染通道重试",
                            "enabling dynamic rendering failed ({0}); retrying with the legacy render pass"),
                    failure.getMessage());
            dynamicRendering = false;
            createDeviceOnce();
        }
    }

    private void createDeviceOnce() {
        try (MemoryStack stack = stackPush()) {
            int queueCount = graphicsFamily == presentFamily ? 1 : 2;
            VkDeviceQueueCreateInfo.Buffer queues = VkDeviceQueueCreateInfo.calloc(queueCount, stack);
            queues.get(0).sType$Default().queueFamilyIndex(graphicsFamily).pQueuePriorities(stack.floats(1));
            if (queueCount == 2) {
                queues.get(1).sType$Default().queueFamilyIndex(presentFamily).pQueuePriorities(stack.floats(1));
            }
            VkPhysicalDeviceFeatures supported = VkPhysicalDeviceFeatures.calloc(stack);
            vkGetPhysicalDeviceFeatures(physicalDevice, supported);
            VkPhysicalDeviceFeatures enabled = VkPhysicalDeviceFeatures.calloc(stack)
                    .samplerAnisotropy(supported.samplerAnisotropy())
                    .fillModeNonSolid(fillModeNonSolid)
                    .multiDrawIndirect(multiDrawIndirect);
            long featureChain = NULL;
            boolean wantDynamic = dynamicRendering && !forceLegacyRenderPass();
            if (dynamicRenderingCore) {
                // 核心设备只能挂一份 VkPhysicalDeviceVulkan13Features：同一 sType 挂两次是非法结构，
                // 所以动态渲染和 synchronization2 必须写进同一个结构体。
                if (wantDynamic || synchronization2) {
                    featureChain = VkPhysicalDeviceVulkan13Features.calloc(stack).sType$Default()
                            .dynamicRendering(wantDynamic).synchronization2(synchronization2)
                            .pNext(featureChain).address();
                }
            } else {
                if (wantDynamic) {
                    featureChain = VkPhysicalDeviceDynamicRenderingFeaturesKHR.calloc(stack).sType$Default()
                            .dynamicRendering(true).pNext(featureChain).address();
                }
                if (synchronization2) {
                    featureChain = VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack).sType$Default()
                            .synchronization2(true).pNext(featureChain).address();
                }
            }
            if (vertexAttributeDivisor) {
                featureChain = VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT.calloc(stack).sType$Default()
                        .vertexAttributeInstanceRateDivisor(true).pNext(featureChain).address();
            }
            // 扩展路径只需要 dynamic_rendering 本身；两个依赖扩展有就一并启用，没有就不提。
            boolean dynamicExtPath = dynamicRendering && !dynamicRenderingCore && !forceLegacyRenderPass();
            boolean legacyDynamicDeps = dynamicExtPath && featureLevel < API_1_1;
            int dynamicExtCount = dynamicExtPath
                    ? 1 + (enabledExtensions.contains(DEPTH_STENCIL_RESOLVE_EXTENSION) ? 1 : 0)
                        + (enabledExtensions.contains(CREATE_RENDERPASS2_EXTENSION) ? 1 : 0)
                        + (legacyDynamicDeps && enabledExtensions.contains(MULTIVIEW_EXTENSION) ? 1 : 0)
                        + (legacyDynamicDeps && enabledExtensions.contains(MAINTENANCE2_EXTENSION) ? 1 : 0)
                    : 0;
            boolean sync2ExtPath = synchronization2 && !synchronization2Core
                    && !forceLegacyRenderPass();
            int extensionCount = 1 + (pushDescriptors ? 1 : 0) + dynamicExtCount
                    + (sync2ExtPath ? 1 : 0)
                    + (vertexAttributeDivisor ? 1 : 0);
            PointerBuffer extensionNames = stack.mallocPointer(extensionCount);
            extensionNames.put(stack.UTF8(VK_KHR_SWAPCHAIN_EXTENSION_NAME));
            if (pushDescriptors) extensionNames.put(stack.UTF8(VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME));
            // 核心化的能力不能再作为扩展启用（驱动不会列出它，启用一个不存在的扩展名会让
            // vkCreateDevice 直接失败）。
            if (dynamicExtPath) {
                extensionNames.put(stack.UTF8(DYNAMIC_RENDERING_EXTENSION));
                if (enabledExtensions.contains(DEPTH_STENCIL_RESOLVE_EXTENSION)) {
                    extensionNames.put(stack.UTF8(DEPTH_STENCIL_RESOLVE_EXTENSION));
                }
                if (enabledExtensions.contains(CREATE_RENDERPASS2_EXTENSION)) {
                    extensionNames.put(stack.UTF8(CREATE_RENDERPASS2_EXTENSION));
                }
                if (legacyDynamicDeps && enabledExtensions.contains(MULTIVIEW_EXTENSION)) {
                    extensionNames.put(stack.UTF8(MULTIVIEW_EXTENSION));
                }
                if (legacyDynamicDeps && enabledExtensions.contains(MAINTENANCE2_EXTENSION)) {
                    extensionNames.put(stack.UTF8(MAINTENANCE2_EXTENSION));
                }
            }
            if (sync2ExtPath) extensionNames.put(stack.UTF8(SYNC2_EXTENSION));
            if (vertexAttributeDivisor) extensionNames.put(stack.UTF8(VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME));
            extensionNames.flip();
            VkDeviceCreateInfo info = VkDeviceCreateInfo.calloc(stack).sType$Default().pQueueCreateInfos(queues)
                    .pNext(featureChain).pEnabledFeatures(enabled).ppEnabledExtensionNames(extensionNames);
            PointerBuffer out = stack.mallocPointer(1);
            check(vkCreateDevice(physicalDevice, info, null, out), "vkCreateDevice");
            device = new VkDevice(out.get(0), physicalDevice, info);
            createPipelineCache();
            PointerBuffer q = stack.mallocPointer(1);
            vkGetDeviceQueue(device, graphicsFamily, 0, q); graphicsQueue = new VkQueue(q.get(0), device);
            if (presentFamily == graphicsFamily) {
                // One family for both roles means one queue for both roles.
                presentQueue = graphicsQueue;
            } else {
                vkGetDeviceQueue(device, presentFamily, 0, q); presentQueue = new VkQueue(q.get(0), device);
            }
        }
    }

    private void createCommandPool() {
        try (MemoryStack stack = stackPush()) {
            VkCommandPoolCreateInfo info = VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT).queueFamilyIndex(graphicsFamily);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateCommandPool(device, info, null, out), "vkCreateCommandPool"); commandPool = out.get(0);
        }
    }

    int findMemoryType(int typeBits, int requiredFlags) {
        return findMemoryType(typeBits, requiredFlags, 0);
    }

    /**
     * Selects a memory type, preferring one that also carries {@code preferredFlags}.
     *
     * <p>Several required-flag combinations match more than one heap. Host-visible memory in
     * particular is commonly exposed both uncached, where the CPU writes are write-combined and reads
     * are very slow, and host-cached. Which one a buffer wants depends on whether anything reads it
     * back, so the caller states a preference and falls back to any match.
     */
    /** The property flags of one memory type, for callers that need to state which heap they got. */
    int memoryTypeFlags(int index) {
        ensureMemoryProperties();
        return memoryTypeFlags[index];
    }

    /**
     * 是否是统一内存：存在一种同时带 DEVICE_LOCAL、HOST_VISIBLE、HOST_COHERENT 的内存类型。
     * UMA 移动 GPU（Adreno/Mali）满足这条；独立显卡只有可映射显存（ReBAR）时也满足，此时把
     * uniform 缓冲放进这种类型仍然比系统内存快，所以同一个判据可以覆盖两种情况。
     */
    boolean unifiedMemory() {
        ensureMemoryProperties();
        return unifiedMemory;
    }

    int findMemoryType(int typeBits, int requiredFlags, int preferredFlags) {
        ensureMemoryProperties();
        int fallback = -1;
        for (int i = 0; i < memoryTypeCount; i++) {
            if ((typeBits & (1 << i)) == 0) continue;
            int flags = memoryTypeFlags[i];
            if ((flags & requiredFlags) != requiredFlags) continue;
            if (preferredFlags != 0 && (flags & preferredFlags) == preferredFlags) return i;
            if (fallback < 0) fallback = i;
        }
        if (fallback >= 0) return fallback;
        throw new IllegalStateException("No compatible Vulkan memory type for flags 0x" + Integer.toHexString(requiredFlags));
    }

    public VkInstance instance() { return instance; }
    public long surface() { return surface; }
    public VkPhysicalDevice physicalDevice() { return physicalDevice; }
    public VkDevice device() { return device; }
    public VkQueue graphicsQueue() { return graphicsQueue; }
    public VkQueue presentQueue() { return presentQueue; }
    public int graphicsFamily() { return graphicsFamily; }
    public int presentFamily() { return presentFamily; }
    /**
     * Whether the selected device's graphics queue can write timestamp queries.
     *
     * <p>Reported as a plain yes/no rather than left to fail at query time, because the answer changes what
     * the frame report can say: a device that cannot time work has no {@code gpu_ms}, and a report that
     * quietly showed zero would read as "the GPU is doing nothing".
     */
    public boolean timestampsSupported() { return timestampsSupported; }
    /** Nanoseconds per timestamp tick, as the selected device reports it. */
    public float timestampPeriod() { return timestampPeriod; }
    public long commandPool() { return commandPool; }
    public String deviceName() { return deviceName; }
    public VkPhysicalDeviceProperties properties() { return properties; }
    public long maxMemoryAllocationSize() { return maxMemoryAllocationSize; }
    /**
     * Highest SPIR-V version the selected device accepts.
     *
     * <p>Tied to the effective device version (the lower of instance and device): SPIR-V 1.0 is the only
     * version a Vulkan 1.0 device must accept; SPIR-V 1.4 needs {@code VK_KHR_spirv_1_4} on a 1.1 device,
     * 1.5 needs Vulkan 1.2 and 1.6 needs Vulkan 1.3. LavaFlow never enables the 1.4 extension, so a 1.1
     * device gets 1.3, which is what the frontend's newer modules have to be lowered to. See
     * {@link LavaFlowSpirv}.
     */
    int maxSpirvVersion() {
        if (featureLevel < API_1_1) return LavaFlowSpirv.VERSION_1_0;
        if (featureLevel >= API_1_3) return LavaFlowSpirv.VERSION_1_6;
        if (featureLevel >= API_1_2) return LavaFlowSpirv.VERSION_1_5;
        // Not in enabledExtensions today; checked so this stays correct if 1.4 support is ever added.
        if (enabledExtensions.contains("VK_KHR_spirv_1_4")) return LavaFlowSpirv.VERSION_1_4;
        return LavaFlowSpirv.VERSION_1_3;
    }
    boolean pushDescriptors() { return pushDescriptors; }

    /**
     * Whether the validation layer is actually running for this instance, as opposed to merely being
     * asked for. False when the loader does not offer the layer, or when nothing asked for it.
     */
    boolean validationEnabled() { return validationEnabled; }

    /**
     * Everything the validation layer has reported so far, oldest first, as a snapshot. Empty means
     * the layer answered and had no findings; see {@link #validationEnabled()} to tell that apart
     * from a layer that never ran.
     */
    List<String> validationMessages() {
        synchronized (validationMessages) {
            return List.copyOf(validationMessages);
        }
    }
    /**
     * dynamic rendering 现在要显式开启：{@code -Dlavaflow.dynamicRendering=true}。
     *
     * <p>原因是真机上的三组对照（Mali-G76，MC 26.4-snapshot-10，同一个包 4694b3b）：
     *
     * <pre>
     *   legacy   望天空  202-205fps  gpu 4.99-5.07   水面正常
     *   dynamic  望天空  203-208fps  gpu 4.94-5.12   水面撕裂
     * </pre>
     *
     * <p>性能一样，正确性不一样，所以默认必须是 legacy。dynamic 慢不了也快不了，但它把附件布局
     * 交给 {@code VkRenderingAttachmentInfo.imageLayout} 里我们自己记账的值，而 legacy 把布局写进
     * 真正的 {@code VkRenderPass}，由驱动验证并落地。Mali 不会为这个不一致报错，它直接在错的布局
     * 上采样/写入，表现为半透明表面冒出拉长的三角形。补屏障、补提交都试过，症状不变，说明前提
     * 本身不成立，而不是漏了一次同步。
     *
     * <p>{@code -Dlavaflow.forceLegacyRenderPass=true} 仍然有效（它是 baselineDevice 的一部分），
     * 只是现在不再是"绕过默认路径"的那个开关。
     */
    /** 实例声明的版本（受 loader 限制；真正的 1.0 loader 保持 1.0）。 */
    int instanceApiVersion() { return instanceApiVersion; }

    /** 设备是否按 1.3 核心能力在用（此时 vkCmd*Rendering 要用核心入口，KHR 别名没被解析）。 */
    boolean core13() { return featureLevel >= API_1_3; }

    /** synchronization2 可用（核心 1.3 或 VK_KHR_synchronization2，且特性位已查到）。 */
    boolean synchronization2() {
        // 默认开：真机上已确认能稳定进世界（首次图集上传那批 5742 条屏障改走后端堆之后）。
        // -Dlavaflow.sync2=false 退回 1.1 入口。
        return synchronization2 && !forceLegacyRenderPass()
                && !"false".equals(System.getProperty("lavaflow.sync2"));
    }

    /** synchronization2 是核心能力还是扩展——决定调哪个入口。 */
    boolean dynamicRenderingCore() { return dynamicRenderingCore; }
    boolean synchronization2Core() { return synchronization2Core; }

    /** 实际使用的 Vulkan 版本级别，夹在 1.0 ~ 1.4 之间。 */
    int featureLevel() { return featureLevel; }

    /** 设备自报的版本原始值（未夹取），只用于日志对照。 */
    int probedApiVersion() { return probedApiVersion; }

    boolean dynamicRendering() {
        // 1.3 核心设备默认走动态渲染：legacy 那条路每份通道都要建 VkRenderPass + VkFramebuffer，
        // 而现代驱动（PanVK 一类）是按动态渲染优化的。1.1 设备仍然留在旧通路——那里出过的
        // 半透明拉长三角形不是驱动的问题，是我们自己的布局记账和 VkRenderPass 的前提不一致。
        return dynamicRendering && !forceLegacyRenderPass();
    }
    boolean fillModeNonSolid() { return fillModeNonSolid; }
    boolean multiDrawIndirect() { return multiDrawIndirect; }

    /** 一次 indirect 绘制最多能带几批（没有这个扩展的设备只有 1）。 */
    int maxDrawIndirectCount() { return maxDrawIndirectCount; }
    boolean drawIndirectFirstInstance() { return drawIndirectFirstInstance; }
    boolean vertexAttributeDivisor() { return vertexAttributeDivisor; }
    Set<String> enabledExtensions() { return enabledExtensions; }

    private com.mojang.renderpearl.api.textures.GpuSampler defaultSampler;
    private LavaFlowDevice owner;

    /** 设备构造时回挂自己，兜底采样器之类需要设备 API 的东西从这里走。 */
    void attachDevice(LavaFlowDevice device) { owner = device; }

    /**
     * 组合图像采样器的兜底采样器。快照-10 起有的通道（OIT 的深度界通道）把裸纹理视图塞进
     * COMBINED_IMAGE_SAMPLER 的槽位，没有配套采样器；这类槽位要的是最近邻 + clamp-to-edge。
     */
    synchronized com.mojang.renderpearl.api.textures.GpuSampler defaultSampler() {
        if (defaultSampler == null) {
            defaultSampler = owner.createSampler(
                    com.mojang.renderpearl.api.textures.AddressMode.CLAMP_TO_EDGE,
                    com.mojang.renderpearl.api.textures.AddressMode.CLAMP_TO_EDGE,
                    com.mojang.renderpearl.api.textures.FilterMode.NEAREST,
                    com.mojang.renderpearl.api.textures.FilterMode.NEAREST, 1, java.util.OptionalDouble.empty());
        }
        return defaultSampler;
    }

    synchronized long legacyRenderPass(int[] colorFormats, int[] colorLoadOps, boolean[] colorStores,
                                       int depthFormat, int depthLoadOp, boolean depthStore) {
        LegacyRenderPassKey key = new LegacyRenderPassKey(colorFormats, colorLoadOps, colorStores,
                depthFormat, depthLoadOp, depthStore);
        Long cached = legacyRenderPasses.get(key);
        if (cached != null) return cached;
        try (MemoryStack stack = stackPush()) {
            int attachmentCount = depthFormat == VK_FORMAT_UNDEFINED ? 0 : 1;
            for (int format : colorFormats) if (format != VK_FORMAT_UNDEFINED) attachmentCount++;
            VkAttachmentDescription.Buffer attachments = VkAttachmentDescription.calloc(attachmentCount, stack);
            VkAttachmentReference.Buffer colorReferences = VkAttachmentReference.calloc(colorFormats.length, stack);
            int attachmentIndex = 0;
            for (int i = 0; i < colorFormats.length; i++) {
                int format = colorFormats[i];
                if (format == VK_FORMAT_UNDEFINED) {
                    colorReferences.get(i).attachment(VK_ATTACHMENT_UNUSED)
                            .layout(LavaFlowVk.colorAttachmentLayout());
                    continue;
                }
                attachments.get(attachmentIndex).format(format).samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(colorLoadOps[i])
                        .storeOp(colorStores[i] ? VK_ATTACHMENT_STORE_OP_STORE : VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(LavaFlowVk.colorAttachmentLayout())
                        .finalLayout(LavaFlowVk.colorAttachmentLayout());
                colorReferences.get(i).attachment(attachmentIndex++)
                        .layout(LavaFlowVk.colorAttachmentLayout());
            }
            VkAttachmentReference depthReference = null;
            if (depthFormat != VK_FORMAT_UNDEFINED) {
                attachments.get(attachmentIndex).format(depthFormat).samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(depthLoadOp)
                        .storeOp(depthStore ? VK_ATTACHMENT_STORE_OP_STORE : VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(LavaFlowVk.depthAttachmentLayout())
                        .finalLayout(LavaFlowVk.depthAttachmentLayout());
                depthReference = VkAttachmentReference.calloc(stack).attachment(attachmentIndex)
                        .layout(LavaFlowVk.depthAttachmentLayout());
            }
            VkSubpassDescription.Buffer subpass = VkSubpassDescription.calloc(1, stack);
            subpass.get(0).pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
                    .colorAttachmentCount(colorReferences.remaining())
                    .pColorAttachments(colorReferences);
            if (depthReference != null) subpass.get(0).pDepthStencilAttachment(depthReference);
            // The second dependency is the self-dependency VUID-vkCmdPipelineBarrier-None-07889 asks for: a
            // barrier recorded inside a render pass is only legal when the pass was created with a dependency from
            // the current subpass to itself whose scopes are a superset of the barrier's. Without it every in-pass
            // barrier was illegal whatever its masks said, which is why the earlier attempts to fix this (an
            // immediate ALL_COMMANDS barrier, then a TRANSFER source stage) kept failing validation. The official
            // backend does the same: its RenderPassCache builds subpass dependencies, and its encoder has a single
            // vkCmdPipelineBarrier site. Both masks are ALL_GRAPHICS because for a non-EXTERNAL srcSubpass every
            // stage bit must be one the graphics pipeline supports (00837/00838); ALL_GRAPHICS covers DRAW_INDIRECT
            // as well, so indirect parameters written inside a pass are covered too.
            // 3 条：EXTERNAL→0、0→0 带 BY_REGION、0→0 不带。
            // 通道内会有两种屏障——图像布局转换（dependencyFlags=0）和缓冲写可见性
            // （VK_DEPENDENCY_BY_REGION_BIT）。VUID-vkCmdPipelineBarrier-None-07889 要求
            // "屏障没带 BY_REGION，自依赖也不许带"，所以两条自依赖都要有，各管一种。
            VkSubpassDependency.Buffer dependencies = VkSubpassDependency.calloc(3, stack);
            dependencies.get(0).srcSubpass(VK_SUBPASS_EXTERNAL);
            dependencies.get(0).dstSubpass(0);
            dependencies.get(0).srcStageMask(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
            // NOT ALL_COMMANDS here: the dependency targets subpass 0, and for a non-EXTERNAL
            // dstSubpass every bit of dstStageMask has to be a stage the graphics pipeline supports
            // (VUID-VkRenderPassCreateInfo-pDependencies-00838). The validation layer flagged it the
            // moment a test drove this path for the first time. ALL_GRAPHICS keeps the intent: every
            // graphics stage in the subpass waits for what came before, and this backend issues its
            // transfers outside render passes, so no transfer stage is left uncovered.
            dependencies.get(0).dstStageMask(VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT);
            dependencies.get(0).srcAccessMask(0);
            dependencies.get(0).dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            dependencies.get(1).srcSubpass(0).dstSubpass(0)
                    .srcStageMask(VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT)
                    .dstStageMask(VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT)
                    .dependencyFlags(VK_DEPENDENCY_BY_REGION_BIT)
                    .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            dependencies.get(2).srcSubpass(0).dstSubpass(0)
                    .srcStageMask(VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT)
                    .dstStageMask(VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT)
                    .dependencyFlags(0)
                    .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);

            VkRenderPassCreateInfo info = VkRenderPassCreateInfo.calloc(stack).sType$Default()
                    .pAttachments(attachments).pSubpasses(subpass).pDependencies(dependencies);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateRenderPass(device, info, null, out), "vkCreateRenderPass(fallback)");
            long renderPass = out.get(0);
            legacyRenderPasses.put(key.copy(), renderPass);
            return renderPass;
        }
    }

    /**
     * 按 layout 的子通道结构建旧版渲染通道。附件按 layout 顺序给出（OIT 的深度附件夹在颜色附件中间，
     * 不能沿用"颜色在前、深度在后"的顺序）。每个子通道各自带一条自依赖（通道内屏障的合法性来源），
     * 相邻子通道之间再补一条写后读写依赖，覆盖"后一个子通道读前一个子通道输出"的语义。
     */
    synchronized long legacyRenderPassLayout(List<com.mojang.renderpearl.api.pipeline.RenderPassLayout.Subpass> subpasses,
                                             int[] formats, int[] loadOps, boolean[] storeFlags,
                                             int depthLayoutIndex, int depthLoadOp, boolean depthStore) {
        StringBuilder sig = new StringBuilder("sp=").append(subpasses.size());
        for (com.mojang.renderpearl.api.pipeline.RenderPassLayout.Subpass s : subpasses) {
            sig.append("|c");
            for (int i = 0; i < s.colorAttachments().size(); i++) sig.append(s.colorAttachments().getByte(i)).append(',');
            sig.append("|i");
            for (int i = 0; i < s.inputAttachments().size(); i++) sig.append(s.inputAttachments().getByte(i)).append(',');
            sig.append("|d").append(s.depthStencilAttachment());
        }
        for (int f : formats) sig.append("|f").append(f);
        for (int l : loadOps) sig.append("|l").append(l);
        for (boolean st : storeFlags) sig.append("|s").append(st ? 1 : 0);
        sig.append("|ds").append(depthStore ? 1 : 0);
        sig.append("|dl").append(depthLoadOp).append("|di").append(depthLayoutIndex);
        String key = sig.toString();
        Long cached = legacyLayoutPasses.get(key);
        if (cached != null) return cached;
        try (MemoryStack stack = stackPush()) {
            int n = formats.length;
            // 多子通道通道里，附件自始至终只用一种布局：GENERAL。
            //
            // 原因：同一张附件在一个子通道里当颜色写入、在下一个子通道里当输入附件读取
            // （OIT 全是这种结构）。如果写 COLOR_ATTACHMENT_OPTIMAL / 读 SHADER_READ_ONLY_OPTIMAL，
            // 每个子通道边界都要做一次整张图的布局转换 —— 瓦片式 GPU 上就是把 tile 全量存回
            // 再读回。OIT 有 5 个子通道、四张 1080p 浮点附件，实测 OIT 一条通道 32~36ms，
            // 而 Solid 只有 2.4ms。
            // GENERAL 同时合法用于颜色写入和 subpassLoad，整条通道零转换。客户端自带的 Vulkan
            // 后端也是这么做的（RenderPassCache 里 finalLayout 一律 GENERAL）。
            // 单子通道通道没有这个问题，保持 COLOR_ATTACHMENT_OPTIMAL，免得丢掉压缩。
            // 只有"跨子通道既当颜色写又当输入读"的附件才需要 GENERAL；只在某一个子通道里当
            // 颜色写、从不被 subpassLoad 的附件照旧用 COLOR_ATTACHMENT_OPTIMAL，保住压缩。
            // OIT 里主颜色附件就是后者（只在 Composite 子通道写一次），跟着进 GENERAL 会白白
            // 多一次 Main/Color GENERAL->COLOR 的整图转换。
            boolean[] general = new boolean[n];
            for (int s = 0; s < subpasses.size(); s++) {
                com.mojang.renderpearl.api.pipeline.RenderPassLayout.Subpass sp = subpasses.get(s);
                for (int i = 0; i < sp.inputAttachments().size(); i++) {
                    int idx = sp.inputAttachments().getByte(i);
                    if (idx >= 0 && idx < n) general[idx] = true;
                }
            }
            int[] colorUses = new int[n];
            for (int s = 0; s < subpasses.size(); s++) {
                com.mojang.renderpearl.api.pipeline.RenderPassLayout.Subpass sp = subpasses.get(s);
                for (int i = 0; i < sp.colorAttachments().size(); i++) {
                    int idx = sp.colorAttachments().getByte(i);
                    if (idx >= 0 && idx < n) colorUses[idx]++;
                }
            }
            for (int i = 0; i < n; i++) if (colorUses[i] > 1) general[i] = true;
            int colorLayout = LavaFlowVk.colorAttachmentLayout();
            // 深度布局必须和别处同源：单子通道的 legacyRenderPass 用 depthAttachmentLayout()，
            // 通道开始前的转换也用它。这里写死 DEPTH_STENCIL_ATTACHMENT_OPTIMAL 时，开
            // attachmentGeneral（默认开）的机器上深度实际停在 GENERAL，vkCmdBeginRenderPass
            // 的 initialLayout 与实际布局不符——规范上是未定义行为，真机上表现为随机花屏/漏画。
            int depthLayout = LavaFlowVk.depthAttachmentLayout();
            VkAttachmentDescription.Buffer attachments = VkAttachmentDescription.calloc(n, stack);
            for (int i = 0; i < n; i++) {
                boolean isDepth = i == depthLayoutIndex;
                int layout = isDepth ? depthLayout
                        : (general[i] ? VK_IMAGE_LAYOUT_GENERAL : colorLayout);
                attachments.get(i).format(formats[i]).samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(isDepth ? depthLoadOp : loadOps[i])
                        .storeOp((isDepth ? depthStore : storeFlags[i])
                                ? VK_ATTACHMENT_STORE_OP_STORE : VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(layout)
                        .finalLayout(layout);
            }
            VkSubpassDescription.Buffer descs = VkSubpassDescription.calloc(subpasses.size(), stack);
            for (int s = 0; s < subpasses.size(); s++) {
                com.mojang.renderpearl.api.pipeline.RenderPassLayout.Subpass sp = subpasses.get(s);
                int colorCount = sp.colorAttachments().size();
                VkAttachmentReference.Buffer colorRefs = VkAttachmentReference.calloc(colorCount, stack);
                for (int i = 0; i < colorCount; i++) {
                    int idx = sp.colorAttachments().getByte(i);
                    colorRefs.get(i).attachment(idx == com.mojang.renderpearl.api.pipeline.RenderPassLayout.ATTACHMENT_UNUSED
                                    ? VK_ATTACHMENT_UNUSED : idx)
                            .layout(idx >= 0 && idx < n && general[idx]
                                    ? VK_IMAGE_LAYOUT_GENERAL : colorLayout);
                }
                VkSubpassDescription desc = descs.get(s);
                desc.pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
                        .colorAttachmentCount(colorCount).pColorAttachments(colorRefs);
                int inputCount = sp.inputAttachments().size();
                if (inputCount > 0) {
                    VkAttachmentReference.Buffer inputRefs = VkAttachmentReference.calloc(inputCount, stack);
                    for (int i = 0; i < inputCount; i++) {
                        // 与描述符侧同源：LavaFlowVk.attachmentLayout()。两处各写各的值会
                        // 悄悄分叉（85fbbf4 就分叉了），分叉之后 subpassLoad 读的是脏数据，
                        // 而驱动不会为这种不一致报错。
                        inputRefs.get(i).attachment(sp.inputAttachments().getByte(i))
                                .layout(LavaFlowVk.attachmentLayout());
                    }
                    desc.pInputAttachments(inputRefs);
                }
                int depthIndex = sp.depthStencilAttachment();
                if (depthIndex != com.mojang.renderpearl.api.pipeline.RenderPassLayout.ATTACHMENT_UNUSED) {
                    desc.pDepthStencilAttachment(VkAttachmentReference.calloc(stack).attachment(depthIndex)
                            .layout(depthLayout));
                }
            }
            // 每个子通道两条自依赖：一条带 BY_REGION（配缓冲写可见性屏障），一条不带
            // （配图像布局转换屏障）。理由见 legacyRenderPass 里那段注释。
            int depCount = 1 + subpasses.size() * 2 + Math.max(0, subpasses.size() - 1);
            VkSubpassDependency.Buffer deps = VkSubpassDependency.calloc(depCount, stack);
            int di = 0;
            deps.get(di++).srcSubpass(VK_SUBPASS_EXTERNAL).dstSubpass(0)
                    .srcStageMask(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT)
                    .dstStageMask(VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT)
                    .srcAccessMask(0).dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            for (int s = 0; s < subpasses.size(); s++) {
                deps.get(di++).srcSubpass(s).dstSubpass(s)
                        .srcStageMask(VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT)
                        .dstStageMask(VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT)
                        .dependencyFlags(VK_DEPENDENCY_BY_REGION_BIT)
                        .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
                deps.get(di++).srcSubpass(s).dstSubpass(s)
                        .srcStageMask(VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT)
                        .dstStageMask(VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT)
                        .dependencyFlags(0)
                        .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            }
            // 相邻子通道之间只需要"颜色/深度写入 -> 输入附件读取与颜色/深度再写"。
            // 这里给到 COLOR_ATTACHMENT_OUTPUT + EARLY/LATE_FRAGMENT_TESTS，片段阶段负责输入附件读取；
            // 比 ALL_GRAPHICS 窄，在瓦片式 GPU 上少一次整条图形管线的等待。
            for (int s = 1; s < subpasses.size(); s++) {
                deps.get(di++).srcSubpass(s - 1).dstSubpass(s)
                        .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                                | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                                | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT)
                        .dstStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                                | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
                                | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                                | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT)
                        .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                                | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                                | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                                | VK_ACCESS_INPUT_ATTACHMENT_READ_BIT
                                | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                                | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
            }
            VkRenderPassCreateInfo info = VkRenderPassCreateInfo.calloc(stack).sType$Default()
                    .pAttachments(attachments).pSubpasses(descs).pDependencies(deps);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateRenderPass(device, info, null, out), "vkCreateRenderPass(layout)");
            long handle = out.get(0);
            legacyLayoutPasses.put(key, handle);
            return handle;
        }
    }

    synchronized long legacyFramebuffer(long renderPass, long[] views, int width, int height) {
        LegacyFramebufferKey key = new LegacyFramebufferKey(renderPass, views, width, height);
        Long cached = legacyFramebuffers.get(key);
        if (cached != null) return cached;
        try (MemoryStack stack = stackPush()) {
            VkFramebufferCreateInfo info = VkFramebufferCreateInfo.calloc(stack).sType$Default()
                    .renderPass(renderPass).pAttachments(stack.longs(views)).width(width).height(height).layers(1);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateFramebuffer(device, info, null, out), "vkCreateFramebuffer(fallback)");
            long framebuffer = out.get(0);
            LegacyFramebufferKey stored = key.copy();
            legacyFramebuffers.put(stored, framebuffer);
            // Registered under every view it names: an entry has to be findable from each of them.
            for (long attachment : stored.views) {
                framebuffersByView.computeIfAbsent(attachment, ignored -> new ArrayList<>(4)).add(stored);
            }
            return framebuffer;
        }
    }

    synchronized void releaseLegacyFramebuffers(long view) {
        List<LegacyFramebufferKey> keys = framebuffersByView.remove(view);
        if (keys == null) return;
        for (LegacyFramebufferKey key : keys) {
            Long framebuffer = legacyFramebuffers.remove(key);
            if (framebuffer != null) vkDestroyFramebuffer(device, framebuffer, null);
            // Unlinked from the table, so unlink it from the buckets of the views it also named. The
            // one being released is already gone from the index, which is why a miss is expected here.
            for (long attachment : key.views) {
                List<LegacyFramebufferKey> bucket = framebuffersByView.get(attachment);
                if (bucket != null) bucket.remove(key);
            }
        }
    }

    // ---- 管线缓存 ----------------------------------------------------------------
    // Mali 的着色器编译发生在管线创建/首次绘制，一次能到几百毫秒。这几百毫秒全落在进世界那几帧里，
    // 表现就是"刚进去很卡、过一会才好"。VkPipelineCache 让驱动把编译产物存成一块 blob：第一次跑还是
    // 慢，之后启动直接复用。此前 vkCreateGraphicsPipelines 的 pipelineCache 参数是 0，等于每次
    // 启动都从头编译。前端那个 PipelineCache 缓存的是管线对象，不是这份编译产物，两者不是一回事。
    private long pipelineCache = NULL;
    private java.nio.file.Path pipelineCacheFile;
    /** 上次存盘时的缓存字节数与时刻：只有新管线编出来才写盘，30 秒节流。 */
    private long pipelineCacheSavedBytes;
    private long pipelineCacheLastSaveNanos;
    /** -Dlavaflow.pipelineCacheAutosave=false 可关；每帧都要读，所以只查一次系统属性。 */
    private static final boolean PIPELINE_CACHE_AUTOSAVE =
            Boolean.parseBoolean(System.getProperty("lavaflow.pipelineCacheAutosave", "true"));
    /** 存盘走后台单线程：vkGetPipelineCacheData 必须在渲染线程（与 vkCreateGraphicsPipelines 外部同步），
     *  但 300KB 的写盘不必占着渲染线程。顺序执行，最后一次写盘生效。 */
    private static final java.util.concurrent.ExecutorService PIPELINE_CACHE_WRITER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "LavaFlow pipeline cache writer");
                t.setDaemon(true);
                return t;
            });

    /** 等后台写盘把排队的活干完（close 时用：数据已在渲染线程取出，只等文件落地）。 */
    private static void flushPipelineCacheWriter() {
        try {
            PIPELINE_CACHE_WRITER.submit(() -> { }).get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Throwable ignored) {
            // 等不到也照常退出：缓存只影响下次复用速度，不影响正确性。
        }
    }

    long pipelineCache() { return pipelineCache; }

    /**
     * 默认开着（{@code -Dlavaflow.pipelineCache=false} 关掉）。
     *
     * <p>2026-12-07 在 Mali-G76 上实测：载入缓存后进世界那段卡顿分毫未减，[pipe] 一条也没打，
     * 说明这台机器的着色器编译不在 vkCreateGraphicsPipelines 里。所以它对本机**没有可测收益**，
     * 但代价也只有一个 160KB 的文件——而某些驱动把编译推迟到首次绘制，对那种驱动这份产物是有用的，
     * 于是留着默认开。真要排查问题时可以一键关掉。
     */
    private void createPipelineCache() {
        if ("false".equalsIgnoreCase(System.getProperty("lavaflow.pipelineCache", "true"))) return;
        try {
            java.nio.file.Path file = java.nio.file.Path.of(
                    System.getProperty("lavaflow.pipelineCacheFile", "lavaflow-pipeline-cache.bin"));
            pipelineCacheFile = file;
            ByteBuffer initial = null;
            if (java.nio.file.Files.isRegularFile(file)) {
                byte[] data = java.nio.file.Files.readAllBytes(file);
                if (data.length > 0 && data.length < (32 << 20)) {
                    initial = MemoryUtil.memAlloc(data.length);
                    initial.put(data).flip();
                }
            }
            try (MemoryStack stack = stackPush()) {
                VkPipelineCacheCreateInfo info = VkPipelineCacheCreateInfo.calloc(stack).sType$Default();
                // LWJGL 的 setter 叫 pInitialData，并且会顺手把 initialDataSize 设成 remaining()。
                if (initial != null) info.pInitialData(initial);
                // VkPipelineCache 是 64 位句柄，LWJGL 这里要 LongBuffer。
                LongBuffer out = stack.mallocLong(1);
                if (vkCreatePipelineCache(device, info, null, out) == VK_SUCCESS) pipelineCache = out.get(0);
            }
            if (initial != null) MemoryUtil.memFree(initial);
            System.getLogger("LavaFlow").log(System.Logger.Level.INFO,
                    "[cache] " + LavaFlowLog.t("管线缓存", "pipeline cache")
                            + (initial == null
                                    ? LavaFlowLog.t("新建（这次启动会编译全部着色器）", "created (all shaders compile this run)")
                                    : LavaFlowLog.t("已载入", "loaded")));
        } catch (Throwable failure) {
            pipelineCache = NULL;
            System.getLogger("LavaFlow").log(System.Logger.Level.WARNING,
                    "[cache] " + LavaFlowLog.t("管线缓存不可用，退回每次编译：",
                            "pipeline cache unusable, compiling every time: ") + failure);
        }
    }

    /** 存回磁盘：vkGetPipelineCacheData 拿到的是驱动私有 blob，只有同一驱动同一设备能复用。 */
    private void savePipelineCache() {
        if (pipelineCache == NULL || pipelineCacheFile == null) return;
        try (MemoryStack stack = stackPush()) {
            PointerBuffer size = stack.mallocPointer(1);
            if (vkGetPipelineCacheData(device, pipelineCache, size, null) != VK_SUCCESS) return;
            int bytes = (int) Math.min(size.get(0), 32L << 20);
            if (bytes <= 0) return;
            ByteBuffer data = MemoryUtil.memAlloc(bytes);
            try {
                if (vkGetPipelineCacheData(device, pipelineCache, size, data) != VK_SUCCESS) return;
                byte[] out = new byte[bytes];
                data.get(out);
                pipelineCacheSavedBytes = bytes;
                pipelineCacheLastSaveNanos = System.nanoTime();
                java.nio.file.Path target = pipelineCacheFile;
                PIPELINE_CACHE_WRITER.execute(() -> {
                    try {
                        java.nio.file.Files.write(target, out);
                        System.getLogger("LavaFlow").log(System.Logger.Level.INFO,
                                "[cache] " + LavaFlowLog.t("管线缓存已存回磁盘：", "pipeline cache saved to disk: ")
                                        + out.length + LavaFlowLog.t(" 字节", " bytes"));
                    } catch (Throwable writeFailure) {
                        System.getLogger("LavaFlow").log(System.Logger.Level.WARNING,
                                "[cache] " + LavaFlowLog.t("管线缓存写盘失败：", "pipeline cache write failed: ")
                                        + writeFailure);
                    }
                });
            } finally {
                MemoryUtil.memFree(data);
            }
        } catch (Throwable failure) {
            System.getLogger("LavaFlow").log(System.Logger.Level.WARNING,
                    "[cache] " + LavaFlowLog.t("管线缓存存盘失败：", "pipeline cache save failed: ") + failure);
        }
    }

    /**
     * 管线缓存自动存盘。只在渲染线程上调：vkGetPipelineCacheData 与 vkCreateGraphicsPipelines
     * 碰的是同一份缓存，规范要求外部同步。原来只在 close() 里存，安卓上进程被系统杀掉时那一批新编译的管线
     * 就直接丢了；这里 30 秒节流、字节数变过才写。-Dlavaflow.pipelineCacheAutosave=false 可关。
     */
    void maybeSavePipelineCache() {
        if (pipelineCache == NULL || pipelineCacheFile == null) return;
        if (!PIPELINE_CACHE_AUTOSAVE) return;
        if (System.nanoTime() - pipelineCacheLastSaveNanos < 30_000_000_000L) return;
        try (MemoryStack stack = stackPush()) {
            PointerBuffer size = stack.mallocPointer(1);
            if (vkGetPipelineCacheData(device, pipelineCache, size, null) != VK_SUCCESS) return;
            pipelineCacheLastSaveNanos = System.nanoTime();
            if (size.get(0) <= 0 || size.get(0) == pipelineCacheSavedBytes) return;
        }
        savePipelineCache();
    }

    @Override public void close() {
        if (closed) return; closed = true;
        if (device != null && pipelineCache != NULL) {
            vkDeviceWaitIdle(device);
            savePipelineCache();
            flushPipelineCacheWriter();
            vkDestroyPipelineCache(device, pipelineCache, null);
            pipelineCache = NULL;
        }
        if (device != null) vkDeviceWaitIdle(device);
        if (device != null) {
            for (long framebuffer : legacyFramebuffers.values()) vkDestroyFramebuffer(device, framebuffer, null);
            legacyFramebuffers.clear();
            framebuffersByView.clear();
            for (long renderPass : legacyRenderPasses.values()) vkDestroyRenderPass(device, renderPass, null);
            for (long renderPass : legacyLayoutPasses.values()) vkDestroyRenderPass(device, renderPass, null);
            legacyRenderPasses.clear();
        }
        if (commandPool != NULL) vkDestroyCommandPool(device, commandPool, null);
        if (device != null) vkDestroyDevice(device, null);
        if (surface != NULL && instance != null) vkDestroySurfaceKHR(instance, surface, null);
        if (debugMessenger != NULL && instance != null) {
            EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, debugMessenger, null);
        }
        if (debugCallback != null) debugCallback.free();
        if (instance != null) vkDestroyInstance(instance, null);
        if (properties != null) properties.free();
        commandPool = surface = debugMessenger = NULL;
        device = null; instance = null; properties = null; debugCallback = null;
    }
}

