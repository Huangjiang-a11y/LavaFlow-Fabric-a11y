package dev.lavaflow.minecraft.blur;

import java.util.Collection;

/**
 * 界面模糊（{@code minecraft:blur} 后处理链）半分辨率执行的判断与状态。
 *
 * <p>纯逻辑放在这里、不引用任何 Minecraft 类：mixin 配置插件在游戏类加载前就要能调用它，
 * 单元测试也直接测这些规则。真正改写帧图的是 {@code PostChainBlurMixin}。
 *
 * <p>原版 {@code assets/minecraft/post_effect/blur.json} 是 6 通道、H/V 交替 3 轮、
 * 在外部目标 {@code minecraft:main} 与唯一内部目标 {@code swap} 之间来回写。把内部两处
 * 写入点都换成 1/2 尺寸的临时目标、只有最后一轮写回 {@code minecraft:main} 的全尺寸目标，
 * 中间 5 份通道的像素量降到 1/4，最后一份全尺寸通道仍做盒式模糊并顺带升采样。
 */
public final class LavaFlowBlur {
    /** 手动关闭开关：{@code -Dlavaflow.halfResBlur=false}（缺省开启）。 */
    public static final String ENABLE_PROPERTY = "lavaflow.halfResBlur";
    public static final String CHAIN_ID = "minecraft:blur";
    public static final String MAIN_TARGET = "minecraft:main";
    /** 原版 blur.json 的通道数。资源包/模组改了这个形状就不碰，按原分辨率走原版路径。 */
    public static final int PASSES = 6;
    /** 低于这个边长就按原分辨率走，半分辨率在极小窗口上没有意义还可能碰到 0 尺寸目标。 */
    public static final int MIN_DIMENSION = 32;

    /** 本模组注入的类；其他 mixin 配置也盯着这些类时由插件放弃注入，交给对方。 */
    private static final String[] MIXIN_TARGETS = {
            "net.minecraft.client.renderer.PostChain",
            "net.minecraft.client.renderer.PostPass",
    };

    private static volatile String status = "未加载";
    private static volatile boolean shapeFallbackNoted;

    private LavaFlowBlur() {}

    /** 解析开关值：缺省或未写 false/0/off/no 时为开。 */
    public static boolean parseEnabled(String raw) {
        if (raw == null) return true;
        String value = raw.trim();
        return !(value.equalsIgnoreCase("false") || value.equals("0")
                || value.equalsIgnoreCase("off") || value.equalsIgnoreCase("no"));
    }

    public static boolean propertyEnabled() {
        return parseEnabled(System.getProperty(ENABLE_PROPERTY));
    }

    /** 半分辨率边长：向下取整，至少 1（调用方已用 {@link #usableSize} 挡掉过小窗口）。 */
    public static int half(int size) {
        int half = size / 2;
        return half < 1 ? 1 : half;
    }

    public static boolean usableSize(int width, int height) {
        return width >= MIN_DIMENSION && height >= MIN_DIMENSION;
    }

    /**
     * 该通道是否要报告 2 倍 InSize 来抵消半分辨率造成的模糊半径加倍。
     * 第 0 份读外部全尺寸 main，不需要；第 1~5 份读半尺寸目标（swap 或被路由到半尺寸的 main），
     * 盒式模糊的 texel 步长按 InSize 算，报回全尺寸后半径与原版一致。
     */
    public static boolean scaleInSize(int passIndex) {
        return passIndex != 0;
    }

    /**
     * 判断加载到的链是否就是原版 6 通道 blur：通道名 {@code minecraft:blur/0..5}，
     * 每份恰好一个名为 {@code In}、双线性、非深度的目标输入；偶数份读 main 写 swap，
     * 奇数份读 swap 写 main；唯一内部目标为默认尺寸且非持久，唯一外部目标为 main。
     *
     * @param internalTarget 唯一的内部目标 id；若内部目标个数不是 1、带固定宽高或 persistent，传 null
     * @param externalTargets 外部目标 id 数组
     */
    public static boolean vanillaBlurShape(int passCount, String[] names, String[] inputs, String[] outputs,
                                           String internalTarget, String[] externalTargets) {
        if (passCount != PASSES || names == null || inputs == null || outputs == null
                || names.length != PASSES || inputs.length != PASSES || outputs.length != PASSES) {
            return false;
        }
        if (internalTarget == null || MAIN_TARGET.equals(internalTarget)) return false;
        if (externalTargets == null || externalTargets.length != 1
                || !MAIN_TARGET.equals(externalTargets[0])) {
            return false;
        }
        for (int i = 0; i < PASSES; i++) {
            if (!(CHAIN_ID + "/" + i).equals(names[i])) return false;
            String expectedInput = (i % 2 == 0) ? MAIN_TARGET : internalTarget;
            String expectedOutput = (i % 2 == 0) ? internalTarget : MAIN_TARGET;
            if (!expectedInput.equals(inputs[i]) || !expectedOutput.equals(outputs[i])) return false;
        }
        return true;
    }

    /**
     * 其他 mixin 配置声明的目标类里，有没有我们即将注入的 {@code PostChain} / {@code PostPass}。
     * 有就返回命中的类名，让插件放弃注入；只按类判断，宁可少优化也不和别人的注入抢同一个方法。
     */
    public static String conflictWith(Collection<String> otherTargets) {
        if (otherTargets == null) return null;
        for (String target : otherTargets) {
            if (target == null) continue;
            String normalized = target.replace('/', '.');
            for (String mine : MIXIN_TARGETS) {
                // 连同嵌套类：改 PostPass$Input/TargetInput 之类的注入也可能改变链的读法。
                if (mine.equals(normalized) || normalized.startsWith(mine + "$")) return mine;
            }
        }
        return null;
    }

    /** 首次发现链结构非原版时返回 true，供调用方只记一次日志。 */
    public static boolean noteShapeFallback() {
        if (shapeFallbackNoted) return false;
        shapeFallbackNoted = true;
        return true;
    }

    public static void setStatus(String value) {
        status = value;
    }

    public static String status() {
        return status;
    }
}
