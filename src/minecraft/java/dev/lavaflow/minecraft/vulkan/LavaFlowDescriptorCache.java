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
    /**
     * 每个资源在 {@link #byResource} 里的 key 列表软上限。失效条目只从 sets/bufferViews 移除，
     * 还挂在这个列表里；列表到 256 时清掉所有已失效且过了保护期（默认 60 秒）的旧 key，
     * 刚失效的不动。活 key 永远不删，失效项都还新（或全是活 key）时允许列表越过 256。
     */
    private static final int RESOURCE_KEY_SOFT_LIMIT = 256;
    /** 失效 key 保护期，默认 60 秒；-Dlavaflow.descriptorRetiredGraceSeconds 可调（0 立即清）。 */
    private static final long DEFAULT_RETIRED_GRACE_SECONDS = 60L;
    private static final long RETIRED_GRACE_NANOS = retiredGraceSeconds() * 1_000_000_000L;

    private static long retiredGraceSeconds() {
        String raw = System.getProperty("lavaflow.descriptorRetiredGraceSeconds");
        if (raw == null || raw.isBlank()) return DEFAULT_RETIRED_GRACE_SECONDS;
        try {
            long seconds = Long.parseLong(raw.trim());
            if (seconds >= 0) return Math.min(seconds, 86_400L);
        } catch (NumberFormatException ignored) { }
        LavaFlowLog.warn("config", "lavaflow.descriptorRetiredGraceSeconds=\"" + raw
                + "\" 不是非负整数，按 60 秒处理");
        return DEFAULT_RETIRED_GRACE_SECONDS;
    }

    private final LavaFlowVulkanContext context;
    private final LavaFlowDevice device;
    private final List<Pool> pools = new ArrayList<>();
    private final Map<Key, CachedSet> sets = new HashMap<>();
    private final Map<Key, Long> bufferViews = new HashMap<>();
    private final Map<Long, ResourceKeys> byResource = new HashMap<>();
    // Reused across buffer-view lookups: the key is only read on lookup, and a stored key owns its
    // array (see Key.copy). Not thread-safe, like the rest of this cache — it lives on the render thread.
    private final long[] bufferViewKey = new long[3];
    private final Key bufferViewProbe = new Key();
    private final WriteScratch writeScratch = new WriteScratch();
    private int poolIndex;

    /** 一个描述符池和它的空闲集合槽数，用来优先复用旧池而不是每次失效都新建池。 */
    private static final class Pool {
        final long handle;
        int free = SETS_PER_POOL;

        Pool(long handle) { this.handle = handle; }
    }

    private record CachedSet(long set, Pool pool) {}

    /**
     * 一个资源挂着的 key 列表和下次允许扫描的大小。列表到 256 清一次后，若仍在 256 以上
     * （活 key 或保护期内失效项），不每新增一条就全扫：要等列表再长出一段才扫下一次。
     */
    private static final class ResourceKeys {
        final List<Key> keys = new ArrayList<>(4);
        int nextPruneSize = RESOURCE_KEY_SOFT_LIMIT;
    }

    LavaFlowDescriptorCache(LavaFlowVulkanContext context, LavaFlowDevice device) {
        this.context = context;
        this.device = device;
    }

    /** Identity of a cached object: the layout or format it was built for, plus the resources in it. */
    static final class Key {
        private long owner;
        private long[] values;
        private int hash;
        /** 条目已从 sets/bufferViews 移除，等资源列表修剪时丢掉；不参与 equals/hash。 */
        boolean retired;
        /** 失效时刻（System.nanoTime），保护期内不删，避免刚失效就被清掉。 */
        long retiredAtNanos;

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
            // 分配请求和输出槽只建一次：放在循环里的话，每轮都会在这一个栈帧里再占一块，
            // 池子永远分配不出来时就会一路涨到 LWJGL 的栈上限（真机上是 "OutOfMemoryError:
            // Out of stack space"，然后渲染线程每帧抛一次、空转）。
            VkDescriptorSetAllocateInfo allocation = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default();
            LongBuffer out = stack.mallocLong(1);
            LongBuffer setLayouts = stack.longs(layout);
            allocation.pSetLayouts(setLayouts);
            boolean triedFreshPool = false;
            Pool pool = null;
            while (true) {
                if (pool == null) {
                    pool = nextPoolWithFreeSlot();
                    if (pool == null) {
                        // 所有旧池都没有空闲槽了才建新池；失效释放回来的槽会在下次分配时被优先选中。
                        pool = createPool();
                        pools.add(pool);
                        poolIndex = pools.size() - 1;
                        triedFreshPool = true;
                    }
                }
                allocation.descriptorPool(pool.handle);
                int result = vkAllocateDescriptorSets(context.device(), allocation, out);
                if (result == VK_SUCCESS) {
                    pool.free--;
                    long set = out.get(0);
                    // The key is retained by both maps below, so it is copied on the way in. Callers may
                    // then build keys from scratch arrays they reuse across calls — see
                    // LavaFlowRenderPass.pushDescriptors, which runs on every descriptor change.
                    Key stored = key.copy();
                    sets.put(stored, new CachedSet(set, pool));
                    for (long handle : resourceHandles) registerResource(handle, stored);
                    // The layout is half the key, so the entry must not outlive it either.
                    registerResource(layout, stored);
                    return set;
                }
                if (result != VK_ERROR_OUT_OF_POOL_MEMORY && result != VK_ERROR_FRAGMENTED_POOL) {
                    throw new IllegalStateException(VulkanException.describe("vkAllocateDescriptorSets", result));
                }
                // 池的某类配额先用尽时 maxSets 还有剩：标 0 跳过，继续找别的旧池或新建。
                pool.free = 0;
                pool = null;
                if (triedFreshPool) {
                    // 刚建的空池也装不下：池的类型清单和这个布局对不上（例如布局里有池里没声明的
                    // 描述符类型）。以前这里会不停地新建池、永不返回，真机上就是渲染线程卡死；
                    // 现在直接说清楚，别再静默吃掉整局游戏。
                    throw new IllegalStateException("descriptor pool cannot satisfy a set layout "
                            + "(pool sizes: uniform buffer, dynamic uniform buffer, combined image sampler, "
                            + "uniform texel buffer, input attachment); layout handle " + layout);
                }
            }
        }
    }

    /** 从 poolIndex 起环形找第一个还有空槽的旧池；都满了才返回 null 让调用方新建。 */
    private Pool nextPoolWithFreeSlot() {
        int n = pools.size();
        for (int i = 0; i < n; i++) {
            int index = poolIndex + i;
            if (index >= n) index -= n;
            Pool candidate = pools.get(index);
            if (candidate.free > 0) {
                poolIndex = index;
                return candidate;
            }
        }
        return null;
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
        ResourceKeys resource = byResource.computeIfAbsent(handle, ignored -> new ResourceKeys());
        List<Key> keys = resource.keys;
        keys.add(key);
        if (keys.size() >= resource.nextPruneSize) {
            pruneRetiredKeys(keys);
            resource.nextPruneSize = nextPruneSize(keys.size());
        }
    }

    /**
     * 清理后下一次触发的列表大小：低于软上限回到 256；仍在 256 以上则至少再长 128 条
     * （大列表按当前长度的一半）才再扫，避免长期活着的大列表每新增一个 key 都全表扫描。
     */
    static int nextPruneSize(int currentSize) {
        if (currentSize < RESOURCE_KEY_SOFT_LIMIT) return RESOURCE_KEY_SOFT_LIMIT;
        return currentSize + Math.max(RESOURCE_KEY_SOFT_LIMIT / 2, currentSize / 2);
    }

    /**
     * 软上限 256 触发：清掉列表里所有已失效且过了保护期的旧 key，近的失效不动，活 key 不动。
     * 只删 {@link Key#retired} 的条目：活着但还没失效的 key 必须保留，否则对应资源销毁时
     * 就漏回收了对应的 set；全活或全在保护期时列表允许继续超过 256。
     */
    static int pruneRetiredKeys(List<Key> keys) {
        return pruneRetiredKeys(keys, System.nanoTime(), RETIRED_GRACE_NANOS);
    }

    static int pruneRetiredKeys(List<Key> keys, long nowNanos, long graceNanos) {
        int removed = 0;
        for (java.util.Iterator<Key> it = keys.iterator(); it.hasNext(); ) {
            Key key = it.next();
            if (key.retired && nowNanos - key.retiredAtNanos >= graceNanos) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    /**
     * Retires every cached set and buffer view that references {@code handle}, because that resource
     * is being destroyed. Entries leave the maps at once so nothing stale is handed out again; the
     * Vulkan objects are released once the submissions that used them have completed.
     */
    void invalidate(long handle) {
        ResourceKeys resource = byResource.remove(handle);
        if (resource == null) return;
        List<Key> keys = resource.keys;
        LavaFlowFrameStats.descriptorCacheInvalidated();
        List<CachedSet> staleSets = new ArrayList<>(keys.size());
        List<Long> staleViews = new ArrayList<>(0);
        long retiredAt = System.nanoTime();
        for (Key key : keys) {
            CachedSet set = sets.remove(key);
            if (set != null) staleSets.add(set);
            Long view = bufferViews.remove(key);
            if (view != null) staleViews.add(view);
            // 其他资源列表里还留着这个 key：标成失效并记时刻，等列表到 256 修剪时丢掉过了保护期的。
            if (!key.retired) {
                key.retired = true;
                key.retiredAtNanos = retiredAt;
            }
        }
        if (staleSets.isEmpty() && staleViews.isEmpty()) return;
        device.defer(() -> {
            for (Long view : staleViews) vkDestroyBufferView(context.device(), view, null);
            if (staleSets.isEmpty()) return;
            // 按 pool 归组再删：vkFreeDescriptorSets 一次能收一组集合。以前一帧里循环 stack.longs
            // 会把 64KB 栈撑爆（真机 26.3 加载界面 OutOfMemoryError: Out of stack space，
            // LavaFlowDescriptorCache.java:192）。现在每 1024 个一组、每组一个栈帧（8KB），
            // 既不会撑爆，也不必每份集合 push/pop 一次。
            java.util.LinkedHashMap<Pool, java.util.ArrayList<Long>> byPool = new java.util.LinkedHashMap<>();
            for (CachedSet set : staleSets) {
                byPool.computeIfAbsent(set.pool(), ignored -> new java.util.ArrayList<>(256)).add(set.set());
            }
            for (java.util.Map.Entry<Pool, java.util.ArrayList<Long>> entry : byPool.entrySet()) {
                Pool pool = entry.getKey();
                java.util.ArrayList<Long> ids = entry.getValue();
                for (int from = 0; from < ids.size(); from += 1024) {
                    int to = Math.min(ids.size(), from + 1024);
                    try (MemoryStack stack = stackPush()) {
                        LongBuffer buffer = stack.mallocLong(to - from);
                        for (int i = from; i < to; i++) buffer.put(i - from, ids.get(i));
                        check(vkFreeDescriptorSets(context.device(), pool.handle, buffer),
                                "vkFreeDescriptorSets");
                    }
                    // 集合真正还给池之后才把槽记回空闲：下次分配优先复用这个旧池，不再只增不减。
                    pool.free = Math.min(SETS_PER_POOL, pool.free + (to - from));
                }
            }
        });
    }

    WriteScratch writes() { return writeScratch; }

    void destroy() {
        writeScratch.close();
        for (long view : bufferViews.values()) vkDestroyBufferView(context.device(), view, null);
        for (Pool pool : pools) vkDestroyDescriptorPool(context.device(), pool.handle, null);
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

    private Pool createPool() {
        try (MemoryStack stack = stackPush()) {
            // 池的尺寸清单必须覆盖布局里可能出现的每一种描述符：漏一种，含那种描述的 set 就永远
            // 分配不出来（vkAllocateDescriptorSets 报 OUT_OF_POOL_MEMORY），而不只是慢一点。
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(5, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(SETS_PER_POOL * 4);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).descriptorCount(SETS_PER_POOL * 8);
            sizes.get(2).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(SETS_PER_POOL * 4);
            sizes.get(3).type(VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER).descriptorCount(SETS_PER_POOL * 2);
            // 输入附件（OIT 的 subpassLoad 会绑它）也一起声明：本支没有 OIT，但布局由前端给，
            // 漏一种类型就会让整个池永远分配失败，代价与收益完全不对等。
            sizes.get(4).type(VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT).descriptorCount(SETS_PER_POOL * 4);
            VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT)
                    .maxSets(SETS_PER_POOL).pPoolSizes(sizes);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateDescriptorPool(context.device(), info, null, out), "vkCreateDescriptorPool(cache)");
            return new Pool(out.get(0));
        }
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(VulkanException.describe(operation, result));
    }
}
