package dev.lavaflow.minecraft.blur;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 界面模糊半分辨率开关、尺寸与链形状判断的纯逻辑测试。 */
class LavaFlowBlurTest {
    private static final String MAIN = "minecraft:main";
    private static final String SWAP = "minecraft:swap";

    private static String[] names() {
        String[] result = new String[LavaFlowBlur.PASSES];
        for (int i = 0; i < result.length; i++) result[i] = LavaFlowBlur.CHAIN_ID + "/" + i;
        return result;
    }

    private static String[] inputs() {
        String[] result = new String[LavaFlowBlur.PASSES];
        for (int i = 0; i < result.length; i++) result[i] = (i % 2 == 0) ? MAIN : SWAP;
        return result;
    }

    private static String[] outputs() {
        String[] result = new String[LavaFlowBlur.PASSES];
        for (int i = 0; i < result.length; i++) result[i] = (i % 2 == 0) ? SWAP : MAIN;
        return result;
    }

    @Test
    void switchDefaultsToOffAndAcceptsExplicitOnSpellings() {
        assertFalse(LavaFlowBlur.parseEnabled(null));
        assertFalse(LavaFlowBlur.parseEnabled(""));
        assertFalse(LavaFlowBlur.parseEnabled("false"));
        assertFalse(LavaFlowBlur.parseEnabled(" FALSE "));
        assertFalse(LavaFlowBlur.parseEnabled("0"));
        assertFalse(LavaFlowBlur.parseEnabled("off"));
        assertFalse(LavaFlowBlur.parseEnabled("No"));
        assertTrue(LavaFlowBlur.parseEnabled("true"));
        assertTrue(LavaFlowBlur.parseEnabled(" TRUE "));
        assertTrue(LavaFlowBlur.parseEnabled("1"));
        assertTrue(LavaFlowBlur.parseEnabled("on"));
        assertTrue(LavaFlowBlur.parseEnabled("Yes"));
    }

    @Test
    void halfRoundsDownAndNeverGoesBelowOne() {
        assertEquals(960, LavaFlowBlur.half(1920));
        assertEquals(540, LavaFlowBlur.half(1081));
        assertEquals(1, LavaFlowBlur.half(1));
        assertEquals(1, LavaFlowBlur.half(0));
    }

    @Test
    void tinyFramesAreLeftAlone() {
        assertFalse(LavaFlowBlur.usableSize(LavaFlowBlur.MIN_DIMENSION - 1, 100));
        assertFalse(LavaFlowBlur.usableSize(100, LavaFlowBlur.MIN_DIMENSION - 1));
        assertFalse(LavaFlowBlur.usableSize(0, 0));
        assertTrue(LavaFlowBlur.usableSize(LavaFlowBlur.MIN_DIMENSION, LavaFlowBlur.MIN_DIMENSION));
        assertTrue(LavaFlowBlur.usableSize(1920, 1080));
    }

    @Test
    void onlyHalfResInputPassesGetInSizeCompensation() {
        assertFalse(LavaFlowBlur.scaleInSize(0), "pass 0 reads the full-resolution main target");
        for (int i = 1; i < LavaFlowBlur.PASSES; i++) {
            assertTrue(LavaFlowBlur.scaleInSize(i), "pass " + i + " reads a half-resolution target");
        }
    }

    @Test
    void vanillaSixPassShapeIsAccepted() {
        assertTrue(LavaFlowBlur.vanillaBlurShape(LavaFlowBlur.PASSES, names(), inputs(), outputs(),
                SWAP, new String[]{MAIN}));
    }

    @Test
    void shapeWithDifferentPassCountIsRejected() {
        assertFalse(LavaFlowBlur.vanillaBlurShape(5, new String[]{"minecraft:blur/0", "minecraft:blur/1",
                "minecraft:blur/2", "minecraft:blur/3", "minecraft:blur/4"}, inputs(), outputs(), SWAP,
                new String[]{MAIN}));
        assertFalse(LavaFlowBlur.vanillaBlurShape(0, new String[0], new String[0], new String[0],
                SWAP, new String[]{MAIN}));
    }

