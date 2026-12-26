package dev.lavaflow.minecraft.vulkan;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.lwjgl.vulkan.VK10.VK_MAKE_VERSION;

/**
 * Positive and negative controls for the Vulkan 1.0 capability gates. These are pure decisions so
 * they can be pinned without a driver that only exposes 1.0.
 */
class LavaFlowVulkan10SupportTest {
    private static final int API_1_0 = VK_MAKE_VERSION(1, 0, 0);
    private static final int API_1_1 = VK_MAKE_VERSION(1, 1, 0);
    private static final int API_1_2 = VK_MAKE_VERSION(1, 2, 0);

    private static final String DEPTH_RESOLVE = "VK_KHR_depth_stencil_resolve";
    private static final String RENDERPASS2 = "VK_KHR_create_renderpass2";
    private static final String MULTIVIEW = "VK_KHR_multiview";
    private static final String MAINTENANCE2 = "VK_KHR_maintenance2";

    @Test
    void properties2NeedsElevenOrTheKhrExtension() {
        assertFalse(LavaFlowVulkanContext.properties2QueryAvailable(API_1_0, false));
        assertTrue(LavaFlowVulkanContext.properties2QueryAvailable(API_1_0, true));
        assertTrue(LavaFlowVulkanContext.properties2QueryAvailable(API_1_1, false));
    }

    @Test
    void dynamicRenderingDependenciesDependOnDeviceVersion() {
        Set<String> all = Set.of(DEPTH_RESOLVE, RENDERPASS2, MULTIVIEW, MAINTENANCE2);
        assertTrue(LavaFlowVulkanContext.dynamicRenderingDependenciesMet(API_1_0, all),
                "1.0 上依赖链齐全时应允许扩展路径");
        assertFalse(LavaFlowVulkanContext.dynamicRenderingDependenciesMet(API_1_0,
                        Set.of(DEPTH_RESOLVE, RENDERPASS2, MAINTENANCE2)),
                "1.0 缺 multiview 不得启用");
        assertFalse(LavaFlowVulkanContext.dynamicRenderingDependenciesMet(API_1_0,
                        Set.of(DEPTH_RESOLVE, RENDERPASS2, MULTIVIEW)),
                "1.0 缺 maintenance2 不得启用");
        assertFalse(LavaFlowVulkanContext.dynamicRenderingDependenciesMet(API_1_0, Set.of()),
                "1.0 空扩展集不得启用");

        assertTrue(LavaFlowVulkanContext.dynamicRenderingDependenciesMet(API_1_1,
                        Set.of(DEPTH_RESOLVE, RENDERPASS2)),
                "1.1 只需要 create_renderpass2 与 depth_stencil_resolve");
        assertFalse(LavaFlowVulkanContext.dynamicRenderingDependenciesMet(API_1_1,
                        Set.of(RENDERPASS2)),
                "1.1 缺 depth_stencil_resolve 不得启用");
        // 1.1 实例 + 1.2/1.3 设备（Android loader 上限在 1.1）：依赖扩展已经进核心，驱动不列扩展名。
        assertTrue(LavaFlowVulkanContext.dynamicRenderingDependenciesMet(API_1_2, Set.of()),
                "1.2 起这些依赖已进核心");
        assertTrue(LavaFlowVulkanContext.dynamicRenderingDependenciesMet(VK_MAKE_VERSION(1, 3, 0), Set.of()),
                "1.3 设备上依赖同样已经进核心，不能按 1.1 实例的版本级去要求扩展名");
    }

    @Test
    void minimalExtensionsKeepsOnlyCoreCapabilities() {
        assertTrue(LavaFlowVulkanContext.keepWithMinimalExtensions(false, false, true),
                "默认模式下扩展路径应按设备支持情况保留");
        assertFalse(LavaFlowVulkanContext.keepWithMinimalExtensions(true, false, true),
                "minimalExtensions 下扩展能力必须关闭");
        assertTrue(LavaFlowVulkanContext.keepWithMinimalExtensions(true, true, true),
                "minimalExtensions 下当前版本的核心能力应保留");
        assertFalse(LavaFlowVulkanContext.keepWithMinimalExtensions(true, true, false),
                "minimalExtensions 不能凭版本启用设备不支持的能力");
        assertFalse(LavaFlowVulkanContext.keepWithMinimalExtensions(false, true, false),
                "设备不支持的能力在默认模式下也不得启用");
    }

    @Test
    void maintenance3NeedsProperties2AndVersionOrExtension() {
        Set<String> ext = Set.of("VK_KHR_maintenance3");
        assertFalse(LavaFlowVulkanContext.maintenance3QueryAvailable(API_1_0, false, API_1_0, ext),
                "没有 properties2 时不能查询 maintenance3");
        assertFalse(LavaFlowVulkanContext.maintenance3QueryAvailable(API_1_0, true, API_1_0, Set.of()),
                "1.0 + properties2 但缺 maintenance3 扩展时不能查询");
        assertTrue(LavaFlowVulkanContext.maintenance3QueryAvailable(API_1_0, true, API_1_0, ext),
                "1.0 + properties2 + maintenance3 扩展可以查询");
        assertTrue(LavaFlowVulkanContext.maintenance3QueryAvailable(API_1_1, false, API_1_1, Set.of()),
                "1.1+ 走核心 maintenance3");
    }
}
