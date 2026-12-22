package dev.lavaflow.minecraft.blur;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 半分辨率模糊 mixin 的真正取消条件：默认关闭、disable 开关与目标冲突。 */
class LavaFlowBlurMixinPluginTest {
    private String oldHalfRes;
    private String oldDisable;

    @BeforeEach
    void saveProperties() {
        oldHalfRes = System.getProperty(LavaFlowBlur.ENABLE_PROPERTY);
        oldDisable = System.getProperty("lavaflow.disable");
        System.clearProperty(LavaFlowBlur.ENABLE_PROPERTY);
        System.clearProperty("lavaflow.disable");
    }

    @AfterEach
    void restoreProperties() {
        restore(LavaFlowBlur.ENABLE_PROPERTY, oldHalfRes);
        restore("lavaflow.disable", oldDisable);
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    private static LavaFlowBlurMixinPlugin load() {
        LavaFlowBlurMixinPlugin plugin = new LavaFlowBlurMixinPlugin();
        plugin.onLoad("dev.lavaflow.minecraft.mixin");
        return plugin;
    }

    @Test
    void defaultOffReturnsNoMixinsAndDoesNotApply() {
        LavaFlowBlurMixinPlugin plugin = load();
        assertTrue(plugin.getMixins().isEmpty(), "default off must not load any blur mixin");
        assertFalse(plugin.shouldApplyMixin("net.minecraft.client.renderer.PostChain",
                "dev.lavaflow.minecraft.mixin.PostChainBlurMixin"));
        assertEquals("关（默认；-Dlavaflow.halfResBlur=true 开启）", LavaFlowBlur.status());
    }

    @Test
    void disablePropertyAlsoReturnsNoMixins() {
        System.setProperty(LavaFlowBlur.ENABLE_PROPERTY, "true");
        System.setProperty("lavaflow.disable", "true");
        LavaFlowBlurMixinPlugin plugin = load();
        assertTrue(plugin.getMixins().isEmpty());
        assertFalse(plugin.shouldApplyMixin("net.minecraft.client.renderer.PostChain",
                "dev.lavaflow.minecraft.mixin.PostPassBlurMixin"));
    }

    @Test
    void enabledWithoutConflictReturnsAllThreeMixins() {
        System.setProperty(LavaFlowBlur.ENABLE_PROPERTY, "true");
        LavaFlowBlurMixinPlugin plugin = load();
        plugin.acceptTargets(Set.of(), Set.of("net.minecraft.client.renderer.GameRenderer"));
        assertEquals(List.of("PostChainBlurMixin", "PostPassBlurAccessor", "PostPassBlurMixin"),
                plugin.getMixins());
        assertTrue(plugin.shouldApplyMixin("net.minecraft.client.renderer.PostChain",
                "dev.lavaflow.minecraft.mixin.PostChainBlurMixin"));
        assertEquals("开", LavaFlowBlur.status());
    }

    @Test
    void conflictWithPostChainCancelsMixinsWhenEnabled() {
        System.setProperty(LavaFlowBlur.ENABLE_PROPERTY, "true");
        LavaFlowBlurMixinPlugin plugin = load();
        plugin.acceptTargets(Set.of(),
                Set.of("net.minecraft.client.renderer.PostChain"));
        assertTrue(plugin.getMixins().isEmpty(), "conflict must cancel mixins before postInitialise");
        assertFalse(plugin.shouldApplyMixin("net.minecraft.client.renderer.PostChain",
                "dev.lavaflow.minecraft.mixin.PostChainBlurMixin"));
        assertEquals("关（其他模组已注入 net.minecraft.client.renderer.PostChain）", LavaFlowBlur.status());
    }

    @Test
    void conflictWithNestedPostPassCancelsMixinsWhenEnabled() {
        System.setProperty(LavaFlowBlur.ENABLE_PROPERTY, "true");
        LavaFlowBlurMixinPlugin plugin = load();
        plugin.acceptTargets(Set.of(),
                Set.of("net/minecraft/client/renderer/PostPass$TargetInput"));
        assertTrue(plugin.getMixins().isEmpty());
        assertEquals("关（其他模组已注入 net.minecraft.client.renderer.PostPass）", LavaFlowBlur.status());
    }
}
