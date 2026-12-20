package dev.lavaflow.minecraft.vulkan;

/**
 * 同步策略。
 *
 * <p>默认：拷贝之后用<b>官方式全局屏障</b>。开关：
 *
 * <pre>
 *   -Dlavaflow.narrowBarrier=true    回到旧写法：按目标用途位推出来的窄屏障（仅作对照/测性能）
 *   -Dlavaflow.serializeSubmit=true  提交后立刻等这一次跑完（在飞提交压到 1）
 * </pre>
 *
 * <p>结论（真机 A/B，2026-10-28）：同一份包上只改这一处——之前几局用窄屏障，半透明表面存在稳定的
 * 几何扭曲（个别三角形被拉得长到离谱）；这一局只把拷贝后的屏障换成官方式的全局屏障，画面就干净了。
 * 其余全部保持默认（绑定去重全开、UBO 走动态偏移、在飞提交照旧）。所以问题就出在这个屏障上。
 *
 * <p>官方写法（同一个 jar 里 {@code com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder}，
 * 与 LavaFlow 实现同一套 renderpearl 接口）是：{@code writeToBuffer} 与 {@code copyToBuffer} 结尾
 * 都调 {@code memoryBarrier()}，发一条<em>全局</em> {@code VkMemoryBarrier2}，两侧同为
 * {@code VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT}（65536）+ {@code MEMORY_READ|MEMORY_WRITE}（98304，
 * 数值取自其字节码常量池），走 {@code vkCmdPipelineBarrier2KHR}。LavaFlow 原来的窄屏障
 * （{@code TRANSFER/TRANSFER_WRITE} → 按用途位推出的 {@code VERTEX_INPUT}/顶点·索引读，且限定在
 * 那一段字节）从语义上看是对的，但那是"推出来的正确"：只要有一条用法没被推全，那一处就会漏同步，
 * 而漏掉的后果不是崩溃、是读到还没写完的缓冲——画面上就是乱连的三角形，任何读自己记账的诊断都看不见。
 * 官方的写法不依赖任何推断，这也是这一版把它定为默认的原因。
 *
 * <p>{@code serializeSubmit} 保留但默认关闭：它压的是"跨提交"的在飞数（官方那边提交后会
 * {@code awaitSubmitCompletion(currentSubmitIndex - 2)}，LavaFlow 是 3 个槽各一条 fence）。屏障定为
 * 全局之后，这一条在本机上已不是必需；留着重在需要时把排序压到最强。
 */
final class LavaFlowSync {
    /** 走旧写法：按用途位推出的窄屏障。默认 false，即使用官方那种全局屏障。 */
    static final boolean NARROW_BARRIER = Boolean.getBoolean("lavaflow.narrowBarrier");
    /**
     * 是否在每笔拷贝后立即发一条全局屏障（eager，官方写法）。默认关闭：拷贝屏障攒到下一个
     * 落账点合并发（deferred）。与 26.4 同源。
     */
    static final boolean COPY_BARRIER_EAGER =
            "true".equals(System.getProperty("lavaflow.copyBarrierEager", "false"));
    /** 提交后立刻等这一次完成，把在飞提交压到 1（最强排序，代价是不再并行）。 */
    static final boolean SERIALIZE_SUBMIT = Boolean.getBoolean("lavaflow.serializeSubmit");
    /**
     * 拷贝前补一条 WAR 屏障：区块重建会把新数据写进上一帧（或本帧更早）的绘制还在读的区域。
     *
     * <p>同一队列只保证按序提交，执行可以重叠；缺这一条时，还在跑的旧 draw 会读到被踩掉一半的
     * 新数据，真机表现是个别三角形被拉得极远，而且只在移动、区块重建时出现（静止时没有新分配、
     * 也就没有区域重用）。每帧每块缓冲一次就够：之后同帧的拷贝都排在它后面。
     */
    static final boolean COPY_WAR_BARRIER =
            !"false".equals(System.getProperty("lavaflow.copyWarBarrier", "true"));

    /**
     * 默认开；{@code -Dlavaflow.directWrites=false} 关闭。前端交上来的小段数据（uniform、
     * 间接参数这类 {@code USAGE_MAP_WRITE} 的缓冲）直接写进它的常驻映射，不再走
     * staging → vkCmdCopyBuffer → 屏障那条路。
     *
     * <p>省掉的是每帧 4~5 笔设备拷贝和随之而来的 5~6 条全局内存屏障。真机上每条全局屏障都
     * 要把 tile 状态刷一遍，代码里自己记过对照：3.2 条 ≈ 1.45ms。A/B 时开与不开各跑一次，
     * 比 {@code [lavaflow:sync]} 里的 copy= 与 mem= 两栏和帧率；画面若出现半透明表面的几何
     * 扭曲，说明某块缓冲还在被读时被写了，用 {@code -Dlavaflow.directWrites=false} 退回默认。
     * 只对 {@code USAGE_MAP_WRITE} 的缓冲生效 —— 那是前端明确声明过"我会自己往这块内存里写"
     * 的类型，Minecraft 自己负责保证不会写到还在飞的区域。
     *
     * <p>Minecraft 的 uniform 缓冲（GlobalSettingsUniform / ProjectionMatrixBuffer，
     * usage 为 {@code UNIFORM | COPY_DST}）并不带 {@code USAGE_MAP_WRITE}，却每帧走 writeToBuffer
     * 重写，原来那个条件对它们永远不成立。现在默认在统一内存设备上把纯 uniform 用途的缓冲
     * （只带 USAGE_UNIFORM 和拷贝位，不含顶点/索引/间接等复合用途位）分配到
     * HOST_VISIBLE | HOST_COHERENT 常驻映射，让 writeToBuffer 直接写进去；非 UMA 设备仍留
     * device-local。它们不像官方示例那样每帧轮换缓冲，而是每帧改同一块，所以直写前加了保护：
     * 只要还有在飞提交，或本帧已有命令碰过这块缓冲，就回落 staging 拷贝 + WAR 屏障。
     * 若出现问题仍可用 {@code -Dlavaflow.directWrites=false} 整体关掉。
     */
    static final boolean DIRECT_WRITES =
            !"false".equals(System.getProperty("lavaflow.directWrites", "true"));

    private LavaFlowSync() {}

    static void logConfiguration() {
        LavaFlowLog.info("config", "sync copyBarrier=" + (NARROW_BARRIER ? "narrow(legacy)" : "global(" + (COPY_BARRIER_EAGER ? "eager" : "deferred") + ")")
                + " warBarrier=" + COPY_WAR_BARRIER
                + " serializeSubmit=" + SERIALIZE_SUBMIT
                + " directWrites=" + DIRECT_WRITES);
    }
}
