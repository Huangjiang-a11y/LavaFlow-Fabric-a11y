package dev.lavaflow.minecraft.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

import java.io.IOException;
import java.util.Map;

import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.displayAvailable;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.exposeVulkanLoaderToLwjgl;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.restore;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.setSwitches;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.sdl.SDLInit.*;
import static org.lwjgl.sdl.SDLVideo.*;

/**
 * 真的把 Minecraft 侧的上下文起一遍。
 *
 * <p>其余 minecraft-test 用例都只覆盖纯逻辑（位标志映射、SPIR-V 版本字、descriptor cache），
 * 没有一个会走 {@code createInstance → selectDevice → createDevice → createSurface}。而这条路上出过
 * 只有真机／桌面才能发现的问题：本分支的 {@code createInstance} 若不显式调用
 * {@code SDL_Vulkan_LoadLibrary}，呈现查询会对每个队列族都返回 false，于是每个设备都被拒，报错却是
 * "No Vulkan 1.1 device with a combined graphics and presentation queue family found"——真因与呈现
 * 队列族无关，因而极具误导性。
 *
 * <p>测试因此刻意用 {@code lavaflow.baselineDevice} 起上下文——它把五项可选能力一并置为不可用，
 * 正是 ARM64 Android 设备上报的画像，也就是移动端回退路径的入口。
 *
 * <p>**必须用 X11 等真实窗口系统驱动**：offscreen 驱动没有实现呈现查询钩子，SDL 会直接返回 true，
 * 上面那条路径就覆盖不到了。
 *
 * <p>需要显示服务器与可用 Vulkan 设备：无 {@code DISPLAY} 时跳过（本地可用 {@code xvfb-run}）。
 * CI 会断言这个用例确实执行了、而不是被跳过。
 *
 * <p>这条用例停在 surface：descriptor 路径由 {@link LavaFlowDescriptorPathTest} 覆盖，
 * 它同样起真设备，但把 descriptor set 真的写下去。
 */
class LavaFlowVulkanContextTest {

