package dev.lavaflow.minecraft.vulkan;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.StreamHandler;

/**
 * 日志的唯一出口。
 *
 * <p>之前每个类各自 {@code System.getLogger("LavaFlow")} 加自己发明的格式，同一条链路上的信息
 * 一半带 {@code [LavaFlow pass-seq]}、一半什么都没有，还都按帧刷：一次启动三十秒就写出十万行，
 * 真正有用的那几行（启动配置、每五秒的汇总、警告）被埋在中间。
 *
 * <p>这里定死三件事：
 *
 * <ul>
 *   <li><b>格式</b>：{@code [lavaflow:<area>] 正文}。area 是固定的几个：{@code config / device /
 *       frame / pass / gpu / draw / sync / mem / depth / upload / error}。
 *   <li><b>节奏</b>：{@link #info} 只用于每五秒一次的汇总；逐帧的东西一律走
 *       {@link #throttled}（同一 key 最快多少毫秒一条）或聚合后进汇总；
 *       {@link #once} 一次启动只出一条。
 *   <li><b>开关</b>：{@code -Dlavaflow.logVerbose=true} 才放 {@link #debug}；
 *       {@code -Dlavaflow.logPassRaw=true} 才放逐通道的原始行（默认只有聚合）。
 * </ul>
 */
public final class LavaFlowLog {
    /** 放行 {@link #debug}：开发时看细节用，正常启动不开。 */
    static final boolean VERBOSE = Boolean.getBoolean("lavaflow.logVerbose");
    /** 放行逐通道原始行（默认只在五秒汇总里给聚合结果）。 */
    static final boolean PASS_RAW = Boolean.getBoolean("lavaflow.logPassRaw");
    /**
     * 三个独立的调试报告开关，互不牵连：
     * <ul>
     *   <li>{@code -Dlavaflow.debugBinds=true}：每条管线首次绑定打一行 [LavaFlow bind]（声明与实际子通道/颜色数对比）；</li>
     *   <li>{@code -Dlavaflow.mergeCandidates=true}：报通道合并候选对 [lavaflow:merge-candidate]；</li>
     *   <li>{@code -Dlavaflow.logPack=true}：multiDraw 打包第一次生效时打一行 [lavaflow:pack]。</li>
     * </ul>
     * 都默认关；真故障行（通道泄漏、结束通道失败、sync2 回退）不走这些开关。
     */
    static final boolean DEBUG_BINDS = Boolean.getBoolean("lavaflow.debugBinds");
    // 启动器会把多行 JVM 参数里的换行拼进同一个 -D 的值（真机 16:48：attachmentGeneral 的值末尾
    // 拖着 "\n-Dlavaflow.mergeCandidates=true"），Boolean.getBoolean 只认整值 "true" 就静默失效。
    // 这里按"值里出现 true"判：跟 passMergeLabels 解析里那段防换行的处理同义。
    static final boolean MERGE_CANDIDATES = flag("lavaflow.mergeCandidates");

    /** 合并诊断去重：同一行原因只打一次。-Dlavaflow.mergeCandidates=true 时才有输出。 */
    private static final java.util.Set<String> MERGE_REPORTED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public static void mergeOnce(String message) {
        if (!MERGE_CANDIDATES) return;
        if (MERGE_REPORTED.size() >= 256) return;
        if (!MERGE_REPORTED.add(message)) return;
        System.err.println(message);
    }

    private static boolean flag(String key) {
        String v = System.getProperty(key);
        return v != null && v.toLowerCase(java.util.Locale.ROOT).contains("true");
    }
    static final boolean LOG_PACK = Boolean.getBoolean("lavaflow.logPack");
    /**
     * {@code -Dlavaflow.debugSubpasses=true}：多子通道通道结束时，打出"每个子通道里有哪几条管线、
     * 各画了几笔"。用它分辨"前端根本没画某个子通道"和"画了但结果不对"——OIT 的水发黑就是
     * 卡在这两种可能之间，日志里看不出区别。
     */
    static final boolean DEBUG_SUBPASSES = Boolean.getBoolean("lavaflow.debugSubpasses");

    /**
     * 日志语言：中文或英文，缺省英文。
     *
     * <p>取值顺序：{@code -Dlavaflow.lang=zh|zh_cn|en} 优先，其次 {@code user.language}，
     * 两者都没有就是英文。英文是缺省值，因为日志会被贴进 issue，看的人不一定懂中文。
     */
    private static final boolean CHINESE = detectChinese();

