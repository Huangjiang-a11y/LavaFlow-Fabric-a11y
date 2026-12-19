package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkExtent3D;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import dev.lavaflow.vulkan.VulkanException;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.vulkan.VK10.*;

/** LavaFlow-owned 2D, array, or cube-compatible Vulkan image. */
final class LavaFlowGpuTexture implements GpuTexture {
    private final LavaFlowDevice device;
    private final LavaFlowVulkanContext context;
    // 26.3 turned GpuTexture into an interface, so the fields its abstract base class used to hold
    // for us have to live here. The constructor parameter list is exactly that former super(...) call.
    private final int usage;
    private final String label;

    /** 前端给的标签，诊断用；没有标签时给一个固定的占位，免得聚合时分不清"空"和"缺"。 */
    String label() { return label == null ? "(unlabeled)" : label; }
    private final GpuFormat format;
    private final int width;
    private final int height;
    private final int depthOrLayers;
    private final int mipLevels;
    private final long image;
    private final long memory;
    private int views;
    private int layout = VK_IMAGE_LAYOUT_UNDEFINED;
    private boolean closed;
    private boolean destroyed;
    // Views kept for the partial-clear path, one per mip. See cachedClearView.
    private final Map<Integer, LavaFlowGpuTextureView> clearViews = new HashMap<>();

