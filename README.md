# LavaFlow

> [!CAUTION]
> **100% AI 生成的项目**
>
> LavaFlow 的源代码与文档**100% 由 AI 在人类指导下生成**。请将其视为实验性实现：在依赖它之前，先审计代码并在你自己的硬件上测试。

> [!NOTE]
> 本仓库是 LavaFlow 的 **a11y 分支**（fork 自 [EternityQwQ/LavaFlow-Fabric](https://github.com/EternityQwQ/LavaFlow-Fabric)，后者基于原始项目 [BZLZHH/LavaFlow](https://github.com/BZLZHH/LavaFlow)），聚焦**早期移动端 GPU 与第三方模组的兼容性修复**。同一仓库维护三条分支，共享同一份后端实现，差异主要是 Minecraft 版本适配与已回移的优化。

LavaFlow 是 Minecraft Blaze3D API 的实验性 **Vulkan 1.0+ 图形后端**：用自有的 LWJGL Vulkan 实现替换 Blaze3D 实际渲染路径，从不调用 OpenGL；为缺少 dynamic rendering、synchronization2、push descriptors、multi-draw indirect、非 solid fill mode、顶点属性除数等能力的 Vulkan 1.0 / 1.1+ 设备提供兼容路径，并兼容 Sodium 0.9.4+ 的 Vulkan 地形路径。

| 分支 | Minecraft | 当前版本 | 定位 |
| --- | --- | --- | --- |
| `26.4` | 26.4.1 | 1.0.0-alpha | 主开发分支，新特性先落这里 |
| `26.3` | 26.3 | 1.0.0-alpha | 跟随 26.3 稳定版 |
| `26.2` | 26.2 | 1.0.0-alpha | 跟随 26.2 稳定版 |

当前分支：**`26.4`**，目标 Minecraft **26.4.1**，版本 **1.0.0-alpha**。

## 快速开始

1. 取本分支的构建产物：`lavaflow-26.4.1-1.0.0-alpha.jar`（[Releases](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/releases) 页面或 CI 产物）。
2. 放进该实例的 `mods` 目录。
3. 把实例图形 API 选为 Vulkan，用 Java 25 启动。
4. 出问题先看 `logs/latest.log` 中以 `[LavaFlow` 开头的行；诊断开关见 Wiki 的[验证与诊断](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/wiki/Diagnostics)。

## 兼容性

| 组件 | 目标 |
| --- | --- |
| Minecraft | 26.4.1 |
| 模组加载器 | Fabric Loader 0.19.5 或更高 |
| Minecraft 运行时 | Java 25 |
| 图形 API | Vulkan 1.0+ |
| Sodium（可选） | 0.9.4 及以上（只影响 Sodium 地形路径） |
| Vitrail Shaders | 不兼容：`breaks` 声明，装了它加载器直接拒绝启动 |
| Iris Shaders | 不兼容（1.12.4 起含 Vulkan 路径的版本同样如此）：`breaks` 声明 |
| 桌面 smoke 渲染器 | Java 21 字节码 |

## 文档（Wiki）

完整的兼容性细节、架构与源码结构、构建与安装、验证与诊断、已知限制、实测数据与历史问题都在 [Wiki](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/wiki/Home)：

- [兼容性与设备支持](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/wiki/Compatibility)
- [功能与架构](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/wiki/Architecture)
- [构建、安装与 smoke 渲染器](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/wiki/Build-and-Install)
- [验证与诊断](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/wiki/Diagnostics)
- [已知限制与后续计划](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/wiki/Limitations-and-Roadmap)
- [实测数据、状态与历史问题](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/wiki/Measurements-and-History)
- [致谢与许可证](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/wiki/Credits-and-License)

## 常用诊断开关

```
-Dlavaflow.frameStats=true            五秒一次帧统计（fps / gpu / passes / merge）
-Dlavaflow.passGpuTiming=true         每份通道的 GPU 时间
-Dlavaflow.halfResBlur=true           开启半分辨率界面模糊（默认关闭；与其他模组注入冲突时自动退让）
-Dlavaflow.directWrites=false         关掉 uniform / map-write 直写，回退 staging 拷贝 + 屏障
-Dlavaflow.forceVulkanVersion=1.2     强制实例声明的 Vulkan 版本（1.0～1.4，实际能力取它与设备版本的较低者）
-Dlavaflow.minimalExtensions=true     只启用当前 Vulkan 版本的核心能力与必需的 surface/swapchain 扩展，禁用所有可选扩展
-Dlavaflow.validation=true            请求 Khronos 验证层与 VK_EXT_debug_utils（Android 上不可用）
```

其余诊断开关与输出说明见[验证与诊断](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/wiki/Diagnostics)。

## 状态

LavaFlow 是实验性软件。渲染正确性与性能已在有限的桌面与 ARM64 设备上测试，但 Vulkan 驱动差异可能暴露设备特定问题。测试新构建时请保留一个已知可用的 JAR。详见[实测数据、状态与历史问题](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow/wiki/Measurements-and-History)。

## 致谢

- 原始项目：[BZLZHH/LavaFlow](https://github.com/BZLZHH/LavaFlow)
- Fabric 移植：[EternityQwQ/LavaFlow-Fabric](https://github.com/EternityQwQ/LavaFlow-Fabric)
- 本 a11y 分支：[Huangjiang-a11y/Vulkan-LavaFlow](https://github.com/Huangjiang-a11y/Vulkan-LavaFlow) —— 面向移动端 Mali GPU 与第三方模组的 Vulkan 兼容性修复。

## 许可证

LavaFlow 依据 [MIT License](LICENSE) 分发。Copyright (c) 2026 BZLZHH。
