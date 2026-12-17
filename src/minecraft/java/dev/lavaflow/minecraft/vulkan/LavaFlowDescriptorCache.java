package dev.lavaflow.minecraft.vulkan;

import org.lwjgl.vulkan.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import dev.lavaflow.vulkan.VulkanException;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.VK_ERROR_OUT_OF_POOL_MEMORY;

/**
 * Reuses descriptor sets and buffer views across frames on devices without
 * {@code VK_KHR_push_descriptor}.
 *
 * <p>Allocating and writing a descriptor set is not cheap, and the bindings a frame needs are
 * largely the ones the previous frame needed. Sets are therefore keyed by the resources they point
 * at and kept until one of those resources is destroyed: a descriptor refers to memory rather than
 * to the values in it, so a set stays valid however often the contents are rewritten.
 *
 * <p>Destruction of a resource retires only the entries that reference it, through a reverse index
 * from resource handle to cache keys. Sets are never rewritten once cached, which is what makes
 * them safe to leave bound in command buffers that are still executing; retirement goes through the
 * device's deferred-release path so nothing is freed before the submission that used it completes.
 *
 * <p>The layout a set was built for counts as one of those resources, even though it is part of the key
 * rather than a resource the set points at. Handles are recyclable: reloading shaders closes every
 * pipeline, and a pipeline compiled afterwards can be handed a layout handle that was just released.
 * Without the layout registering itself here, such a reload would not miss the cache — it would hit an
 * entry built for a layout that no longer exists, and bind a set with a mismatched layout.
 */
final class LavaFlowDescriptorCache {
    private static final int SETS_PER_POOL = 256;

    private final LavaFlowVulkanContext context;
    private final LavaFlowDevice device;
    private final List<Long> pools = new ArrayList<>();
    private final Map<Key, CachedSet> sets = new HashMap<>();
    private final Map<Key, Long> bufferViews = new HashMap<>();
    private final Map<Long, List<Key>> byResource = new HashMap<>();
    // Reused across buffer-view lookups: the key is only read on lookup, and a stored key owns its
    // array (see Key.copy). Not thread-safe, like the rest of this cache — it lives on the render thread.
    private final long[] bufferViewKey = new long[3];
    private final Key bufferViewProbe = new Key();
    private final WriteScratch writeScratch = new WriteScratch();
    private int poolIndex;

    private record CachedSet(long set, long pool) {}

    LavaFlowDescriptorCache(LavaFlowVulkanContext context, LavaFlowDevice device) {
        this.context = context;
        this.device = device;
    }

    /** Identity of a cached object: the layout or format it was built for, plus the resources in it. */
    static final class Key {
        private long owner;
        private long[] values;
        private int hash;

        Key(long owner, long[] values) {
            this.owner = owner;
            this.values = values;
            this.hash = 31 * Long.hashCode(owner) + Arrays.hashCode(values);
        }

        /** For {@linkplain #reset reusable probes} only; a key that is retained must come from the constructor. */
        Key() {}