    LavaFlowGpuTexture(LavaFlowDevice device, int usage, String label, GpuFormat format,
                       int width, int height, int depthOrLayers, int mipLevels) {
        if (width <= 0 || height <= 0 || depthOrLayers <= 0 || mipLevels <= 0)
            throw new IllegalArgumentException("Texture dimensions and mip count must be positive");
        this.usage = usage;
        this.label = label;
        this.format = format;
        this.width = width;
        this.height = height;
        this.depthOrLayers = depthOrLayers;
        this.mipLevels = mipLevels;
        this.device = device;
        this.context = device.context();
        long createdImage = NULL;
        long allocatedMemory = NULL;
        try (MemoryStack stack = stackPush()) {
            VkExtent3D extent = VkExtent3D.calloc(stack).set(width, height, 1);
            VkImageCreateInfo info = VkImageCreateInfo.calloc(stack).sType$Default()
                    .flags((usage & GpuTexture.USAGE_CUBEMAP_COMPATIBLE) != 0 ? VK_IMAGE_CREATE_CUBE_COMPATIBLE_BIT : 0)
                    .imageType(VK_IMAGE_TYPE_2D).format(LavaFlowVk.format(format)).extent(extent)
                    .mipLevels(mipLevels).arrayLayers(depthOrLayers).samples(VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK_IMAGE_TILING_OPTIMAL).usage(LavaFlowVk.textureUsage(usage, format))
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateImage(context.device(), info, null, out), "vkCreateImage");
            createdImage = out.get(0);
            VkMemoryRequirements requirements = VkMemoryRequirements.malloc(stack);
            vkGetImageMemoryRequirements(context.device(), createdImage, requirements);
            VkMemoryAllocateInfo allocation = VkMemoryAllocateInfo.calloc(stack).sType$Default()
                    .allocationSize(requirements.size()).memoryTypeIndex(context.findMemoryType(
                            requirements.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT));
            check(vkAllocateMemory(context.device(), allocation, null, out), "vkAllocateMemory(image)");
            allocatedMemory = out.get(0);
            check(vkBindImageMemory(context.device(), createdImage, allocatedMemory, 0), "vkBindImageMemory");
        } catch (Throwable failure) {
            if (allocatedMemory != NULL) vkFreeMemory(context.device(), allocatedMemory, null);
            if (createdImage != NULL) vkDestroyImage(context.device(), createdImage, null);
            throw failure;
        }
        image = createdImage;
        memory = allocatedMemory;
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(VulkanException.describe(operation, result));
    }

    // The getters below mirror Minecraft's own GpuTexture implementation, which LavaFlow used to
    // inherit: getWidth/getHeight shift the base dimension down by the mip level.
    @Override public int getWidth(int mipLevel) { return width >> mipLevel; }
    @Override public int getHeight(int mipLevel) { return height >> mipLevel; }
    @Override public int getDepthOrLayers() { return depthOrLayers; }
    @Override public int getMipLevels() { return mipLevels; }
    @Override public GpuFormat getFormat() { return format; }
    @Override public int usage() { return usage; }
    @Override public String getLabel() { return label; }

    long handle() { return image; }
    int layout() { return layout; }
    void layout(int value) { layout = value; }
    private int pendingLayout = -1;
    void pendingLayout(int target) { pendingLayout = target; }
    /** 反向转换在排队期抵消后，撤回未落地的挂起布局（已提交布局就是抵消后的来源布局）。 */
    void cancelPendingLayout() { pendingLayout = -1; }
    void commitLayout() { if (pendingLayout != -1) { layout = pendingLayout; pendingLayout = -1; } }

    /** Returns the layout that is currently in effect (pending if any, otherwise committed). */
    int effectiveLayout() { return pendingLayout != -1 ? pendingLayout : layout; }

    /**
     * A view of one mip, created once and reused by the partial-clear path instead of once per clear.
     *
     * <p>That path used to build both of its attachment views per call and destroy them on the way out,
     * and a device run measured what it cost: 13.3 partial clears per frame against 26.6 retired views
     * per frame — exactly double, every one of them labeled "UI items atlas" or "UI items atlas depth",
     * which is the pair this call clears. A view is an immutable handle; the clear rectangle is what
     * differs between calls.
     *
     * <p>The cached view holds a view reference, which is why {@link #close()} releases these before
     * deciding whether the texture can go: left alone they would keep {@code views} above zero forever
     * and the texture would never be destroyed.
     */
    synchronized LavaFlowGpuTextureView cachedClearView(int mipLevel) {
        if (closed) throw new IllegalStateException("Texture is closed");
        return clearViews.computeIfAbsent(mipLevel, mip -> new LavaFlowGpuTextureView(device, this, mip, 1));
    }

    synchronized void retainView() {
        if (destroyed) throw new IllegalStateException("Texture is destroyed");
        views++;
    }

    synchronized void releaseView() {
        if (--views < 0) throw new IllegalStateException("Texture view reference underflow");
        destroyIfUnreferenced();
    }

    @Override public void close() {
        // 先在本对象的锁内把 clear 视图摘下来并置空，销毁放到锁外：视图销毁会回调 releaseView()（要拿本
        // 对象的锁），而视图自己的 close() 是先拿视图锁、再拿本对象锁——持着本对象锁去销毁就是反序，
        // 两个线程反向操作时会互等。
        List<LavaFlowGpuTextureView> owned;
        synchronized (this) {
            if (closed) return;
            closed = true;
            // Release the views this class holds first: each carries a view reference, and while one lives,
            // destroyIfUnreferenced can never see views == 0. Image and view are destroyed by the same
            // deferred batch in insertion order, so the view goes before the image it viewed.
            owned = new ArrayList<>(clearViews.values());
            clearViews.clear();
        }
        for (LavaFlowGpuTextureView view : owned) view.close();
        synchronized (this) { destroyIfUnreferenced(); }
    }

    private void destroyIfUnreferenced() {
        if (!closed || views != 0 || destroyed) return;
        destroyed = true;
        LavaFlowFrameStats.textureRetired();
        device.defer(this::destroyNow);
    }

    /**
     * How this texture names itself in the churn counters: its label, or a description of it when it
     * has none. Never null, and that is the point — a texture without a label used to make the view
     * tally silently record nothing, which is the opposite of what a diagnostic is for.
     */
    String identity() {
        if (label != null) return label;
        return "[unlabeled " + width + "x" + height + " " + format + " mips=" + mipLevels
                + " layers=" + depthOrLayers + " usage=0x" + Integer.toHexString(usage) + "]";
    }

    private void destroyNow() {
        vkDestroyImage(context.device(), image, null);
        vkFreeMemory(context.device(), memory, null);
    }

    @Override public synchronized boolean isClosed() { return closed; }
}
