package dev.lavaflow.minecraft.blur;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 门控半分辨率界面模糊的 mixin：
 * <ul>
 *   <li>默认关闭，{@code -Dlavaflow.halfResBlur=true} 手动开启；</li>
 *   <li>开发开关 {@code -Dlavaflow.disable=true}（保留原版后端对比）时也不动原版模糊；</li>
 *   <li>其他模组的 mixin 配置也声明了 {@code PostChain} 或 {@code PostPass} 时放弃注入，
 *       让对方的修改原样生效。</li>
 * </ul>
 * 三个 mixin 不写在 {@code lavaflow-blur.mixins.json} 的 {@code client} 列表里，而是由
 * {@link #getMixins()} 返回：Mixin 在 {@code acceptTargets} 之前就按 JSON 列表构造目标并调用
 * {@code shouldApplyMixin}，JSON 里直接列出的 mixin 等到 {@code acceptTargets} 发现冲突时已经晚了；
 * {@code getMixins()} 在 {@code acceptTargets} 之后的 {@code postInitialise} 才调用，默认关闭或冲突时
 * 返回空列表，才是真正不注入。
 * 另外运行期还有一道链结构检查（见 {@link LavaFlowBlur#vanillaBlurShape}）：即使链被资源包或
 * 不碰这两个类的模组改了形状，也只会退回原版全分辨率路径。
 */
public final class LavaFlowBlurMixinPlugin implements IMixinConfigPlugin {
    private static final List<String> MIXINS = List.of(
            "PostChainBlurMixin",
            "PostPassBlurAccessor",
            "PostPassBlurMixin");

    private boolean enabled;
    private boolean conflictChecked;

    @Override
    public void onLoad(String mixinPackage) {
        if (!LavaFlowBlur.propertyEnabled()) {
            enabled = false;
            LavaFlowBlur.setStatus("关（默认；-Dlavaflow.halfResBlur=true 开启）");
        } else if (Boolean.getBoolean("lavaflow.disable")) {
            enabled = false;
            LavaFlowBlur.setStatus("关（-Dlavaflow.disable=true）");
        } else {
            enabled = true;
            LavaFlowBlur.setStatus("开");
        }
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return enabled;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
        if (!enabled || conflictChecked) return;
        conflictChecked = true;
        String conflict = LavaFlowBlur.conflictWith(otherTargets);
        if (conflict != null) {
            enabled = false;
            LavaFlowBlur.setStatus("关（其他模组已注入 " + conflict + "）");
        }
    }

    @Override public String getRefMapperConfig() { return null; }
    @Override public List<String> getMixins() {
        return enabled ? MIXINS : Collections.emptyList();
    }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