        /**
         * Retargets this key at {@code owner} and {@code values}. Only ever called on the per-caller probe used
         * for lookups: {@link #allocateAndStore} copies the key it retains, so a probe never ends up in a map
         * where a later reset could corrupt its hash.
         */
        Key reset(long owner, long[] values) {
            this.owner = owner;
            this.values = values;
            this.hash = 31 * Long.hashCode(owner) + Arrays.hashCode(values);
            return this;
        }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Key key)) return false;
            return owner == key.owner && Arrays.equals(values, key.values);
        }

        @Override public int hashCode() { return hash; }

        /** Returns a key that owns its array, so a caller may reuse the array it passed in. */
        Key copy() { return new Key(owner, values.clone()); }
    }

    /** Returns the set cached for {@code key}, or {@code 0} when there is none. The key is only read. */
    long lookup(Key key) {
        CachedSet cached = sets.get(key);
        return cached == null ? 0L : cached.set();
    }

    /**
     * Allocates a set for {@code layout} and caches it under {@code key}. Every resource handle the
     * set references is registered so destroying that resource retires exactly this entry.
     */
    long allocateAndStore(Key key, long layout, long[] resourceHandles) {
        LavaFlowFrameStats.descriptorSetAllocated();
        if (pools.isEmpty()) pools.add(createPool());
        try (MemoryStack stack = stackPush()) {
            // 分配请求和输出槽只建一次：它们放在循环里allocate的话，每轮都会在这一个栈帧里再占一块，
            // 池子永远分配不出来时就会一路涨到 LWJGL 的栈上限（真机上是 "OutOfMemoryError: Out of
            // stack space"，然后渲染线程每帧抛一次、空转）。
            VkDescriptorSetAllocateInfo allocation = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default();
            LongBuffer out = stack.mallocLong(1);
            LongBuffer setLayouts = stack.longs(layout);
            allocation.pSetLayouts(setLayouts);
            boolean triedFreshPool = false;
            while (true) {
                allocation.descriptorPool(pools.get(poolIndex));
                int result = vkAllocateDescriptorSets(context.device(), allocation, out);
                if (result == VK_SUCCESS) {
                    long set = out.get(0);
                    // The key is retained by both maps below, so it is copied on the way in. Callers may
                    // then build keys from scratch arrays they reuse across calls — see
                    // LavaFlowRenderPass.pushDescriptors, which runs on every descriptor change.
                    Key stored = key.copy();
                    sets.put(stored, new CachedSet(set, pools.get(poolIndex)));
                    for (long handle : resourceHandles) registerResource(handle, stored);
                    // The layout is half the key, so the entry must not outlive it either.
                    registerResource(layout, stored);
                    return set;
                }
                if (result != VK_ERROR_OUT_OF_POOL_MEMORY && result != VK_ERROR_FRAGMENTED_POOL) {
                    throw new IllegalStateException(VulkanException.describe("vkAllocateDescriptorSets", result));
                }
                if (triedFreshPool) {
                    // 刚建的空池也装不下：池的类型清单和这个布局对不上（例如布局里有池里没声明的
                    // 描述符类型）。以前这里会不停地新建池、永不返回，真机上就是渲染线程卡死；
                    // 现在直接说清楚，别再静默吃掉整局游戏。
                    throw new IllegalStateException("descriptor pool cannot satisfy a set layout "
                            + "(pool sizes: uniform buffer, dynamic uniform buffer, combined image sampler, "
                            + "uniform texel buffer, input attachment); layout handle " + layout);
                }
                poolIndex++;
                if (poolIndex == pools.size()) {
                    pools.add(createPool());
                    triedFreshPool = true;
                }
            }
        }
    }

    /** Returns a buffer view for the given range, creating and caching it on first use. */
    long bufferView(long buffer, int format, long offset, long length) {
        bufferViewKey[0] = buffer;
        bufferViewKey[1] = offset;
        bufferViewKey[2] = length;
        Key probe = bufferViewProbe.reset(format, bufferViewKey);
        Long cached = bufferViews.get(probe);
        if (cached != null) return cached;
        try (MemoryStack stack = stackPush()) {
            VkBufferViewCreateInfo info = VkBufferViewCreateInfo
                    .calloc(stack).sType$Default().buffer(buffer).format(format).offset(offset).range(length);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateBufferView(context.device(), info, null, out), "vkCreateBufferView");
            long view = out.get(0);
            Key stored = probe.copy();
            bufferViews.put(stored, view);
            registerResource(buffer, stored);
            return view;
        }
    }

    private void registerResource(long handle, Key key) {
        byResource.computeIfAbsent(handle, ignored -> new ArrayList<>(4)).add(key);
    }

    /**
     * Retires every cached set and buffer view that references {@code handle}, because that resource
     * is being destroyed. Entries leave the maps at once so nothing stale is handed out again; the
     * Vulkan objects are released once the submissions that used them have completed.
     */
    void invalidate(long handle) {
        List<Key> keys = byResource.remove(handle);
        if (keys == null) return;
        LavaFlowFrameStats.descriptorCacheInvalidated();
        List<CachedSet> staleSets = new ArrayList<>(keys.size());
        List<Long> staleViews = new ArrayList<>(0);
        for (Key key : keys) {
            CachedSet set = sets.remove(key);
            if (set != null) staleSets.add(set);
            Long view = bufferViews.remove(key);
            if (view != null) staleViews.add(view);
        }
        if (staleSets.isEmpty() && staleViews.isEmpty()) return;
        device.defer(() -> {
            for (Long view : staleViews) vkDestroyBufferView(context.device(), view, null);
            if (staleSets.isEmpty()) return;
            // 按 pool 归组再删：vkFreeDescriptorSets 一次能收一组集合。以前一帧里循环 stack.longs
            // 会把 64KB 栈撑爆（真机 26.3 加载界面 OutOfMemoryError: Out of stack space，
            // LavaFlowDescriptorCache.java:192）。现在每 2048 个一组、每组一个栈帧（16KB，且在 emitBarrier2 那条 24KB 线以下），
            // 既不会撑爆，也不必每份集合 push/pop 一次。
            java.util.LinkedHashMap<Long, java.util.ArrayList<Long>> byPool = new java.util.LinkedHashMap<>();
            for (CachedSet set : staleSets) {
                byPool.computeIfAbsent(set.pool(), ignored -> new java.util.ArrayList<>(256)).add(set.set());
            }
            for (java.util.Map.Entry<Long, java.util.ArrayList<Long>> entry : byPool.entrySet()) {
                java.util.ArrayList<Long> ids = entry.getValue();
                for (int from = 0; from < ids.size(); from += 2048) {
                    int to = Math.min(ids.size(), from + 2048);
                    try (MemoryStack stack = stackPush()) {
                        LongBuffer buffer = stack.mallocLong(to - from);
                        for (int i = from; i < to; i++) buffer.put(i - from, ids.get(i));
                        check(vkFreeDescriptorSets(context.device(), entry.getKey(), buffer),
                                "vkFreeDescriptorSets");
                    }
                }
            }
        });
    }

    WriteScratch writes() { return writeScratch; }

    void destroy() {
        writeScratch.close();
        for (long view : bufferViews.values()) vkDestroyBufferView(context.device(), view, null);
        for (long pool : pools) vkDestroyDescriptorPool(context.device(), pool, null);
        bufferViews.clear();
        sets.clear();
        byResource.clear();
        pools.clear();
        poolIndex = 0;
    }

    /**
     * Reusable structures for building descriptor writes.
     *
     * <p>Building the writes for one set of bindings used to allocate, per descriptor change: a
     * {@code VkWriteDescriptorSet.Buffer}, a {@code VkWriteDescriptorSet} view per entry, and a buffer or
     * image info per entry. Descriptor changes happen far more often than sets are allocated, so these are
     * kept between pushes and grown on demand instead.
     *
     * <p>Heap-allocated on purpose: each view holds a pointer into the buffer it came from, so a
     * stack-allocated buffer would leave them dangling once the call returned. Freed with the pools in
     * {@link #destroy()}.
     *
     * <p>The structures keep every field a previous push left them, so callers must write every field they
     * rely on and clear the union members they do not — see LavaFlowRenderPass.buildWrites.
     *
     * <p>Not thread-safe, like the rest of this cache.
     */
    static final class WriteScratch implements AutoCloseable {
        private VkWriteDescriptorSet.Buffer writeBuffer;
        private VkWriteDescriptorSet[] writes = new VkWriteDescriptorSet[0];
        // One single-element buffer per entry: pBufferInfo/pImageInfo take a pointer to one info struct, so
        // the infos cannot be shared between entries the way the write structures can be.
        private VkDescriptorBufferInfo.Buffer[] bufferInfos = new VkDescriptorBufferInfo.Buffer[0];
        private VkDescriptorImageInfo.Buffer[] imageInfos = new VkDescriptorImageInfo.Buffer[0];

        /** Returns a write structure per entry, reusing the ones kept from the previous call. */
        VkWriteDescriptorSet.Buffer writes(int count) {
            if (writeBuffer == null || writeBuffer.capacity() < count) {
                close();
                writeBuffer = VkWriteDescriptorSet.calloc(count);
                writes = new VkWriteDescriptorSet[count];
                for (int i = 0; i < count; i++) writes[i] = writeBuffer.get(i);
                bufferInfos = new VkDescriptorBufferInfo.Buffer[count];
                for (int i = 0; i < count; i++) bufferInfos[i] = VkDescriptorBufferInfo.calloc(1);
                imageInfos = new VkDescriptorImageInfo.Buffer[count];
                for (int i = 0; i < count; i++) imageInfos[i] = VkDescriptorImageInfo.calloc(1);
            }
            // This buffer is handed to vkUpdateDescriptorSets as it is, and LWJGL passes its remaining() as
            // descriptorWriteCount -- so remaining() has to be this call's entry count, not the capacity the
            // buffer happens to have grown to for an earlier push. Left alone, a push with fewer entries than
            // a previous one told the driver to read the slots that previous push filled: stale descriptor set
            // and buffer handles, possibly of objects already destroyed, which is where the Mali-G76 run
            // crashed (SIGSEGV inside vkUpdateDescriptorSets, intermittently, right after entering a world).
            writeBuffer.position(0).limit(count);
            return writeBuffer;
        }

        VkWriteDescriptorSet write(int index) { return writes[index]; }
        VkDescriptorBufferInfo.Buffer bufferInfo(int index) { return bufferInfos[index]; }
        VkDescriptorImageInfo.Buffer imageInfo(int index) { return imageInfos[index]; }

        @Override public void close() {
            if (writeBuffer != null) { writeBuffer.free(); writeBuffer = null; }
            for (VkDescriptorBufferInfo.Buffer info : bufferInfos) info.free();
            for (VkDescriptorImageInfo.Buffer info : imageInfos) info.free();
            writes = new VkWriteDescriptorSet[0];
            bufferInfos = new VkDescriptorBufferInfo.Buffer[0];
            imageInfos = new VkDescriptorImageInfo.Buffer[0];
        }
    }

    private long createPool() {
        try (MemoryStack stack = stackPush()) {
            // 池的尺寸清单必须覆盖布局里可能出现的每一种描述符：漏一种，含那种描述的 set 就永远
            // 分配不出来（vkAllocateDescriptorSets 报 OUT_OF_POOL_MEMORY），而不只是慢一点。
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(5, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(SETS_PER_POOL * 4);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).descriptorCount(SETS_PER_POOL * 8);
            sizes.get(2).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(SETS_PER_POOL * 4);
            sizes.get(3).type(VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER).descriptorCount(SETS_PER_POOL * 2);
            // 26.4 的 OIT 通道把子通道的输入附件当描述符绑（subpassLoad），没有它整条通道都建不出 set。
            sizes.get(4).type(VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT).descriptorCount(SETS_PER_POOL * 4);
            VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT)
                    .maxSets(SETS_PER_POOL).pPoolSizes(sizes);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateDescriptorPool(context.device(), info, null, out), "vkCreateDescriptorPool(cache)");
            return out.get(0);
        }
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(VulkanException.describe(operation, result));
    }
}
