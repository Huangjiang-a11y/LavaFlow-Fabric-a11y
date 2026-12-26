package dev.lavaflow.minecraft.vulkan;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 五秒窗口真实帧率的计算：窗口内帧数除以实际经过时间。 */
class LavaFlowFrameStatsTest {
    @Test
    void fpsIsFramesInWindowOverElapsedTime() {
        // 真机 26.3 日志里 5s 195 帧那一行：真实帧率 39.0，旧算法报 p50 对应的 40.0；
        // 加载期 5s 121 帧 p50=22.08ms 时旧算法报 45.3，真实只有 24.2。
        assertEquals(39.0, LavaFlowFrameStats.framesPerSecond(195, 5_000_000_000L), 1e-9);
        assertEquals(24.2, LavaFlowFrameStats.framesPerSecond(121, 5_000_000_000L), 1e-9);
        assertEquals(150.0, LavaFlowFrameStats.framesPerSecond(300, 2_000_000_000L), 1e-9);
    }

    @Test
    void zeroFramesOrNonPositiveElapsedTimeYieldsZero() {
        assertEquals(0.0, LavaFlowFrameStats.framesPerSecond(0, 5_000_000_000L), 0.0);
        assertEquals(0.0, LavaFlowFrameStats.framesPerSecond(10, 0), 0.0);
        assertEquals(0.0, LavaFlowFrameStats.framesPerSecond(10, -5), 0.0);
    }

    @Test
    void passGeometryStatisticsCountVerticesAndSeparateBudgetSplits() {
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时断言会空过");
        long verticesBefore = LavaFlowFrameStats.passVerticesTotal();
        long splitsBefore = LavaFlowFrameStats.passSplitsTotal();
        long geometryBefore = LavaFlowFrameStats.passGeometrySplitsTotal();

        LavaFlowFrameStats.passRecorded("geo unit", 1, 2, 30);
        LavaFlowFrameStats.passRecorded("geo unit", 1, 1, 10);
        assertEquals(40, LavaFlowFrameStats.passVerticesTotal() - verticesBefore,
                "两份通道的顶点数要累加进总账");
        LavaFlowFrameStats.passRecorded("geo unit", 0, 0, -5);
        assertEquals(40, LavaFlowFrameStats.passVerticesTotal() - verticesBefore,
                "负顶点数不能把统计往回扣");

        LavaFlowFrameStats.passSplit();
        assertEquals(1, LavaFlowFrameStats.passSplitsTotal() - splitsBefore);
        assertEquals(0, LavaFlowFrameStats.passGeometrySplitsTotal() - geometryBefore,
                "负面对照：采样转换拆分只进总拆分账，不进几何预算账");
        LavaFlowFrameStats.passSplit();
        LavaFlowFrameStats.passGeometrySplit();
        assertEquals(2, LavaFlowFrameStats.passSplitsTotal() - splitsBefore);
        assertEquals(1, LavaFlowFrameStats.passGeometrySplitsTotal() - geometryBefore,
                "几何预算拆分同时进总拆分账与几何预算账");
    }

    @Test
    void multiDrawEmulationIsSeparateFromIndirectCounters() {
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时断言会空过");
        long mdBefore = LavaFlowFrameStats.multiDrawEmulatedTotal();
        long mdSkipBefore = LavaFlowFrameStats.multiDrawSkippedTotal();
        long indNativeBefore = LavaFlowFrameStats.indirectNativeTotal();
        long indExpBefore = LavaFlowFrameStats.indirectExpandedTotal();
        long indSplitBefore = LavaFlowFrameStats.indirectSplitTotal();
        long indSkipBefore = LavaFlowFrameStats.indirectSkippedTotal();

        LavaFlowFrameStats.multiDrawEmulated(2);
        LavaFlowFrameStats.multiDrawSkipped(1);
        assertEquals(2, LavaFlowFrameStats.multiDrawEmulatedTotal() - mdBefore);
        assertEquals(1, LavaFlowFrameStats.multiDrawSkippedTotal() - mdSkipBefore);
        assertEquals(0, LavaFlowFrameStats.indirectNativeTotal() - indNativeBefore);
        assertEquals(0, LavaFlowFrameStats.indirectExpandedTotal() - indExpBefore);
        assertEquals(0, LavaFlowFrameStats.indirectSplitTotal() - indSplitBefore);
        assertEquals(0, LavaFlowFrameStats.indirectSkippedTotal() - indSkipBefore);

        long mdBefore2 = LavaFlowFrameStats.multiDrawEmulatedTotal();
        long mdSkipBefore2 = LavaFlowFrameStats.multiDrawSkippedTotal();
        LavaFlowFrameStats.indirectExpanded(3);
        LavaFlowFrameStats.indirectSkipped(1);
        assertEquals(3, LavaFlowFrameStats.indirectExpandedTotal() - indExpBefore);
        assertEquals(1, LavaFlowFrameStats.indirectSkippedTotal() - indSkipBefore);
        assertEquals(0, LavaFlowFrameStats.multiDrawEmulatedTotal() - mdBefore2);
        assertEquals(0, LavaFlowFrameStats.multiDrawSkippedTotal() - mdSkipBefore2);
    }
}