    /**
     * 日志语言判定。
     *
     * <p>主依据是启动器传进来的 JVM 参数 {@code -Duser.language=zh -Duser.country=CN}
     * （Fold Craft Launcher 之类的启动器会自动带上），所以玩家什么都不用配：系统是中文环境
     * 就是中文日志。{@code -Dlavaflow.lang=zh|en} 只是显式覆盖，用来在中文系统上跑英文日志
     * （贴 issue 时用）。两者都没有时——比如桌面 CI——用英文。
     */
    private static boolean detectChinese() {
        String forced = System.getProperty("lavaflow.lang", "").trim().toLowerCase(java.util.Locale.ROOT);
        if (!forced.isEmpty()) {
            return forced.startsWith("zh") || forced.equals("chinese") || forced.equals("cn");
        }
        String language = System.getProperty("user.language", "").trim().toLowerCase(java.util.Locale.ROOT);
        if (language.isEmpty()) {
            // user.language 缺失时看 Locale.getDefault()，某些启动器只改 Locale 不设属性。
            language = java.util.Locale.getDefault().getLanguage().toLowerCase(java.util.Locale.ROOT);
        }
        return language.startsWith("zh");
    }

    /** 语言判定结果只打一次：出问题时先确认它到底走的中文还是英文。 */
    private static void reportLanguage() {
        String forced = System.getProperty("lavaflow.lang", "");
        LOGGER.log(System.Logger.Level.INFO, "[lavaflow:log] language=" + (CHINESE ? "zh" : "en")
                + " (user.language=" + System.getProperty("user.language", "-")
                + ", user.country=" + System.getProperty("user.country", "-")
                + (forced.isEmpty() ? "" : ", lavaflow.lang=" + forced) + ")");
    }

    /** 双语文案：中文环境取前者，否则取后者（英文）。 */
    public static String t(String zh, String en) {
        return CHINESE ? zh : en;
    }

    private static final System.Logger LOGGER = System.getLogger("LavaFlow");

    static {
        installLineFormatter();
        reportLanguage();
    }
    private static final Map<String, Long> LAST_AT = new HashMap<>();
    private static final Map<String, Boolean> SEEN = new HashMap<>();

    private LavaFlowLog() {}


    /** 汇总类信息：只在每五秒的块里用。 */
    public static void info(String area, String message) {
        LOGGER.log(System.Logger.Level.INFO, tag(area) + message);
    }

    /** 真出问题才用：布局不符、校验层报错、退路被触发。 */
    public static void warn(String area, String message) {
        LOGGER.log(System.Logger.Level.WARNING, tag(area) + message);
    }

    /** 细节诊断：{@code -Dlavaflow.logVerbose=true} 才出。 */
    public static void debug(String area, String message) {
        if (!VERBOSE) return;
        LOGGER.log(System.Logger.Level.INFO, tag(area) + message);
    }

    /** 一次启动只出一条（版本、能力、配置）。 */
    public static void once(String area, String message) {
        if (SEEN.putIfAbsent(area + '\u0000' + message, Boolean.TRUE) != null) return;
        LOGGER.log(System.Logger.Level.INFO, tag(area) + message);
    }

    /**
     * 逐帧类的东西走这里：同一个 key 距上一条不足 {@code minMillis} 就丢掉。
     *
     * <p>热路径上的异常（帧时间超阈值、通道被拆）用它，既能第一时间看到，又不会一秒钟刷几百行。
     */
    public static void throttled(String area, String key, long minMillis, String message) {
        long now = System.nanoTime();
        long last = LAST_AT.getOrDefault(key, 0L);
        if (last != 0 && now - last < minMillis * 1_000_000L) return;
        LAST_AT.put(key, now);
        LOGGER.log(System.Logger.Level.INFO, tag(area) + message);
    }

    /** 一个汇总块：每行自带 [lavaflow:*] 标签，整体写成一条记录，省掉行行重复的日志前缀。 */
    public static void block(java.util.List<String> lines) {
        if (lines.isEmpty()) return;
        LOGGER.log(System.Logger.Level.INFO, String.join("\n", lines));
    }

