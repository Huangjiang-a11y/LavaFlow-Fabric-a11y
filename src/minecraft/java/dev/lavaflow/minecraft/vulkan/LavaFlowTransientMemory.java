package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

final class LavaFlowTransientMemory implements TransientMemory {
    private static final long BLOCK_SIZE = 16L * 1024L * 1024L;
    private static final int ALL_GPU_USAGES = GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC
            | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_UNIFORM
            | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_INDIRECT_PARAMETERS;
    private static final Runnable NOOP = () -> {};

    private final LavaFlowDevice device;
    private final LavaFlowCommandEncoder encoder;
    private final CpuSlabs cpuSlabs = new CpuSlabs();
    private final List<MappedBlock> mappedBlocks = new ArrayList<>();
    private final List<GpuBlock> gpuBlocks = new ArrayList<>();
    private int mappedBlockIndex = -1;
    private int gpuBlockIndex = -1;
    /** 帧号，recycle() 每次 +1；块闲置超过这个帧数就归还，只留一块打底。 */
    private long frame;
    /** 上一帧实际用到的块数（本帧走到最后一块 + 1），用来判断哪些块是多余的。 */
    private int mappedUsed;
    private int gpuUsed;
    /** 块总字节数按增删增量维护：统计行每帧都要读，不必每次遍历块表求和。 */
    private long mappedBytesTotal;
    private long gpuBytesTotal;
    /**
     * 回收是巡检式的：每 {@link #TRIM_CHECK_FRAMES} 帧才扫一次块表，而不是每帧扫。
     * 扫一次只有 1～3 个元素，本身几乎不花时间；真正贵的是回收后又要重新分配
     * 16 MiB 块（VkBuffer 分配 + 映射有固定成本），所以阈值按秒给：
     * 上一帧没轮到的块闲置 10 秒才还，用过但近期不用的闲置 20 秒才还。
     * 实测高水位本身不大（稳态 1 块，突刺时最多 3 块），晚一点还不会一直占着不动。
     */
    private static final long TRIM_CHECK_FRAMES = 600;
    private static final long TRIM_SPARE_FRAMES = 600;
    private static final long TRIM_IDLE_FRAMES = 1200;

    private static final class MappedBlock {
        final LavaFlowGpuBuffer buffer;
        final GpuBufferSlice.MappedView mapping;
        long offset;
        /** 最后一次被分配到的帧号，供 recycle() 判断这块是不是闲置了。 */
        long lastUsedFrame = -1;

        MappedBlock(LavaFlowGpuBuffer buffer, GpuBufferSlice.MappedView mapping) {
            this.buffer = buffer;
            this.mapping = mapping;
        }
    }

    private static final class GpuBlock {
        final LavaFlowGpuBuffer buffer;
        long offset;
        long lastUsedFrame = -1;

        GpuBlock(LavaFlowGpuBuffer buffer) {
            this.buffer = buffer;
        }
    }

    /**
     * Releases one submit batch's CPU slabs once the work that read them has completed.
     *
     * <p>The slabs come from {@link MemoryUtil#memAlignedAlloc}, so they are released with the matching
     * free. Individual allocations are not released here: they are slices of these slabs.
     */
    static final class Retired implements AutoCloseable {
        private final List<ByteBuffer> slabs;

        Retired(List<ByteBuffer> slabs) {
            this.slabs = slabs;
        }

        @Override public void close() {
            for (ByteBuffer slab : slabs) MemoryUtil.memAlignedFree(slab);
        }
    }

    LavaFlowTransientMemory(LavaFlowDevice device, LavaFlowCommandEncoder encoder) {
        this.device = device;
        this.encoder = encoder;
    }

    @Override public ByteBuffer allocateCpu(long size, long alignment, long submitIndex, long lifetime) {
        if (size > Integer.MAX_VALUE) throw new IllegalArgumentException("CPU allocation exceeds 2 GiB");
        return cpuSlabs.allocate((int) size, alignment);
    }

    @Override public GpuBufferSlice.MappedView allocateStaging(long size, long alignment, int usage,
                                                               long submitIndex, long lifetime) {
        return allocateMapped(size, alignment);
    }

    @Override public GpuBufferSlice allocateGpu(long size, long alignment, int usage,
                                                long submitIndex, long lifetime) {
        return allocateDeviceLocal(size, alignment);
    }

    @Override public GpuBufferSlice.MappedView allocateGpuMapped(long size, long alignment, int usage,
                                                                 long submitIndex, long lifetime) {
        return allocateMapped(size, alignment);
    }

    @Override public GpuBufferSlice uploadStaging(List<ByteBuffer> sources, long alignment, int usage,
                                                  long submitIndex, long lifetime) {
        return uploadMapped(sources, alignment);
    }