    @Test
    void shapeWithRenamedOrReorderedPassIsRejected() {
        String[] renamed = names();
        renamed[2] = LavaFlowBlur.CHAIN_ID + "/x";
        assertFalse(LavaFlowBlur.vanillaBlurShape(LavaFlowBlur.PASSES, renamed, inputs(), outputs(),
                SWAP, new String[]{MAIN}));

        String[] reorderedInputs = inputs();
        String[] reorderedOutputs = outputs();
        reorderedInputs[1] = MAIN;
        reorderedOutputs[1] = SWAP;
        assertFalse(LavaFlowBlur.vanillaBlurShape(LavaFlowBlur.PASSES, names(), reorderedInputs,
                reorderedOutputs, SWAP, new String[]{MAIN}));
    }

    @Test
    void shapeWithAnotherInternalOrExternalTargetIsRejected() {
        // 内部目标带固定宽高、persistent 或不是唯一一个时，调用方传 null。
        assertFalse(LavaFlowBlur.vanillaBlurShape(LavaFlowBlur.PASSES, names(), inputs(), outputs(),
                null, new String[]{MAIN}));
        // 外部目标多一个、少一个或不是 main。
        assertFalse(LavaFlowBlur.vanillaBlurShape(LavaFlowBlur.PASSES, names(), inputs(), outputs(),
                SWAP, new String[]{MAIN, "minecraft:other"}));
        assertFalse(LavaFlowBlur.vanillaBlurShape(LavaFlowBlur.PASSES, names(), inputs(), outputs(),
                SWAP, new String[0]));
        assertFalse(LavaFlowBlur.vanillaBlurShape(LavaFlowBlur.PASSES, names(), inputs(), outputs(),
                SWAP, new String[]{"minecraft:other"}));
        // 内部目标不能就是 main。
        assertFalse(LavaFlowBlur.vanillaBlurShape(LavaFlowBlur.PASSES, names(), inputs(), outputs(),
                MAIN, new String[]{MAIN}));
    }

    @Test
    void mismatchedArrayLengthsAreRejected() {
        assertFalse(LavaFlowBlur.vanillaBlurShape(LavaFlowBlur.PASSES, new String[5], inputs(), outputs(),
                SWAP, new String[]{MAIN}));
        assertFalse(LavaFlowBlur.vanillaBlurShape(LavaFlowBlur.PASSES, null, inputs(), outputs(),
                SWAP, new String[]{MAIN}));
        assertFalse(LavaFlowBlur.vanillaBlurShape(LavaFlowBlur.PASSES, names(), null, outputs(),
                SWAP, new String[]{MAIN}));
    }

    @Test
    void conflictDetectsOtherModsTargetingOurClasses() {
        assertNull(LavaFlowBlur.conflictWith(null));
        assertNull(LavaFlowBlur.conflictWith(List.of()));
        assertNull(LavaFlowBlur.conflictWith(List.of("net.minecraft.client.renderer.GameRenderer",
                "com.example.UnrelatedMixin")));
        assertEquals("net.minecraft.client.renderer.PostChain",
                LavaFlowBlur.conflictWith(List.of("net.minecraft.client.renderer.GameRenderer",
                        "net.minecraft.client.renderer.PostChain")));
        assertEquals("net.minecraft.client.renderer.PostPass",
                LavaFlowBlur.conflictWith(List.of("net/minecraft/client/renderer/PostPass")));
        assertEquals("net.minecraft.client.renderer.PostPass",
                LavaFlowBlur.conflictWith(List.of("net.minecraft.client.renderer.PostPass$TargetInput")),
                "nested classes of PostPass are part of the same chain machinery");
        assertNull(LavaFlowBlur.conflictWith(List.of(
                "net.minecraft.client.renderer.PostChainConfig")),
                "PostChainConfig is a different class and does not inject into the chain runner");
    }

    @Test
    void shapeFallbackIsOnlyNotedOnce() {
        assertTrue(LavaFlowBlur.noteShapeFallback());
        assertFalse(LavaFlowBlur.noteShapeFallback());
    }
}