    /**
     * 启动时一行说清哪些开关开着。以前是各模块自己打一行 {@code ... policy: ...}，散在不同位置，
     * 还都不说自己默认值是什么。现在只列非默认的，全默认就明说"全默认"。
     */
    public static void configSummary() {
        String[][] flags = {
            {"frameStats", "lavaflow.frameStats", "帧统计(5秒汇总)"},
            {"passGpuTiming", "lavaflow.passGpuTiming", "通道GPU计时"},
            {"logPassRaw", "lavaflow.logPassRaw", "逐通道原始行"},
            {"logVerbose", "lavaflow.logVerbose", "细节诊断"},
            {"depthDebug", "lavaflow.depthDebug", "深度清屏诊断"},
            {"validation", "lavaflow.validation", "校验层"},
            {"watchUploads", "lavaflow.watchUploads", "上传自检"},
            {"narrowBarrier", "lavaflow.narrowBarrier", "旧式窄屏障"},
            {"serializeSubmit", "lavaflow.serializeSubmit", "串行提交"},
            {"skipRepeatDepthClear", "lavaflow.skipRepeatDepthClear", "跳过重复深度清屏"},
            {"noTransitionBatch", "lavaflow.noTransitionBatch", "关闭转换合批"},
            {"mergeCandidates", "lavaflow.mergeCandidates", "通道合并诊断"},
            {"mergeCandidates", "lavaflow.mergeCandidates", "通道合并候选/原因"},
            {"minimalExtensions", "lavaflow.minimalExtensions", "最少扩展(仅当前版本核心)"},
        };
        StringBuilder line = new StringBuilder("[lavaflow:config] ");
        int on = 0;
        for (String[] flag : flags) {
            if (!Boolean.getBoolean(flag[1])) continue;
            if (on++ == 0) line.append("开着的开关: ");
            else line.append(", ");
            line.append(flag[2]).append('(').append(flag[0]).append(')');
        }
        if (on == 0) line.append("全部默认（诊断关闭，只打五秒汇总与警告）");
        // 诊断表上界不是开关，但改了它会让报告内容变样，所以照样在启动时说一声。
        String tableLimit = System.getProperty("lavaflow.statsTableLimit");
        if (tableLimit != null) {
            line.append("；诊断表上界(statsTableLimit)=").append(tableLimit.trim())
                    .append(" 条，满表丢一半、留最大的那半");
        }
        // 合并白名单和诊断表上界一样：不是布尔开关，但会改变行为，照实打出来（含已还原的空格）。
        String mergeLabels = System.getProperty("lavaflow.passMergeLabels");
        if (mergeLabels == null) {
            line.append("；合并白名单(passMergeLabels)=默认(Post pass minecraft:blur/5)");
        } else if (mergeLabels.isBlank()) {
            line.append("；合并白名单(passMergeLabels)=空（不合并）");
        } else {
            line.append("；合并白名单(passMergeLabels)=")
                    .append(mergeLabels.trim().replace('_', ' ').replace('+', ' '));
        }
        String forcedVulkanVersion = System.getProperty("lavaflow.forceVulkanVersion");
        if (forcedVulkanVersion != null && !forcedVulkanVersion.isBlank()) {
            line.append("；强制 Vulkan 版本(forceVulkanVersion)=").append(forcedVulkanVersion.trim());
        }
        String maxPassVertices = System.getProperty("lavaflow.maxPassVertices");
        if (maxPassVertices != null && !maxPassVertices.isBlank()) {
            line.append("；单通道顶点预算(maxPassVertices)=").append(maxPassVertices.trim());
        }
        line.append("；半分辨率界面模糊(halfResBlur)=")
                .append(dev.lavaflow.minecraft.blur.LavaFlowBlur.status());
        LOGGER.log(System.Logger.Level.INFO, line.toString());
    }

    /**
     * 把 LavaFlow 这只 logger 的输出从 JUL 默认的两行格式改成单行：
     * {@code [13:04:51] [lavaflow:bind] ...}。
     *
     * <p>默认的 SimpleFormatter 每条都占两行，第一行是完整时间加类名再加方法名——对于
     * {@code LavaFlowRenderPass.reportPassShape} 这种名字，前缀比消息本身还长，一份两分钟的
     * 日志里近一半字节是重复的前缀。这里只给 {@code LavaFlow} 这一只 logger 装 handler 并
     * 摘掉父 handler，其它 MC/Fabric 日志的格式不受影响；若别人已经接管了这只 logger（已有
     * handler），就尊重它、不重复安装。
     */
    private static void installLineFormatter() {
        Logger jul = Logger.getLogger("LavaFlow");
        if (jul.getHandlers().length > 0) return;
        Handler handler = new StreamHandler(System.out, new LineFormatter());
        handler.setLevel(Level.ALL);
        jul.addHandler(handler);
        jul.setLevel(Level.ALL);
        jul.setUseParentHandlers(false);
    }

    /** 单行输出；消息本身已带 {@code [lavaflow:area]} 标签，块消息的多行保持原样。 */
    private static final class LineFormatter extends java.util.logging.Formatter {
        private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

        @Override public String format(LogRecord record) {
            LocalTime time = LocalTime.ofInstant(Instant.ofEpochMilli(record.getMillis()), ZoneId.systemDefault());
            return "[" + TIME.format(time) + "] " + formatMessage(record) + System.lineSeparator();
        }
    }

    private static String tag(String area) { return "[lavaflow:" + area + "] "; }
}