    GpuBufferSlice uploadStaging(ByteBuffer source, long alignment) {
        GpuBufferSlice.MappedView allocation = allocateMapped(source.remaining(), alignment);
        // memAddress 已经含 position，别再补一次（缘由见 LavaFlowGpuBuffer.write 的注释）。
        MemoryUtil.memCopy(MemoryUtil.memAddress(source),
                MemoryUtil.memAddress(allocation.data()), source.remaining());
        return allocation.slice();
    }

    @Override public GpuBufferSlice uploadGpu(List<ByteBuffer> sources, long alignment, int usage,
                                              long submitIndex, long lifetime) {
        GpuBufferSlice staging = uploadMapped(sources, alignment);
        GpuBufferSlice destination = allocateDeviceLocal(staging.length(), alignment);
        encoder.copyToBuffer(staging, destination);
        return destination;
    }

    @Override public List<GpuBufferSlice> multiUploadStaging(List<ByteBuffer> sources, long alignment, int usage) {
        List<GpuBufferSlice> result = new ArrayList<>(sources.size());
        for (ByteBuffer source : sources) result.add(uploadStaging(source, alignment));
        return result;
    }

    @Override public List<GpuBufferSlice> multiUploadGpu(List<ByteBuffer> sources, long alignment, int usage) {
        if (sources.isEmpty()) return List.of();
        // 合并为单次大 staging 上传再分批 copy：把映射分配从 O(n) 降到 O(1)。
        // 每个子区间在 mapped 缓冲内按 reqAlign 对齐，等价于原各 source 独立 allocateMapped 的对齐行为，
        // 因而 copyToBuffer 的 src/dst 偏移仍满足设备对齐要求。
        long reqAlign = Math.max(1, alignment);
        // 布局先算准再分配。每个源都要落在 reqAlign 的边界上，所以所需字节数不是 remaining 的
        // 简单和：这里曾经只累加 remaining，而下面的循环却按 reqAlign 推进 off，末段一旦被对齐
        // 推过 total，memCopy 就写到 staging 区间之外，踩掉同一映射块里紧随其后的分配。
        long total = layoutSize(sources, reqAlign);
        GpuBufferSlice.MappedView staging = allocateMapped(total, alignment);
        long base = MemoryUtil.memAddress(staging.data());
        long off = 0;
        List<GpuBufferSlice> result = new ArrayList<>(sources.size());
        for (ByteBuffer source : sources) {
            off = alignUp(off, reqAlign);
            int len = source.remaining();
            MemoryUtil.memCopy(MemoryUtil.memAddress(source), base + off, len);
            GpuBufferSlice deviceLocal = allocateDeviceLocal(len, alignment);
            GpuBufferSlice srcSlice = staging.slice().slice(off, len);
            encoder.copyToBuffer(srcSlice, deviceLocal);
            result.add(deviceLocal);
            off += len;
        }
        return result;
    }