    @Test
    void startsOnADeviceWithNothingButSwapchain() throws IOException {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");

        Map<String, String> saved = setSwitches(Map.of("lavaflow.baselineDevice", "true"));
        long window = 0L;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();

            // 窗口必须在**上下文之后**创建，顺序不能颠倒：带 SDL_WINDOW_VULKAN 的窗口会隐式加载
            // Vulkan 库，先建窗口就把"库尚未加载"这个前提抹掉了——而那正是本用例要覆盖的东西。
            // Minecraft 的真实顺序同样是先建设备、后建窗口，这里刻意照抄。
            try (LavaFlowVulkanContext context = new LavaFlowVulkanContext()) {
                assertNotNull(context.deviceName(), "上下文起来了，但没记录设备名");

                // baselineDevice 的语义：给出五项能力俱不可用的设备画像。
                assertFalse(context.pushDescriptors(), "baselineDevice 应关闭 push descriptors");
                assertFalse(context.dynamicRendering(), "baselineDevice 应关闭 dynamic rendering");
                assertFalse(context.multiDrawIndirect(), "baselineDevice 应关闭 multi-draw indirect");
                assertFalse(context.fillModeNonSolid(), "baselineDevice 应关闭非 solid 填充模式");
                assertFalse(context.vertexAttributeDivisor(), "baselineDevice 应关闭顶点属性除数");
                assertTrue(context.featureLevel() >= VK_MAKE_VERSION(1, 1, 0),
                        "CI 的 loader/设备应至少支持 Vulkan 1.1；1.0 由 forceVulkanVersion=1.0 用例覆盖");
                assertTrue(context.maxSpirvVersion() >= LavaFlowSpirv.VERSION_1_3,
                        "Vulkan 1.1+ 设备至少接受 SPIR-V 1.3");
                String info = LavaFlowDevice.driverInfo(context);
                assertTrue(info.startsWith(VK_VERSION_MAJOR(context.instanceApiVersion()) + "."
                        + VK_VERSION_MINOR(context.instanceApiVersion()) + " (device "),
                        "driverInfo 应上报真实实例版本而不是写死 1.1：" + info);

                // 内存堆与类型只读一次并缓存。缓存没填上时，堆大小会是 0、类型查找会抛——所以这两条
                // 断言覆盖的是"表真的读到了"，而不只是"方法没崩"。
                assertNotEquals(0L, context.largestDeviceLocalHeapSize(),
                        "缓存里应有设备本地堆的大小");
                assertNotEquals(-1, context.findMemoryType(0xFFFF, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT),
                        "缓存里应能找到主机可见的内存类型");

                VkPhysicalDeviceProperties properties = context.properties();
                assertNotNull(properties, "上下文未暴露物理设备属性");
                assertEquals(properties.deviceNameString(), context.deviceName(),
                        "deviceName 应与物理设备属性一致");

                // 设备起来之后才建窗口，然后才有 surface。
                window = SDL_CreateWindow("LavaFlow context test", 320, 240,
                        SDL_WINDOW_VULKAN | SDL_WINDOW_HIDDEN);
                assertNotEquals(0L, window, "无法创建 SDL Vulkan 窗口");
                assertNotEquals(0L, context.createSurface(window), "createSurface 未返回表面");
            }
        } finally {
            if (window != 0L) {
                SDL_DestroyWindow(window);
            }
            SDL_Quit();
            restore(saved);
        }
    }

    @Test
    void startsOnAForcedVulkan10Instance() throws IOException {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");

        Map<String, String> saved = setSwitches(Map.of("lavaflow.forceVulkanVersion", "1.0"));
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();

            try (LavaFlowVulkanContext context = new LavaFlowVulkanContext()) {
                assertEquals(VK_MAKE_VERSION(1, 0, 0), context.instanceApiVersion(),
                        "forceVulkanVersion=1.0 应把实例钉在 1.0");
                assertEquals(VK_MAKE_VERSION(1, 0, 0), context.featureLevel(),
                        "1.0 实例的有效版本级也必须是 1.0");
                assertFalse(context.core13(), "1.0 实例不能调用核心 1.3 入口");
                assertFalse(context.synchronization2Core(), "1.0 实例不能启用核心 synchronization2");
                assertFalse(context.dynamicRenderingCore(), "1.0 实例上的动态渲染只能走扩展路径");
                assertEquals(LavaFlowSpirv.VERSION_1_0, context.maxSpirvVersion(),
                        "Vulkan 1.0 设备只接受 SPIR-V 1.0 模块");
                assertTrue(LavaFlowDevice.driverInfo(context).startsWith("1.0 (device "),
                        "driverInfo 必须按实际实例版本上报 1.0：" + LavaFlowDevice.driverInfo(context));
                assertTrue(context.maxMemoryAllocationSize() > 0,
                        "没有 maintenance3 查询路径时也必须回退到堆大小而不是 0");
                if (context.dynamicRendering()) {
                    assertTrue(context.enabledExtensions().contains("VK_KHR_dynamic_rendering"),
                            "1.0 上启用动态渲染必须真的存在该扩展");
                }
            }
        } finally {
            SDL_Quit();
            restore(saved);
        }
    }

    @Test
    void startsOnForcedVulkan10WithMinimalExtensions() throws IOException {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");

        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.forceVulkanVersion", "1.0",
                "lavaflow.minimalExtensions", "true"));
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();

            try (LavaFlowVulkanContext context = new LavaFlowVulkanContext()) {
                assertEquals(VK_MAKE_VERSION(1, 0, 0), context.instanceApiVersion(),
                        "forceVulkanVersion=1.0 应把实例钉在 1.0");
                assertEquals(VK_MAKE_VERSION(1, 0, 0), context.featureLevel(),
                        "1.0 实例的有效版本级也必须是 1.0");
                assertFalse(context.pushDescriptors(), "minimalExtensions 不应启用 push descriptor 扩展");
                assertFalse(context.dynamicRendering(), "minimalExtensions 不应启用 dynamic rendering 扩展");
                assertFalse(context.dynamicRenderingCore(), "1.0 实例不可能有核心动态渲染");
                assertFalse(context.synchronization2(), "minimalExtensions 不应启用 synchronization2 扩展");
                assertFalse(context.vertexAttributeDivisor(), "minimalExtensions 不应启用顶点属性除数扩展");
                assertTrue(context.maxMemoryAllocationSize() > 0,
                        "minimalExtensions 下内存上限仍应回退到堆大小");
            }
        } finally {
            SDL_Quit();
            restore(saved);
        }
    }

    @Test
    void startsWithMinimalExtensionsAtForcedVulkan12() throws IOException {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");

        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.forceVulkanVersion", "1.2",
                "lavaflow.minimalExtensions", "true"));
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();

            try (LavaFlowVulkanContext context = new LavaFlowVulkanContext()) {
                assertEquals(VK_MAKE_VERSION(1, 2, 0), context.instanceApiVersion(),
                        "forceVulkanVersion=1.2 应把实例钉在 1.2");
                assertFalse(context.core13(), "强制 1.2 实例不能使用核心 1.3 入口");
                assertFalse(context.pushDescriptors(), "minimalExtensions 不应启用 push descriptor 扩展");
                assertFalse(context.dynamicRendering(),
                        "1.2 上的 dynamic rendering 只有扩展路径，minimalExtensions 应关闭它");
                assertFalse(context.synchronization2(),
                        "1.2 上的 synchronization2 只有扩展路径，minimalExtensions 应关闭它");
                assertFalse(context.vertexAttributeDivisor(), "minimalExtensions 不应启用顶点属性除数扩展");
                assertTrue(context.maxMemoryAllocationSize() > 0);
            }
        } finally {
            SDL_Quit();
            restore(saved);
        }
    }
}