    private GpuBufferSlice.MappedView allocateMapped(long size, long alignment) {
        if (size <= 0 || size > Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid mapped allocation size");
        long requiredAlignment = Math.max(1, alignment);
        MappedBlock block = mappedBlockIndex < 0 ? null : mappedBlocks.get(mappedBlockIndex);
        long offset = block == null ? 0 : alignUp(block.offset, requiredAlignment);
        if (block == null || offset + size > block.buffer.size()) {
            // 向后找第一块装得下的：只看下一块会在块大小不一时跳过装得下的大块，
            // 白建新块、块表越滚越大。
            int nextIndex = -1;
            for (int i = mappedBlockIndex + 1; i < mappedBlocks.size(); i++) {
                if (mappedBlocks.get(i).buffer.size() >= size) { nextIndex = i; break; }
            }
            if (nextIndex >= 0) {
                block = mappedBlocks.get(nextIndex);
            } else {
                long capacity = Math.max(BLOCK_SIZE, alignUp(size, requiredAlignment));
                LavaFlowGpuBuffer buffer = (LavaFlowGpuBuffer)device.createBuffer(
                        () -> "LavaFlow transient mapped block",
                        ALL_GPU_USAGES | GpuBuffer.USAGE_MAP_WRITE, capacity);
                block = new MappedBlock(buffer, buffer.map(false, true));
                mappedBlocks.add(block);
                mappedBytesTotal += buffer.size();
                nextIndex = mappedBlocks.size() - 1;
            }
            mappedBlockIndex = nextIndex;
            offset = 0;
        }
        block.lastUsedFrame = frame;
        block.offset = offset + size;
        if (mappedBlockIndex + 1 > mappedUsed) mappedUsed = mappedBlockIndex + 1;
        ByteBuffer data = MemoryUtil.memByteBuffer(
                MemoryUtil.memAddress(block.mapping.data()) + offset, (int)size);
        return new GpuBufferSlice.MappedView(block.buffer.slice(offset, size), data, NOOP);
    }

    private GpuBufferSlice allocateDeviceLocal(long size, long alignment) {
        if (size <= 0) throw new IllegalArgumentException("Invalid GPU allocation size");
        long requiredAlignment = Math.max(1, alignment);
        GpuBlock block = gpuBlockIndex < 0 ? null : gpuBlocks.get(gpuBlockIndex);
        long offset = block == null ? 0 : alignUp(block.offset, requiredAlignment);
        if (block == null || offset + size > block.buffer.size()) {
            int nextIndex = -1;
            for (int i = gpuBlockIndex + 1; i < gpuBlocks.size(); i++) {
                if (gpuBlocks.get(i).buffer.size() >= size) { nextIndex = i; break; }
            }
            if (nextIndex >= 0) {
                block = gpuBlocks.get(nextIndex);
            } else {
                long capacity = Math.max(BLOCK_SIZE, alignUp(size, requiredAlignment));
                LavaFlowGpuBuffer buffer = (LavaFlowGpuBuffer)device.createBuffer(
                        () -> "LavaFlow transient GPU block", ALL_GPU_USAGES, capacity);
                block = new GpuBlock(buffer);
                gpuBlocks.add(block);
                gpuBytesTotal += buffer.size();
                nextIndex = gpuBlocks.size() - 1;
            }
            gpuBlockIndex = nextIndex;
            offset = 0;
        }
        block.lastUsedFrame = frame;
        block.offset = offset + size;
        if (gpuBlockIndex + 1 > gpuUsed) gpuUsed = gpuBlockIndex + 1;
        return block.buffer.slice(offset, size);
    }

    private GpuBufferSlice uploadMapped(List<ByteBuffer> sources, long alignment) {
        long size = 0;
        for (ByteBuffer source : sources) size = Math.addExact(size, source.remaining());
        GpuBufferSlice.MappedView allocation = allocateMapped(size, alignment);
        long destination = MemoryUtil.memAddress(allocation.data());
        long offset = 0;
        for (ByteBuffer source : sources) {
            int length = source.remaining();
            // memAddress 已含 position（见 LavaFlowGpuBuffer.write 那处注释），不能再加一次。
            MemoryUtil.memCopy(MemoryUtil.memAddress(source), destination + offset, length);
            offset += length;
        }
        return allocation.slice();
    }

    Retired retire() {
        List<ByteBuffer> slabs = cpuSlabs.detach();
        if (slabs.isEmpty()) return null;
        return new Retired(slabs);
    }

    /** 已分配的 mapped 块总字节数（只增不减的高水位，16 MiB 一块）。 */
    long mappedBytes() { return mappedBytesTotal; }

    /** 已分配的 device-local 块总字节数。 */
    long gpuBytes() { return gpuBytesTotal; }

    int mappedBlockCount() { return mappedBlocks.size(); }

    int gpuBlockCount() { return gpuBlocks.size(); }

    void recycle() {
        frame++;
        // 高水位只增不减是真问题：一次图集上传之类的突发能把某个槽抬到 3 块（48 MiB），
        // 之后就永久占着（真机：16MB(m1) 一次跳到 56MB(m3) 再不回落）。这里按巡检节流归还
        // 闲置尾块，判据见 trim()。回收发生在 prepareSlot 等过栅栏之后，块内的数据已无人读。
        if (frame % TRIM_CHECK_FRAMES == 0) {
            trim(mappedBlocks, true, mappedUsed);
            trim(gpuBlocks, false, gpuUsed);
        }
        mappedUsed = 0;
        gpuUsed = 0;
        for (MappedBlock block : mappedBlocks) block.offset = 0;
        for (GpuBlock block : gpuBlocks) block.offset = 0;
        mappedBlockIndex = mappedBlocks.isEmpty() ? -1 : 0;
        gpuBlockIndex = gpuBlocks.isEmpty() ? -1 : 0;
    }

    /**
     * 从尾部往前归还闲置块，永远保留第 0 块（每帧都要用，反复重建不划算）。
     *
     * <p>两档判据：上一帧根本没轮到的块（下标 ≥ used）闲置 {@code TRIM_SPARE_FRAMES} 帧就还，
     * 只留一块备用吸收抖动——否则一次图集上传的突刺会白占两秒。上过场但近期没再用的块
     * 按 {@code TRIM_IDLE_FRAMES} 兜底，避免反复进出世界时每帧分配/释放 16 MiB。
     */
    private void trim(List<?> blocks, boolean mapped, int used) {
        for (int i = blocks.size() - 1; i >= 1; i--) {
            long lastUsed = mapped ? ((MappedBlock) blocks.get(i)).lastUsedFrame
                    : ((GpuBlock) blocks.get(i)).lastUsedFrame;
            long idle = frame - lastUsed;
            boolean unusedLastFrame = i >= used;
            long limit = unusedLastFrame ? TRIM_SPARE_FRAMES : TRIM_IDLE_FRAMES;
            if (idle <= limit) continue;
            if (mapped) {
                MappedBlock block = (MappedBlock) blocks.remove(i);
                mappedBytesTotal -= block.buffer.size();
                block.mapping.close();
                block.buffer.close();
            } else {
                GpuBlock block = (GpuBlock) blocks.remove(i);
                gpuBytesTotal -= block.buffer.size();
                block.buffer.close();
            }
        }
    }

    void destroy() {
        Retired retired = retire();
        if (retired != null) retired.close();
        for (MappedBlock block : mappedBlocks) block.mapping.close();
        for (MappedBlock block : mappedBlocks) block.buffer.close();
        for (GpuBlock block : gpuBlocks) block.buffer.close();
        mappedBlocks.clear();
        gpuBlocks.clear();
        mappedBytesTotal = 0;
        gpuBytesTotal = 0;
        mappedBlockIndex = gpuBlockIndex = -1;
    }

    /**
     * Hands out CPU allocations from large slabs instead of one native allocation per request.
     *
     * <p>Minecraft asks for a transient CPU buffer per upload, and chunk meshing does that many times in
     * a frame; a malloc/free pair per request is needless work when they all die together at the end of
     * the submit batch. Each slice points into a slab, and the slabs are what the batch releases — see
     * {@link Retired}.
     *
     * <p>A returned buffer has capacity exactly {@code size}, the same native byte order that
     * {@code MemoryUtil.memAlloc} would have given, and an absolute address that honours {@code alignment}.
     * The last part is why slabs come from {@code memAlignedAlloc}: aligning an offset inside a merely
     * malloc'd slab would not align the address the caller is handed.
     *
     * <p>Not thread-safe: one instance belongs to one submit slot, used from the render thread.
     */
    static final class CpuSlabs {
        private static final int SLAB_SIZE = 1024 * 1024;
        private static final long DEFAULT_ALIGNMENT = 256;

        private List<ByteBuffer> slabs = new ArrayList<>();
        private ByteBuffer current;
        private long currentAlignment;
        private long offset;

        ByteBuffer allocate(int size, long alignment) {
            if (size < 0) throw new IllegalArgumentException("size must not be negative");
            long required = alignToPowerOfTwo(Math.max(1L, alignment));
            if (current == null || required > currentAlignment
                    || alignUp(offset, required) + size > current.capacity()) {
                long slabAlignment = Math.max(DEFAULT_ALIGNMENT, required);
                long slabSize = Math.max(SLAB_SIZE, alignUp(size, slabAlignment));
                if (slabAlignment > Integer.MAX_VALUE || slabSize > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("slab allocation exceeds " + Integer.MAX_VALUE);
                }
                current = MemoryUtil.memAlignedAlloc((int) slabAlignment, (int) slabSize);
                currentAlignment = slabAlignment;
                offset = 0;
                slabs.add(current);
            }
            long start = alignUp(offset, required);
            ByteBuffer slice = current.slice((int) start, size);
            offset = start + size;
            return slice;
        }

        /** Hands the slabs over, leaving this allocator empty for the next batch. */
        List<ByteBuffer> detach() {
            List<ByteBuffer> handed = slabs;
            slabs = new ArrayList<>();
            current = null;
            currentAlignment = 0;
            offset = 0;
            return handed;
        }

        private static long alignToPowerOfTwo(long value) {
            long rounded = Long.highestOneBit(value);
            return rounded == value ? value : rounded << 1;
        }

        private static long alignUp(long value, long alignment) {
            long remainder = value % alignment;
            return remainder == 0 ? value : value + (alignment - remainder);
        }
    }

    /**
     * Bytes needed to lay {@code sources} out back to back with every source starting on an
     * {@code alignment} boundary — the same walk {@link #multiUploadGpu} performs when it copies.
     *
     * <p>Kept separate and package-private so a test can pin the number: a naive sum of
     * {@code remaining()} is short by the padding between sources, and being short here means the
     * last {@code memCopy} writes past the mapped slice instead of failing.
     */
    static long layoutSize(List<ByteBuffer> sources, long alignment) {
        long end = 0;
        for (ByteBuffer source : sources) {
            end = Math.addExact(alignUp(end, alignment), source.remaining());
        }
        return end;
    }

    private static long alignUp(long value, long alignment) {
        long remainder = value % alignment;
        return remainder == 0 ? value : Math.addExact(value, alignment - remainder);
    }
}
