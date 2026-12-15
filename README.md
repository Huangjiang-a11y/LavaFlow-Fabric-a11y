# LavaFlow

> [!CAUTION]
> **100% AI 生成的项目**
>
> LavaFlow 的源代码与文档**100% 由 AI 在人类指导下生成**。请将其视为实验性实现：在依赖它之前，先审计代码并在你自己的硬件上测试。

> [!NOTE]
> 本仓库是 LavaFlow 的 **a11y 分支**（fork 自 [EternityQwQ/LavaFlow-Fabric](https://github.com/EternityQwQ/LavaFlow-Fabric)，后者基于原始项目 [BZLZHH/LavaFlow](https://github.com/BZLZHH/LavaFlow)），聚焦**早期移动端 GPU 与第三方模组的兼容性修复**。同一仓库维护三条分支，共享同一份后端实现，差异主要是 Minecraft 版本适配与已回移的优化：

| 分支 | Minecraft | 当前版本 | 定位 |
| --- | --- | --- | --- |
| `26.4` | 26.4（正式版） | 0.1.1-rc | 主开发分支，新特性先落这里 |
| `26.3` | 26.3 | 0.1.1-rc | 跟随 26.3 稳定版 |
| `26.2` | 26.2 | 0.1.1-rc | 跟随 26.2 稳定版 |

LavaFlow 是 Minecraft Blaze3D API 的实验性 Vulkan 1.1 图形后端。它用 LavaFlow 自有的 LWJGL Vulkan 实现替换了实际执行的 Blaze3D 渲染路径，并且从不调用 OpenGL。

## 快速开始

1. 取对应分支的构建产物：`lavaflow-<Minecraft 版本>-0.1.1-rc.jar`（Release 页面或 CI 产物）。
2. 放进该实例的 `mods` 目录。
3. 把实例的图形 API 选为 Vulkan，用 Java 25 启动。
4. 出问题先看 `logs/latest.log` 里以 `[LavaFlow` 开头的行；诊断开关见[验证与诊断](#验证与诊断)。

## 目录

- [快速开始](#快速开始)
- [兼容性](#兼容性)
- [为什么在 Vulkan 1.1 设备上需要 LavaFlow](#为什么在-vulkan-11-设备上需要-lavaflow)
- [当前功能](#当前功能)
- [架构](#架构)
- [构建](#构建)
- [在 Fabric 上安装](#在-fabric-上安装)
- [smoke 渲染器](#smoke-渲染器)
- [验证与诊断](#验证与诊断)
- [已知限制](#已知限制)
- [后续可做](#后续可做)
- [状态](#状态)
- [致谢](#致谢)
- [许可证](#许可证)

## 兼容性

| 组件 | 目标 |
| --- | --- |
| Minecraft | 26.4 正式版（`26.4` 分支）；26.3（`26.3` 分支）；26.2（`26.2` 分支） |
| 模组加载器 | Fabric Loader 0.19.5 或更高 |
| Minecraft 运行时 | Java 25 |
| 图形 API | Vulkan 1.1 |
| Sodium（可选） | 0.9.4 及以上（只影响 Sodium 地形路径，见下方说明） |
| Vitrail Shaders | 不兼容：`breaks` 声明，装了它加载器直接拒绝启动（见"已知限制"） |
| Iris Shaders | 不兼容（1.12.4 起含 Vulkan 路径的版本同样如此）：`breaks` 声明（见"已知限制"） |
| 桌面 smoke 渲染器 | Java 21 字节码 |

后端为不具备以下能力的 Vulkan 1.1 设备提供兼容路径：dynamic rendering、synchronization2、push descriptors、multi-draw indirect、非 solid fill mode、顶点属性除数。桌面端与 ARM64 Android 设备均在范围内。实际驱动行为与性能因 GPU 而异。

### 为什么在 Vulkan 1.1 设备上需要 LavaFlow

Minecraft 26.3 自带的 Vulkan 后端在创建管线时**只走 dynamic rendering**：图形管线永远通过 `VkPipelineRenderingCreateInfo`（`VK_KHR_dynamic_rendering`）描述附件，从不设置 `renderPass`。因此在不支持该扩展的设备上，原版 Vulkan 后端无法工作。

LavaFlow 为此提供**旧版渲染通道（legacy render pass）路径**：按颜色/深度附件格式缓存 `VkRenderPass` 与 `VkFramebuffer`，并把管线创建为绑定该 render pass 的传统管线。这条路径是本分支自有的实现，Minecraft 官方后端没有对应物可供参照。

### SPIR-V 版本降级

26.3 把着色器编译从后端移到了前端（`GlslCompiler`），而该前端**硬编码**按 Vulkan 1.2 目标编译：

```java
shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan,
                                       shaderc_env_version_vulkan_1_2);
```

它既不覆盖 SPIR-V 版本，也不感知实际设备，因此 shaderc 按 target env 决定版本，产出 **SPIR-V 1.5** 模块。

设备可接受的 SPIR-V 上限由自身 Vulkan 版本决定：Vulkan 1.1 设备除非启用 `VK_KHR_spirv_1_4`，上限为 **SPIR-V 1.3**（1.2 及以上才是 1.5）。二者冲突时的现象很不直观：`vkCreateShaderModule` 会**成功**接受模块，直到首次 `vkCreateGraphicsPipelines` 才以 `VK_ERROR_INITIALIZATION_FAILED`（`VkResult -3`）失败。

26.2 不会遇到这个问题，因为当时由后端自己编译着色器并固定目标版本（见 `LavaFlowShaderc`：`shaderc_env_version_vulkan_1_1` + `shaderc_spirv_version_1_3`）。26.3 把编译移交前端后，后端不再能设置 shaderc 选项，**模块头部成了唯一可纠正的位置**。

`LavaFlowSpirv` 因此读取模块头部的版本字，并在设备无法接受时**复制**模块、只把该版本字降到设备上限：

- 其余字节（指令、调试信息，以及描述符集布局与管线状态所依赖的 binding / location 修饰）逐字节保留；
- 设备本就能接受时**原样透传**，能力足够的设备因此完全不受影响；
- 上限由 `LavaFlowVulkanContext.maxSpirvVersion()` 按设备 `apiVersion` 推导（1.1 → 1.3，1.2 → 1.5，1.3 → 1.6，1.1 且启用 `VK_KHR_spirv_1_4` → 1.4）。

前提是着色器没有使用高于目标版本的指令——版本字反映的是编译目标环境，而非着色器实际需要的指令；对前端产出的这批 GLSL 成立。若怀疑降级本身有问题，可用 `-Dlavaflow.noSpirvDowngrade=true` 关闭降级做 A/B 对照。

### SDL 与 Vulkan 库的加载前提（26.3 特有）

SDL 的 Vulkan 入口只有在 SDL 自己加载过 Vulkan 库之后才有意义，`SDL_Vulkan_GetPresentationSupport` 亦然。
26.3 的 `createDevice` 按设计跑在窗口之前，此时没有任何东西能隐式加载它，因此 `createInstance()` 开头显式调用
`SDL_Vulkan_LoadLibrary`（该调用幂等：重复调用、以及窗口已存在后再调，实测均返回 true 且不报错）。

桌面端漏掉它会得到一个**指向错误方向的报错**：库未加载时呈现查询对每个队列族都返回 false，于是每个设备都被拒，
最终抛 `No Vulkan 1.1 device with a graphics queue family and a presentable queue family found`——真因在那句
`SDL_Vulkan_LoadLibrary`，与设备本身是否有可呈现的队列族无关。

**Android 上这一步不起作用**（既不会因此修好，也不会因此变坏）：SDL 的 Android 后端没有实现呈现查询钩子
（`SDL_androidvideo.c` 只挂了 LoadLibrary / UnloadLibrary / GetInstanceExtensions / CreateSurface /
DestroySurface 五个），平台无法回答时的默认是**返回 true**；且带 `SDL_WINDOW_VULKAN` 的窗口创建会隐式加载库。
所以这条修复只对桌面端有意义。

**26.2 走 GLFW，没有这个前提，不要搬运过来。**

`LavaFlowVulkanContextTest` 覆盖了这个前提：把上面那次 `SDL_Vulkan_LoadLibrary` 去掉，它就会以
`No Vulkan 1.1 device with a graphics queue family and a presentable queue family found` 失败。该用例因此把
**窗口刻意排在上下文之后**创建——带 `SDL_WINDOW_VULKAN` 的窗口会隐式加载 Vulkan 库，顺序颠倒就会把这个前提盖掉。

### 与 26.2 的差异：surface 建立时机，以及由此决定的呈现判断

26.2 先建 surface、再选设备，因此能用 `vkGetPhysicalDeviceSurfaceSupportKHR` 逐族问"这个族能否呈现到**这个
surface**"——这是权威答案。**26.3 做不到，原因不在实现而在调用顺序**：Minecraft 的 `GpuBackend.createDevice` 跑在
`createWindow` 之前，设备必须在窗口存在之前建成，而该查询的第一个参数就是 surface。所以 26.3 只能问 SDL 的
`SDL_Vulkan_GetPresentationSupport`，它回答的是"这个族在**该显示**上能否呈现"，粒度是显示而非某个 surface。这是
能问到的最近似问题，不等价于权威答案：理论上存在 SDL 答"可以"、而窗口的 surface 实际不支持的情形；26.2 不受此影响。

队列族分离与上者无关，已与 26.2 对齐：两者现在都允许图形族与呈现族**不是同一个族**——`findFamilies` 分别取两者，
`createDevice` 相应建 1 或 2 条队列，交换链在两者不同时以 concurrent 模式创建，并呈现到 `presentQueue`。此前 26.3
只接受"图形+呈现合一"的族，会把这类设备整个拒掉，那正是"26.2 能用而 26.3 不能用"的那批设备。

*这一处没有自动化用例能覆盖分离路径：lavapipe 只暴露一个"图形+呈现合一"的族，走不到两族不同的分支。*


## 版本协商：设备报多少，就用多少

本分支（26.4）不再把实例锁死在 1.1当上限，而是**先问设备，再决定用哪套入口**：

```text
probedApiVersion = min(vkEnumerateInstanceVersion, 设备 apiVersion)
featureLevel     = clamp(probedApiVersion, 1.1, 1.4)
```

规则就一条：**设备报多少，就用多少版本的后端；地板 1.1，天花板 1.4。**

| `featureLevel` | 动态渲染 | synchronization2 | 入口选择 |
| --- | --- | --- | --- |
| 1.1 | `VK_KHR_dynamic_rendering` 扩展 | `VK_KHR_synchronization2` 扩展 | 只走 `vkCmd*KHR` |
| 1.2 | 同上 | 同上 | 同上 |
| 1.3 | 核心（写进 `VkPhysicalDeviceVulkan13Features`） | 核心（同一份 1.3 特性结构） | 走核心入口名 |
| 1.4 | 同上 | 同上 | 同上 |

两个必须知道的现实：

- **Android 的 loader 只回答 `1.1.0`**（`vkEnumerateInstanceVersion`），实例因此只能声明 1.1；此时核心 1.3 的入口名**不会被导出**，调过去就是空指针。所以"设备报 1.3"不等于"能调 `vkCmdPipelineBarrier2`"，这也是 `featureLevel` 取 `min` 的原因。
- **同一份 `VkPhysicalDeviceVulkan13Features` 只能挂一次**：核心路径下动态渲染与 sync2 必须写进同一个结构体，挂两个同 `sType` 的结构是非法链。

26.3 / 26.2 分支没有这一层，sync2 与动态渲染都只走扩展路径；设备若是只把 sync2 当核心能力（不列扩展名），这两条分支不会启用它。`-Dlavaflow.sync2=false` 可单独关掉做 A/B。

## synchronization2

`vkCmdPipelineBarrier` 到 `vkCmdPipelineBarrier2` 是**结构体 1:1 转换**：阶段位与访问位在 1.1 与 sync2 之间取值相同，只搬运，不改语义。默认启用（设备支持时），失败自动退回老入口并打一次 stderr。

四个踩过的坑，按踩到的顺序：

1. **LWJGL 没导出 `VK_KHR_SYNCHRONIZATION2_EXTENSION_NAME`**：只能用字符串字面量 `"VK_KHR_synchronization2"`。
2. **核心入口名可能不存在**（见上节），所以入口按"核心还是扩展"选，不按版本号猜。
3. **一次转换 5742 条图片屏障会把线程栈撑爆**。`VkImageMemoryBarrier2KHR` 每条 96 字节，5742 条约 538 KiB；真机栈是 `-Dorg.lwjgl.system.stackSize=320`（320 KiB），直接 `OutOfMemoryError: Out of stack space`。这是 `Error` 而不是 `Exception`，从 `createRenderPass` 里逃出去，游戏侧 `isInRenderPass` 就永远停在 true，表象变成 `Close the existing render pass before creating a new one`——**报错位置和真正的原因差了三层**。修法：转换所需字节超过 24 KiB 就改在后端堆上分配（`nmemCalloc`），`finally` 释放；`VkDependencyInfoKHR` 本身常驻栈上。
4. **`System.Logger` 在这个环境会丢行**：`Vulkan capabilities:` 与"结束通道失败"两条都没落盘过。所以 sync2 的关键诊断全部改走 `System.err` + `printStackTrace()`。

### 精确掩码：已实现，两种负载下都没有收益

`-Dlavaflow.narrowCopyBarrier=true` 会把拷贝屏障从"两侧全刷"（`ALL_COMMANDS` + `MEMORY_READ|MEMORY_WRITE`）换成精确掩码（写侧 `TRANSFER|ALL_GRAPHICS|COMPUTE`，读侧 `VERTEX_INPUT|DRAW_INDIRECT|各着色器|TRANSFER`）。实测：

| 负载 | 老掩码 `p50` | 精确掩码 `p50` | 结论 |
| --- | --- | --- | --- |
| 8 区块（填充瓶颈） | 29.07 ms | 29.01～29.17 ms | 无差 |
| 32 区块（命令数 ×7） | 73.65 ms | 75.1～75.9 ms | 无差，方向甚至偏慢 |

**默认保持老掩码。** 精确掩码留作开关，原因是收益被填充/几何掩盖，不是掩码写错了。

## 实测数据（Exynos 980 + PanVK）

| 场景 | 后端 | fps | `p50` | 备注 |
| --- | --- | --- | --- | --- |
| 填充压力（渲染距离 8） | LavaFlow 动态渲染 | 34.4 | 29.10 / 29.03 ms | 两次相隔 19 分钟，数值一致 |
| 同上 | LavaFlow 旧版渲染通道 | 32.7 | 30.55 ms | 屏障 12.8 条 vs 9.6 条，**差 1.45 ms（约 5%）** |
| 同上 | 原版 Vulkan 后端 | 34～35 | — | 外部 FPS 显示读数 |
| 同上 + Mellow v3.5.1 光影 | 原版 Vulkan 后端 | **7** | ~143 ms | 技术上能跑，体验不可用 |
| 渲染距离 32 | LavaFlow 动态渲染 | 13.6 | 73.65 ms | 见下节 |

**结论要诚实写**：动态渲染在这台设备上相对旧渲染通道确有 5% 的收益，但**整体与原版后端基本持平**。LavaFlow 的意义不是更快，而是让**不支持 dynamic rendering 的 1.1 设备**也能跑起来。

压测局一帧只有 `binds=11.6 records=10.6 barriers=9.6 indirect=469`，却要 29 ms —— CPU 侧已经薄到可忽略，瓶颈是纯填充。

### 32 区块的性能悬崖

| | 8 区块 | 32 区块 |
| --- | --- | --- |
| `binds` / 帧 | 11.6 | 78.1 |
| `records` / 帧 | 10.6 | 38.9 |
| 原生 indirect | 469 | 1521 |
| `p50` | 29.07 ms | **73.65 ms** |

命令数涨 6.7 倍，帧时间涨 2.5 倍。也就是说，从 8 区块往上加，**先撞上的是几何与过度绘制**，不是命令提交。这也解释了为什么"再往上堆区块"很快就不适合玩了。

## 当前功能

- LavaFlow 自有的 Vulkan 实例、呈现设备、队列与交换链
- Blaze3D 纹理、缓冲、采样器、管线、渲染通道与命令编码
- 动态渲染与旧版渲染通道路径
- push-descriptor 与 descriptor-set 路径
- 显式资源生命周期与队列同步
- Vulkan 原生纹理传输、blit、清除与呈现
- 缩放与交换链重建处理
- 最终呈现 blit 时反转目标 Y 坐标
- **SPIR-V 版本降级**，使 Vulkan 1.1 设备可执行前端编译出的 SPIR-V 1.5 模块
- Sodium 0.9.2 兼容：Sodium 的 Vulkan 地形路径在 LavaFlow 上运行（`ext_multidraw` / indirect），而非回退到 OpenGL
- 描述符集与所属布局绑定生命周期：重载着色器后不会命中为已释放布局建成的条目

LavaFlow 使用顺时针前面，且不启用 shaderc 的 invert-Y 选项。这些约定是为了匹配 Minecraft 官方 Vulkan 后端的行为。

## 架构

```text
Minecraft Blaze3D API
        |
LavaFlow Fabric 适配器（dev.lavaflow.minecraft）
        |
LavaFlow Vulkan 后端（dev.lavaflow.vulkan）
        |
Vulkan 1.1
```

面向 Minecraft 的适配器位于 `dev.lavaflow.minecraft`。`dev.lavaflow.vulkan` 下的独立 Vulkan 渲染器不包含任何 Minecraft 类，从而将 Vulkan 资源所有权与批处理策略与 Minecraft 解耦。

### 源码结构

```text
src/
├── main/java/dev/lavaflow/
│   ├── vulkan/                    # 独立 Vulkan 核心，无 Minecraft 类
│   │   ├── LavaFlowRenderer.java         # 渲染器主循环
│   │   ├── FrameResources.java           # 帧资源管理
│   │   ├── QueueFamilies.java            # 队列族查询
│   │   ├── SwapchainState.java           # 交换链状态
│   │   ├── SwapchainSupport.java         # 交换链能力查询
│   │   └── VulkanException.java          # 异常封装
│   └── smoke/
│       └── LavaFlowSmoke.java            # 独立 GLFW + Vulkan 清屏验证
│
├── minecraft/java/dev/lavaflow/minecraft/
│   ├── LavaFlowBackend.java              # 实现 Blaze3D GpuBackend
│   ├── LavaFlowDevices.java              # 判定当前设备是否为 LavaFlow 后端
│   ├── AsyncParticlesCompat.java         # AsyncParticles 兼容（可选模组的反射桥接）
│   ├── MixinPluginUtil.java
│   ├── vulkan/                           # Blaze3D Vulkan 实现
│   │   ├── LavaFlowVulkanContext.java         # 实例/设备/队列/交换链与扩展协商
│   │   ├── LavaFlowDevice.java                # 实现 GpuDeviceBackend
│   │   ├── LavaFlowCommandEncoder.java
│   │   ├── LavaFlowRenderPass.java            # 动态渲染 + 旧版渲染通道路径
│   │   ├── LavaFlowRenderPipeline.java        # 管线布局与图形管线创建
│   │   ├── LavaFlowSpirv.java                 # SPIR-V 版本降级
│   │   ├── LavaFlowShaderc.java               # shaderc 动态库定位（编译已移交前端）
│   │   ├── LavaFlowGpuTexture.java / LavaFlowGpuTextureView.java
│   │   ├── LavaFlowGpuSampler.java / LavaFlowGpuBuffer.java / LavaFlowGpuSurface.java
│   │   ├── LavaFlowDescriptorCache.java / LavaFlowTransientMemory.java
│   │   ├── LavaFlowQueryPool.java / LavaFlowFence.java / LavaFlowFrameStats.java
│   │   ├── LavaFlowVk.java                    # GpuFormat / 枚举到 Vk 常量的映射
│   │   └── LavaFlowVersion.java               # 构建标识（版本 + 提交）
│   ├── mixin/                            # 核心 mixin（始终应用）
│   │   ├── PreferredGraphicsApiMixin.java        # 选中 LavaFlow 为后端
│   │   ├── GpuDeviceBackendAccessor.java         # 读取具体类 FrontendGpuDevice 上的 backend 字段
│   │   ├── FramerateLimitMixin.java              # 帧率限制插桩（系统属性门控）
│   │   ├── FrameStatsMixin.java                  # 帧统计插桩（系统属性门控）
│   │   ├── TextureAtlasMaxSizeFallbackMixin.java # 图集尺寸异常时的兜底（见"已知限制"）
│   │   └── AsyncParticlesVulkanBackendMixin.java # AsyncParticles 兼容（可选模组）
│   └── sodium/                           # Sodium 兼容
│       ├── LavaFlowSodium.java                # 绘制路径选择
│       ├── LavaFlowSodiumMixinPlugin.java     # 未安装 Sodium 时跳过
│       └── mixin/
│           └── DrawBackendMixin.java          # 路由 Sodium 至其 Vulkan 路径
│
├── minecraft/resources/                  # 模组资源
│   ├── fabric.mod.json
│   ├── lavaflow.mixins.json              # 核心 mixin 配置
│   └── lavaflow-sodium.mixins.json       # Sodium mixin 配置（插件门控）
│
├── sodiumStub/java/net/caffeinemc/       # Sodium 编译期签名 stub（不打包）
│   └── .../device/backend/DrawBackend.java
│
├── minecraft-test/java/                  # 需要 MC / Blaze3D 类的单元测试
│   ├── LavaFlowVkTest.java
│   └── LavaFlowSpirvTest.java
│
└── test/java/                            # 纯逻辑单元测试
    └── QueueFamiliesTest.java
```

`src/sodiumStub` 是**编译期签名 stub**，运行时由真实的 Sodium 提供实现，产物不会被打包。它必须与真实 jar 的形态完全一致：约定了真实类中不存在的成员时，编译依旧通过，直到运行时在 mixin 内部才失败——正因如此，一个 Sodium 早已移除的 `VkCommandBuffer` 字段曾长期未被发现。修改 stub 前请先用 `javap` 核对真实 jar。

### Sodium 兼容说明

Sodium 通过检测 Minecraft 自有的 `VulkanDevice` 来选择绘制路径，因此一个外部的 Vulkan 后端原本会被当作 OpenGL，Sodium 会发起 OpenGL 调用。`DrawBackendMixin` 注入 `DrawBackend.chooseBackend`，在识别出 LavaFlow 设备时直接给出 Vulkan 路径。

**这一节只对装了 Sodium 的人有意义**：`fabric.mod.json` 里没有声明对 Sodium 的依赖或建议，所以没装 Sodium 时启动器不会提示任何东西，LavaFlow 照常工作。兼容层按类存在与否自行接线：检测到 `net.caffeinemc.mods.sodium.client.gpu.device.backend.DrawBackend`（Sodium 0.9.4 起的包名）就应用 mixin，检测不到就整份配置跳过。

因此 **Sodium 需要 0.9.4 及以上**：0.9.3 及更早版本的 `DrawBackend` 不在这个包名下，兼容 mixin 不会应用，Sodium 会把 LavaFlow 当成 OpenGL 设备并走它的 OpenGL 路径——而面向 Vulkan-only 设备的机器上根本没有 OpenGL，地形会画不出来。旧版本降级兼容没有做，因为那个包名对应的正是"无需交出命令缓冲/管线布局/描述符集"的新接口。

Sodium 0.9.4+ 通过 Blaze3D 渲染通道 API 发起地形绘制（`RenderPass.multiDrawIndexed` / `RenderPass.drawIndexedIndirect`），并自行在管线上声明 push-constant 大小（`RenderPipeline.Builder.withPushConstantSize`）。**LavaFlow 只需让 Sodium 认出自己是 Vulkan 设备**，无需向它交出命令缓冲、管线布局或描述符集——更早的 Sodium 版本需要这些，0.9.2 已不再需要，相关桥接代码随之移除。

设备识别由 `GpuDeviceBackendAccessor` 读取 `backend` 字段完成，该 mixin 声明在**核心**配置中而非 Sodium 配置中，因为需要这个答案的不止 Sodium（见下文 AsyncParticles）。字段位于**具体类** `FrontendGpuDevice` 上（26.3 的 `GpuDevice` 是纯接口，没有字段），因此 mixin 必须指向具体类：指向接口会导致访问器方法根本不被生成，直到有人询问设备类型时才以 `AbstractMethodError` 崩溃。

判定逻辑集中在 `LavaFlowDevices` 里，其中 **`null` 表示"读不到"，不是"不是 LavaFlow"** —— 这两者需要不同的回退，混淆它们正是 AsyncParticles 守卫曾经失效的原因。

绘制路径优先选择 `VK_MULTIDRAW`（`ext_multidraw`，把绘制打包进普通 CPU 数组）；设备不支持 `multiDrawDirectInterleaved` 时退回 `VK_INDIRECT`。

关于 `multiDrawIndexed`：核心 Vulkan 1.1 没有 `VK_EXT_multi_draw`，所以 LavaFlow 从直接内存读取交错命令数组，逐条发出 `vkCmdDrawIndexed`。命令数与 multi-draw 相同，只是没有单条调用。

## 构建

前置条件：

- JDK 25
- Vulkan 1.1 loader 与驱动
- Gradle 9.8.0 或更高（`26.4` 分支的 Loom 1.19.7 硬性要求；26.3/26.2 仍可用 9.7.1）

Fabric Loom 会在首次构建时自动下载对应版本的 Minecraft 客户端（本分支为 26.4）。

`26.4` 分支的构建配置与另外两条不同，原因只有一个：**26.4 正式版和它的 RC 把 78 个依赖改成了
`3.4.3-mojang` 这种 Mojang fork 后缀**（lwjgl、jna、lz4 等）。

- Loom 1.18 把版本号按 `.` 切段逐段转 int，遇到 `3.4.3-mojang` 抛
  `NumberFormatException: For input string: "3-mojang"`，构建在配置阶段就挂，因此升到 **1.19.7**。
- Fabric 只为 `-SNAPSHOT` 发插件 marker，固定版本没有 `fabric-loom.gradle.plugin:1.19.7`，
  所以 `settings.gradle.kts` 用 `resolutionStrategy` 把插件 id 映射到 `net.fabricmc:fabric-loom`。
- 1.19.7 又要求 Gradle ≥ 9.8.0，wrapper 与 CI 的 `gradle-version` 一起升到 9.8.2。

版本 id 本身没有问题：`26.4` 在 Mojang 的 `version_manifest_v2` 与 Fabric meta 里都存在。

构建并完整测试项目：

```sh
gradle --no-daemon clean check jar
```

测试分布在两个源集，`check` 会同时运行两者：

| 源集 | 任务 | 内容 |
| --- | --- | --- |
| `src/test` | `test` | 纯逻辑测试，不需要 Minecraft 类 |
| `src/minecraft-test` | `minecraftTest` | 需要 Blaze3D / Minecraft 类的测试 |

注意 `gradle test` **不会**运行 `minecraftTest`——后者挂在 `check` 上。只跑 `test` 会静默跳过覆盖 Vulkan 相关逻辑的那部分测试。

还有两个会让诊断结论失真的 Gradle 行为：`test` / `minecraftTest` 命中增量或构建缓存时（`UP-TO-DATE`、
`FROM-CACHE`）构建照样成功，而用例一个都没跑——所以任何靠 grep 验证层输出下结论的流程都必须带
`--no-build-cache --rerun-tasks`。另外 `minecraftTest` 的输出（含验证层启用行与任何验证消息）在
`build/test-results/minecraftTest/*.xml` 里，不在 gradle 控制台。

其中 `LavaFlowVulkanContextTest` 不是纯逻辑用例：它会真的构造一次 Minecraft 侧上下文，把
`createInstance → selectDevice → createDevice → createSurface` 整条路走一遍，并以 `lavaflow.baselineDevice`
起（五项可选能力俱不可用，即移动端画像）。它需要显示服务器与可用 Vulkan 设备，无 `DISPLAY` 时**自行跳过**，
本地可用 `xvfb-run -a gradle check` 跑。CI 会断言它确实执行了、而非被跳过——因为跳过同样让构建变绿。

Fabric 模组产物输出至：

```text
build/libs/lavaflow-26.3-0.1.0-alpha.jar
```

生成到 `lavaflow-version.txt` 的版本与提交会打进 JAR：设备启动时以一行 INFO 输出（`LavaFlow build <版本> (<提交>)`），并进入 `DeviceInfo` 的 `driverInfo`，因此崩溃报告的 “Graphics Drivers” 一行同样带提交。工作区有未提交改动时提交带 `-dirty` 后缀；环境无 `git` 时退化为 `unknown`。

GitHub Actions 会对推送、拉取请求与手动触发运行构建，然后将 JAR 作为工作流产物发布。工作流执行
`gradle --no-daemon clean check jar installDist`，然后**真跑一次渲染器**：在 lavapipe 上、开着验证层跑 600 帧。

那一步断言的是"验证层确实应答了"（grep 到上面那条 INFO），而**不是**"退出码为 0"——见 smoke 一节，成功时渲染器
什么都不打印。它需要安装三样东西：软件 Vulkan 驱动（`mesa-vulkan-drivers`）、**验证层本身**
（`vulkan-validationlayers`）与虚拟显示（`xvfb`）。漏装验证层时渲染器仍会退出 0，步骤会按设计失败。

## smoke 渲染器

运行独立的 Vulkan smoke 渲染器：

```sh
gradle run
```

有限帧的自动化运行：

```sh
gradle run --args='--frames=120'
```

窗口应通过 Vulkan 持续清屏，并在标题中显示所选 GPU 与帧数。关闭窗口时会演练有序的资源回收。

注意：smoke 成功时**不向 stdout/stderr 输出任何内容**，所选设备与帧数只出现在窗口标题里。因此"退出码为 0"
对一个根本没起来的渲染器同样成立——要把一次运行当真，就开着验证层跑，并确认那条 INFO 出现：

```sh
gradle installDist
JAVA_OPTS=-Dlavaflow.validation=true build/install/lavaflow/bin/lavaflow --frames=600
```

## 验证与诊断

### Vulkan 验证层（`lavaflow.validation`）

加上 `-Dlavaflow.validation=true` 即可让 LavaFlow 请求 Khronos 验证层与 `VK_EXT_debug_utils`。该开关对两个
后端都生效：Minecraft 适配器（`LavaFlowVulkanContext`）与独立渲染器（`LavaFlowRenderer`），两者都把验证层
消息以 `[LavaFlow Vulkan validation]` 前缀打到 stderr。

设计上，**一项无法被满足的请求会被报出来，而不是被丢掉**：

| 情况 | 输出 |
| --- | --- |
| 层与调试扩展均可用 | `INFO: Vulkan validation enabled through the VK_LAYER_KHRONOS_validation layer` |
| 层不可用 | `WARNING: lavaflow.validation is set, but the VK_LAYER_KHRONOS_validation layer is not available, so this run will not be validated.` |
| 调试扩展不可用 | `WARNING: VK_EXT_debug_utils is unavailable, so validation messages have no way of reaching the log` |

**所以"没有验证层消息"并不等于"没有问题"**：要确认它真的在验证，必须看见那条 INFO。曾经有一版实现是静默的——
开关打开、什么都不发生，读起来与"验证通过"完全一样。

Linux 桌面上需要**单独安装层本身**，只装驱动不够：

```sh
sudo apt-get install vulkan-validationlayers
```

**Android 上目前用不了。** 实测环境（见"已实测环境"）里既没有验证层也没有 `VK_EXT_debug_utils`，开关在移动端
只会打印上面那两条 WARNING。要在手机上拿到验证输出，需要自行把验证层按 arm64 装进设备。

验证层的覆盖范围就是这次运行**真正做过的事**：

- 它能覆盖 `createInstance → selectDevice → createDevice → createSurface` 这段：`LavaFlowVulkanContextTest`
  会在验证层下真的走一遍（2026-10 实测：MC 侧 69 个用例全过、0 跳过，**0 条验证消息**）。
- 它**不能**用来判定 descriptor 路径是否 API 干净：独立 smoke 渲染器（`src/main/java/dev/lavaflow/vulkan/`）
  没有任何 descriptor 代码，现有用例也不驱动 `LavaFlowRenderPass.pushDescriptors`。本地要走到那次崩溃
  所在的调用（`vkUpdateDescriptorSets`），只能新写一个真设备用例把 `LavaFlowRenderPipeline` +
  `LavaFlowRenderPass` 跑起来。

### 在桌面上复现移动端画像（`lavaflow.baselineDevice`）

`-Dlavaflow.baselineDevice=true` 把选中的设备描述成"除 `VK_KHR_swapchain` 外什么都没有"的样子：dynamic
rendering、push descriptors、multi-draw indirect、非 solid fill mode、顶点属性除数一并置为不可用。它存在的目的
是在桌面上走通 LavaFlow 为移动端准备的回退路径，而不必每次真机试。

五项各自还有独立的开关（`lavaflow.forceDescriptorSets`、`lavaflow.forceLegacyRenderPass`、
`lavaflow.forceNoMultiDrawIndirect`、`lavaflow.forceNoVertexAttributeDivisor`、`lavaflow.forceNoFillModeNonSolid`），
用于单独隔离一条路径。

实测的 vivo PD1962 / Mali-G76 上报的能力集与此**完全一致**（五项全 false），所以这个开关是那台设备的忠实模拟。

### 资源 churn 的实测基线（`lavaflow.frameStats`）

`-Dlavaflow.frameStats=true` 会让 `FrameStatsMixin` 周期输出一行计数器，用来看"有没有东西在每帧被创建/退役"——
比只看帧率更能定位问题。字段：`frames`、`fps_median`、`frame_ms`（median/mean/p99/min）、`gpu_ms`、
`sets_per_frame`、`hit_rate`、`invalidations_per_frame`、`barriers_per_frame`、`submits_per_frame`、
`binds_per_frame`、`rebind_ratio`、`bind_records_per_frame`、`vertex_binds_per_frame`、`pushes_per_frame`、
`vertex_bind_calls_per_frame`、`vertex_rebind_ratio`、
`uniform_changes_per_frame`、`retired_buffer`、`retired_view`、`retired_sampler`、`retired_texture`、
`partial_clears`、`pass_splits_per_frame`、`top_retired_view`。

计数器分两类，改动时别弄混：**描述前端行为的一律只加不减**（`binds_per_frame`、`rebind_ratio`、
`uniform_changes_per_frame`、`vertex_bind_calls_per_frame`、`vertex_rebind_ratio`——藏掉重复调用等于把温度计
砸了），**只有真录进命令缓冲的才允许变小**（`bind_records_per_frame`、`vertex_binds_per_frame`、
`pushes_per_frame`）。

`gpu_ms` 是唯一来自 GPU 一侧的数字，其余全是 CPU 录命令的次数。**这是判断"还有没有优化空间"的那把尺子**：
帧的长度由较慢的一侧决定，所以"每帧少录了 N 条命令"在没有 `gpu_ms` 时只是关于帧的一半的陈述——一份
全绿的 CPU 报告可以与纹丝不动的帧率共存。它由每个提交槽位两端的时间戳查询得到（帧真正结束后才回读，
因此报的是一帧已完成的 GPU 时间）。设备若不能计时（图形队列不报告 timestamp 位数），报告里该字段是
`-`，同时日志会有一条 INFO 说明——**不要**把缺失读成 0。

`pass_splits_per_frame` 是"渲染通道被拆开重开"的次数：通道中途为采样纹理做布局转换时不得不拆（屏障不能
录在通道内）。一趟通道的第一个 draw **不该**拆——`ensureBegun()` 在 begin 之前就把采样纹理转换好了，
所以这个数只在"通道已开、又绑了一张没采样过的纹理"时才涨。在 tiled GPU 上一次拆开是一次 tile 回写加重载，
它是这个后端为少量 draw 能录的最贵的东西，而在此之前它是不可见的。

`top_retired_view` 在条目多于展示数时会附上 `(distinct=N)`，因为这里常见的分布是**平的**（每份资源各退役
一次），只列前几名几乎说不出信息量——见下文第二轮实测。

`retired_texture` 要和 `retired_view` 一起看才能分辨"纹理本身在换"和"只有 view 在换"。`partial_clears`
是 `clearColorAndDepthTextures` 的调用次数——那是 LavaFlow 自己唯一会制造 view churn 的地方（每次调用
造两个 view 并立刻销毁），所以它是"这些 churn 是不是我们自己造成的"这个问题的分子。

`top_retired_view` 曾经**每一份报告都是 `-`**：退役计数在涨（加载期约 21~29 张 view/帧），而 label 表
始终为空。两层原因，都修了：

1. label 为 null 时 `viewRetired` 直接不记账，于是它在最需要它的场景里静默失效。现在纹理通过
   `identity()` 自报家门：有 label 用 label，没有则退化成
   `[unlabeled 1024x512 RGBA8_UNORM mips=1 layers=1 usage=0x4]`。
2. 更深的一层：**那批纹理本来就没有 label**。前端 `FrontendGpuDevice.createTexture(Supplier<String>, …)`
   只在 `isDebuggingEnabled()` 为真时才去解析 label 供应器，否则直接传 null；而这个开关转发给 backend，
   也就是 LavaFlow 的 `LavaFlowDevice.isDebuggingEnabled()`——它当时硬编码返回 false，于是经由前端创建的
   **每一张**纹理都成了匿名对象。现在它跟随 `lavaflow.frameStats`（唯一会读这些名字的诊断）打开，正常
   运行的代价不变。

Mali-G76 设备实测（渲染距离 2 区块，故 165~185 fps 不代表正常视距）：

| 场景 | `retired_buffer` /帧 | `retired_view` /帧 | 解读 |
| --- | --- | --- | --- |
| 启动 / 资源加载 | ~0.2 | **~24.8** | `invalidations_per_frame ≈ 24.85`：一次性资源加载摊在几秒里，不是每帧泄漏（身份已实测，见下） |
| 稳态主菜单 | **~12.2** | 0.00 | `invalidations_per_frame = 0.00`——完全不碰 descriptor 缓存；菜单受 60fps 限制，没有可见代价 |
| 世界内 | ~0.0~0.5 | **0.00** | 不存在持续 churn（`barriers` ≈ 17.5/帧） |

结论：**不要**为菜单那 12 个短命 buffer 做 buffer 回收——它不碰 descriptor 缓存，也换不到可观察的帧率。

同一台设备 2026-10-02 又一次运行（bundle `df99b43`，视距 2→10）复现了上表：加载期
`retired_view=21.18`/帧 配 `invalidations_per_frame=21.26`（同一现象，量级一致），而世界内从 frames≈2757
起 `sets_per_frame=0.0`、`hit_rate=1.000`、`invalidations_per_frame=0.00` 一路保持到 10585 帧。也就是说
descriptor 侧的稳态 churn 已经不存在，剩下的全在加载期。

#### 加载期那批 churn 是什么（2026-10-02 实测）

上表"启动 / 资源加载"那行的"一次性资源加载摊在几秒里"当时是**推断**——因为身份那一栏一直是 `-`。补上
`retired_texture`、`partial_clears` 与兜底身份后，同一台设备（bundle `3fcb594`）的报告第一次答出了身份：

```text
frames=111 ... sets_per_frame=29.6 hit_rate=0.062 invalidations_per_frame=29.11
  binds_per_frame=2.7 pushes_per_frame=31.6 retired_buffer=0.21
  retired_view=29.01 retired_texture=29.01 partial_clears=0.0
  top_retired_view=[unlabeled 16x16 RGBA8_UNORM mips=1 layers=1 usage=0x5]=2266,
                   [unlabeled 8x8 RGBA8_UNORM mips=1 layers=1 usage=0x5]=154,
                   [unlabeled 32x32 RGBA8_UNORM mips=1 layers=1 usage=0x5]=153
```

- `retired_texture` 与 `retired_view` **逐位相等**：每张纹理恰好一个 view，两者同生共死——不是"只有 view
  在换"。
- `partial_clears=0.0`：`clearColorAndDepthTextures` 一次都没被调，**这批 churn 与 LavaFlow 无关**（这正是
  那个计数器存在的意义——用数字排除，而不是通读调用图）。
- `usage=0x5`（`COPY_DST|TEXTURE_BINDING`）、`RGBA8_UNORM`、`mips=1`、`layers=1`、尺寸取自源 PNG：这一组
  参数与 `ReloadableTexture.doLoad` 的字节码**逐项吻合**（`iconst_5`、`RGBA8_UNORM`、
  `NativeImage.getWidth/getHeight`、`iconst_1`、`iconst_1`），而该方法正是**先 `close()` 旧的再建新的**，
  即测到的"先退役再新建"。`SpriteContents$AnimatedTexture` 在同一位置传 `layers = byMipLevel.length`
  （16×16 会是 5），被 `layers=1` 排除；`FontTexture` 与 `PalettedTextureManager$AtlasTexture` 则分别是
  256×256 与 512×512，尺寸对不上。
- 16×16 占 top-3 的绝大多数，正是方块/物品 PNG 的标准尺寸；整个加载窗口约 3200 张，对应"每份纹理资源
  一张"，而资源加载被摊到各帧上，于是表现为 ~29 张/帧而非瞬时一批。

结论：加载期的 view 与 descriptor churn 是 **Minecraft 重载纹理资源**造成的，随加载结束归零（后续每份
报告都是 `retired_view=0.00`、`retired_texture=0.00`），既不是泄漏，也不该由 LavaFlow 回收。注意
`top_retired_view` 一次只列前 3 名，top-3 之外还有约 20% 未列出。

#### 按名字确认（2026-10-02 第二轮，bundle `7f1f48a`）

label 修复上线后，同一台设备的加载期身份从"形状"变成了真实资源名：

```text
frames=132 ... retired_view=24.39 retired_texture=24.39 partial_clears=0.0
top_retired_view=minecraft:missingno=12, minecraft:item/cave_spider_spawn_egg=1,
                 minecraft:block/sniffer_egg_very_cracked_bottom=1
```

逐张 PNG 的资源名（`block/…`、`item/…`），绝大多数恰好 1 次——与上一轮"字节码逐项吻合
`ReloadableTexture.doLoad`"一致，归属由推断变成点名。`minecraft:missingno`（缺失贴图占位）是唯一出现
多次的身份（12 次）。这一轮也暴露了呈现问题：整个区间约 3200 次退役而 top-3 只列出 14 个，因为分布是平的；
`(distinct=N)` 就是为此加的——"2589 个不同身份、各一次"一句话说清"每份资源一张"，top-3 的计数说不清。

#### `partial_clears` 抓到了我们自己路径上的一个来源

同一轮里 `partial_clears` 第一次非零，出现在打开物品栏前后（frames 9629~10663）：

```text
frames=10110 ... retired_view=2.00 invalidations_per_frame=0.00 partial_clears=1.0
top_retired_view=UI items atlas=481, UI items atlas depth=481
```

`partial_clears × 2 == retired_view` 逐位成立，身份是 `UI items atlas` / `UI items atlas depth`：物品栏的
`GuiItemAtlas` 每次重建都清一次 color+depth，而 `clearColorAndDepthTextures` 每次调用正是造两个临时 view
（`finally` 里销毁）——所以这两个 view 是**我们自己**造的，不是 Minecraft 的。代价有限：`invalidations_per_frame
= 0.00`（完全不碰 descriptor 缓存），速率 ≤1 次清屏/帧，只在图集重建时发生。这一条同样是"用数字说清"而不是
"读调用图猜"。

## 在 Fabric 上安装

1. 将 `build/libs/lavaflow-26.4-0.1.1-rc.jar` 复制到 Minecraft 26.4 实例的 `mods` 目录。
2. 选择 Vulkan 作为实例的图形后端。
3. 使用 Java 25 启动 Minecraft。

Sodium 为可选依赖，装上可启用 LavaFlow 上的 Vulkan 地形渲染路径。

对于 Android 上的 FCL，典型的模组路径为：

```text
/storage/emulated/0/FCL/.minecraft/versions/26.4-Fabric/mods/
```

具体实例目录可能因启动器配置而异。

## 已知限制

- **移动端无法运行验证层**：Android 的 FCL 环境里没有验证层，也没有 `VK_EXT_debug_utils`，因此 `lavaflow.validation` 在手机上只能打印两条 WARNING（见"验证与诊断"）。Mali 专属问题目前只能靠真机日志与桌面上的 `lavaflow.baselineDevice` 夹逼。
- **wireframe 管线会被跳过**：设备不支持非 solid fill mode 时，需要线框填充的管线（如 `minecraft:pipeline/wireframe`）无法创建；LavaFlow 会记录错误并跳过它们，游戏其余部分继续运行。这属于设计内行为，不是缺陷。
- **AsyncParticles 需靠 mixin 兜底**：AsyncParticles 会因自身名字判断而把 LavaFlow 的设备强转成 Mojang 的 `VulkanDevice`，该转换必然失败且发生在静态初始化器里（会拖垮整个游戏）。`AsyncParticlesVulkanBackendMixin` 拦截 `getVkCaps` 并返回其 `VkCommands.Unsupported`，AsyncParticles 随之走 CPU 粒子路径，永远走不到那句强转。
- **GPU 粒子加速不可用的原因是结构性的，与版本或扩展能力无关**：AsyncParticles 的 Vulkan 渲染器要的不是裸 `VkDevice`，而是一个 Mojang `VulkanDevice` 包装对象（`vkDevice()`、`createCommandEncoder()`，其内部类还继承 `VulkanGpuBuffer`）。LavaFlow 的后端是另一套实现，只实现 `GpuDeviceBackend`，拿不出这个对象。因此即使设备支持 Vulkan 1.4 与全部可选扩展，该路径同样走不通。（曾按 Mali-G76 的 Vulkan 1.1 归因于能力不足，那是不对的：在 `device 1.4.x` 的设备上 AsyncParticles 会按 `apiVersion >= 1.3` 直接置 `pushDescriptor`/`synchronization2` 为真，反而会尝试启用。）
- **Vitrail Shaders 声明为不兼容（`breaks`）**：Vitrail 是把 OptiFine 格式的包跑在游戏自己的 Vulkan 后端上的光影引擎，它的引擎写的是那个后端的**类**，不是设备门面：`VulkanBackendMixin` 包住 `VulkanBackend.createDevice(...)` 申请包需要的设备特性（`vertexPipelineStoresAndAtomics`、`shaderStorageImageExtendedFormats`、`independentBlend`、`geometryShader`、16/8 位算术），其余从 `VulkanRenderPass`、`VulkanDevice`、`VulkanCommandEncoder`、`VulkanGpuTextureView` 取裸句柄。LavaFlow 注册的是自己的 `GpuDeviceBackend`，这些对象一个都不存在，所以 Vitrail 在这条后端上只有两种结局：半开着画（翻译后的着色器带着它自己的 `OfGlobals` uniform 块，填它的那段代码在永不执行的原生路径上，第一次绘制就在空槽上抛 `Missing uniform OfGlobals`，`pushDescriptors` ← Sodium 的 `VKIndirectDrawBatch.draw`）或者干脆不画。`fabric.mod.json` 用 `breaks` 声明了这个组合——**硬失败**：装了 Vitrail 再启动会被加载器直接拒绝并给出原因，而不是进游戏后才看到半幅画面或一次崩溃。不用 `conflicts`（只警告）是因为它的结果恰好是能玩、但画面是错的。结构分析依据 vitrail v0.13.0-beta。
- **Iris Shaders 声明为不兼容（`breaks`）**：Iris 1.12.4 起带了 Vulkan 路径，但它写的是 Mojang 后端的具体类：`Iris.initializeRenderBackend` 第一件事就是把 `RenderSystem` 的设备投射成 `com.mojang.renderpearl.backend.vulkan.VulkanDevice`。LavaFlow 提供的是 `dev.lavaflow.minecraft.vulkan.LavaFlowDevice`，投射当场 `ClassCastException`，游戏在初始化阶段直接退出（实测 2026-12-12，iris 1.12.4+mc26.4，`ClassCastException: class dev.lavaflow.minecraft.vulkan.LavaFlowDevice cannot be cast to class com.mojang.renderpearl.backend.vulkan.VulkanDevice` @ `Iris.java:680`）。这与 Vitrail 是同一类问题：光影引擎要的是后端内部对象，不是 `GpuDeviceBackend` 门面。Iris 1.11.x 及更早只支持 OpenGL，同样跑不到这条后端上，所以 `breaks` 声明为 `*` 覆盖全部版本。要修复只能由 Iris 侧把硬投射换成接口判断——在我们这侧无法兼容。着色器请走 Vitrail（在游戏自己的 Vulkan 后端上，与 LavaFlow 互斥）或等待 Iris 提供后端抽象。
- **部分 mixin 属于诊断代码**：`FramerateLimitMixin` 与 `FrameStatsMixin` 由系统属性门控；`TextureAtlasMaxSizeFallbackMixin` 仅在图集尺寸上报为非正值时介入并记一条 WARN，实测该分支未触发。
- **OIT 在 PanVK 上会崩（驱动侧）**：开启顺序无关透明后，驱动在 `vkCmdNextSubpass` 内部段错误（`libvulkan_panfrost.so` 的 `end_subpass`）。OIT 必然要多子通道渲染通道，这是 PanVK 的多子通道缺陷。**原版 Vulkan 后端同样崩**，非 LavaFlow 引入；在驱动修好前 OIT 必须保持关闭。
- **`LavaFlowShaderc.compile()` 已无调用者**：着色器编译归前端后，该类只剩定位 shaderc 动态库的作用。

- **Mali-G76 上出现过一次驱动侧原生崩溃**：渲染线程在驱动的 `vkUpdateDescriptorSets` 里 SIGSEGV，
  进程直接死。缺陷已定位并修复，重加后真机两轮复测未见崩溃；机制、证据与仍未证明的部分，见「状态 → 一次未解释的驱动崩溃」。

## 后续可做

### 让 AsyncParticles 在 LavaFlow 上启用 GPU 粒子

**结论：可行，但不是 mixin 能解决的，需要自己实现一个渲染器。**

**为什么 patch AsyncParticles 自身的 Vulkan 路径走不通**（三处都是结构性的，不是命名或版本问题）：

1. **`checkcast` 不可能通过。** `com.mojang.renderpearl.backend.vulkan.VulkanDevice` 是 `public class`（且 `implements GpuDeviceBackend`），不是接口；而 `LavaFlowDevice` 的父类已是 `Object`。mixin 能追加接口，不能改父类，所以 `((VulkanDevice) device.backend)` 永远会抛。
2. **即便通过，需要的也不只是 `VkDevice`。** AsyncParticles 绑定的是 Mojang 后端对象上的一整套：`vulkanDevice.createCommandEncoder()` 返回 Mojang 的 `VulkanCommandEncoder`，还要读它的 `currentSubmitIndex` 字段；其 `SubmitSlot$1` 更是直接 `extends VulkanGpuBuffer`。
3. **造一个 `VulkanDevice` 需要 Mojang 整套后端初始化。** 构造器要 `VulkanInstance`、`VulkanPhysicalDevice`、`FeatureSet`、`CheckpointExtension`——正是 LavaFlow 立项时绕开的那部分。在 LavaFlow 上重建它，等于放弃 LavaFlow 的前提。

（另有一处不匹配：Mojang 后端用 VMA 分配器，LavaFlow 用 `vkAllocateMemory` 自行管理，而 AsyncParticles 是按 Mojang 侧约定写的。）

**真口子**：`GpuParticleBehavior.createRenderer()` 是 public，返回公开接口 `IParticleRenderer`（13 个方法）。拦它返回一个 LavaFlow 原生实现，比碰 AsyncParticles 的 Vulkan 内部可靠得多——不依赖任何反射，也不受其内部改名影响。

| 需要的东西 | 现状 |
| --- | --- |
| `VkDevice` / 队列 | LavaFlow 已有 |
| 内存分配 | 已有（`findMemoryType` + `vkAllocateMemory`） |
| 命令缓冲录制 | 已有（`LavaFlowCommandEncoder`） |
| compute 管线、描述符集、SPIR-V 加载 | 需新写；AsyncParticles 的 `VkCompParticleRenderer` 可直接作蓝本（一个主类 + 两个 slot 嵌套类） |
| 与 LavaFlow 帧的同步 | 需新设计 |

最难的是最后一行：`awaitCompute()` 交出的是 device-local 缓冲区，要能被 LavaFlow 的渲染管线**直接消费**——即 LavaFlow 需要接受外部创建的顶点缓冲。AsyncParticles 原实现是把结果交给 MC 自己的渲染器去画，换到 LavaFlow 上等于新设计一条路。

**工作量**：数天到一周量级。

**注意**：无论是否实现上述渲染器，`AsyncParticlesVulkanBackendMixin` 的守卫都必须保留——它拦的 `Backends.getVkCaps` 在静态初始化器里，与用哪个粒子渲染器无关。

*以上依据 AsyncParticles 26.3.2.0-alpha.3+26.3 与 26.3 的 `VulkanDevice` 字节码核对。*

### 原样透传 `VK_EXT_multi_draw`

PanVK 上 Sodium 走的是 indirect 降级路径。若驱动将来给出 `VK_EXT_multi_draw`，`multiDrawIndexed` 收到的记录可以**原样透传**成一条 `vkCmdDrawMultiIndexedEXT`，打包层也就可以退休。现在这台设备的 167 个扩展里没有它，所以这条路只能挂着。

### `LavaFlowTransientMemory` 的 16 MiB 块只增不减

块按需增长后不再释放，长期游玩的内存曲线是单调的。32 区块那局看得到上传量很小（`upKB=0～36`），但块本身仍占着；要不要加空闲回收，取决于下一步有没有真机上更长时间的观测。

### 让 Vitrail 在 LavaFlow 上绘制

不只是"删掉 `breaks` 声明"。Vitrail 的引擎要的是原生后端的对象，而不是设备门面：申请设备特性靠包住 `VulkanBackend.createDevice(...)`，取命令缓冲靠 `VulkanCommandEncoder`，写描述符靠手写 `VkWriteDescriptorSet`（`PackCompute.pushDescriptors`），读纹理靠 `VulkanGpuTextureView`。这些都在 LavaFlow 只实现 `GpuDeviceBackend` 的边界之外，与 AsyncParticles 的 GPU 粒子一样是结构性的，不是版本或扩展能力问题。要让包真在这里绘制，等于把这套内部对象重新提供出来——那是另一个项目，不是一条兼容声明。

### 通道合并（Main 与手持物品）：不可行

**结论：不可行，而且不是参数或判据的问题。** 2026-12-07 在 Mali-G76 上实测三次，全部失败，失败原因是规范级的。

**想省的是什么**：手持物品通道每帧 1.0～1.1ms，里面几乎没有绘制（一笔），成本全在 1080p 颜色的 load + store（8.3MB 读 + 8.3MB 写）和深度的重新载入。合进前一份 Main 通道，这份搬运就整个消失。

**为什么合不了**：合并要求两份通道之间不存在任何"只能录在渲染通道之外"的命令。而这段间隔里每帧必然路过其中至少一条：

| 命令 | 为什么在这段里 | 规范限制 |
| --- | --- | --- |
| `vkCmdCopyBuffer` | 手持物品的顶点/间接参数本帧拷进目标缓冲 | `VUID-vkCmdCopyBuffer-renderpass` |
| `vkCmdBlitImage` | 画面合到交换链 | `VUID-vkCmdBlitImage-renderpass` |
| `vkCmdResetQueryPool` | MC 自己的分段计时 | 重置查询池只许在通道外 |

三份日志的证据完全一致：`[copy]` 走 CPU 直写 0 次（说明不是拷贝的问题，因为那条路径根本没命中）、`合成一个通道` 0 次、每次都是 `(no pending)->Item in hand`——上游 Main 的结束确实被推迟了，但撑不到手持物品。

**强行推迟的代价**：把上面这些命令录进还开着的通道。真机不开验证层，驱动不报错，表现为**整帧花屏加 `p99` 从 15ms 跳到 427ms**。所以这条路不能靠"再加一条保护"补救——堵掉一类只会露出下一类。

**存档**：整条实验在 `archive/merge-main-hand-attempt`（`c51e438`），未进任何主线。主线的通道合并机制（`closePassForMerge` / `resumeIntoPass`）保留但白名单为空，等于关闭。

### 进世界头 40 秒的卡顿：Minecraft 自己的，不是后端

**结论：不是后端问题，四条可能都已量过并排除。** 2026-12-07/08 在 Mali-G76（Exynos 980）上反复实测。

**症状**：进存档后 20～30 秒只有 12～20 fps，期间出现过 3498ms、2779ms 的单帧。

**量法**：`-Dlavaflow.frameStats=true` 的五秒汇总，加上三条一次性诊断行 `[lavaflow:hot]` / `[lavaflow:pipe]` / `[lavaflow:map]`，以及一次临时加过的上传记账（`write` / `copyToBuffer` / `copyBufferToTexture` 各计次数、字节、主机耗时）。

**读数与归属**：

| 观察 | 数值 | 说明 |
| --- | --- | --- |
| 慢帧期间 `gpu` | 16～31ms | 显卡没在等，主机在等 |
| 同一窗口 `p50` | 52～80ms | 与 `gpu` 差 45～50ms，全是主机侧 |
| `[lavaflow:pipe]` | 0 条 | 没有任何管线编译超过 50ms（含缓存已载入的启动） |
| `[lavaflow:map]` | 15.8 次/帧 | 峰值 16.6，稳定态同值；不是几千次 |
| 上传记账 | 0 次 | `write` / `copyToBuffer` / `copyBufferToTexture` 在进世界期间一次都没被调用 |
| MC 自己的日志 | `Resizing Chunk Sections Command Buffer` 2→16→64→128→256 | 一帧内要画的区块段数量在暴涨 |

上传记账为 0 这件事本身就是结论：区块网格**不经过**后端的写入 API，MC 建好缓冲后自己往里写。所以每帧 `map` 只有十几次、Java 侧（16 次 map + 几千笔 draw 的记账）合计 2～3ms，剩下 45ms 是 MC 的区块网格构建。

**排除掉的四类原因**：

1. **管线编译**——见下节。缓存载入后仍复现 3498ms，且没有一条管线超过 50ms。
2. **后端上传路径**——记账为 0，根本没有走。
3. **每 draw 的 Java 开销**——几千笔 × 约 1µs，2～3ms，与 45ms 差一个数量级。
4. **布局转换 / 屏障**——进世界时 `passes` 8～10、`splits` ≈ 0，与稳定态同量级（稳定态 15.9 次屏障/帧跑 212fps）。

**顺手修掉的一个真 bug**（与卡顿无关，但同期发现）：布局转换在入队之后、屏障发出之前，纹理可能已被关闭（切画质、关世界、单测回收阶段都是这个形状），于是 `vkCmdPipelineBarrier` 引用失效的 `VkImage`，验证层报 `Invalid VkImage Object`。26.2 的 CI 从 2026-11-29 起就红在这两条单测上。三个分支都已补判断（入口一处、两条队列的 flush 各一处）。

**关于磁盘持久化的 `VkPipelineCache`**：已实现并默认开启（`-Dlavaflow.pipelineCache=false` 关闭，文件 `lavaflow-pipeline-cache.bin`，相对游戏目录）。本机实测**没有可测收益**——载入缓存后的启动里没有任何一条管线编译超过 50ms，进世界的卡顿分毫未减。保留的理由是代价只有一个约 160KB 的文件，而对"把编译推迟到首次绘制"的驱动有意义。它同样**不会缩短启动到主菜单的时间**：那 24 秒里 16 秒是模组加载、1 秒是后端建设备、6 秒是字体/图集/声音。

**给后来者的一条坑**：`[lavaflow:map]` / `[lavaflow:pipe]` 这类"窗口增量"必须在 `updateReportBaselines()` **之前**取差值。那一调用会把所有基准推平，之后再比永远是 0——这两条诊断第一版就是这么静默失效的。


## 三条分支的同步边界

三条分支适配三个不同的 Minecraft 版本，**没有共同祖先**，代码差异来自游戏接口的不同，不是谁落后于谁。

| 能力 | `26.4` | `26.3` | `26.2` | 说明 |
| --- | --- | --- | --- | --- |
| 磁盘持久化的 `VkPipelineCache` | 有 | 有 | 有 | 默认开，`-Dlavaflow.pipelineCache=false` 关 |
| `map()` 零分配 | 有 | 有 | 有 | 去掉每次 map 的 `AtomicBoolean`/lambda/`duplicate()` |
| 屏障跳过已销毁的纹理 | 有 | 有 | 有 | 修的是切画质、关世界时引用失效 `VkImage` |
| 采样纹理集合缓存 | 有 | 有 | 无此结构 | 26.2 用绑定表 + 通道边界转布局，不做每笔扫描 |
| 通道内屏障快判 | 有 | 无此队列 | 无此队列 | 26.3/26.2 的接口在通道外就把转换发掉 |
| `[lavaflow:map]` 计数 | 有 | 有 | 有 | 26.4 另有 `[lavaflow:pipe]` 聚合行 |

后两项移不过去不是取舍问题：**26.3/26.2 里没有那段代码**。26.4 之所以多出这两套机制，是因为它要满足
OIT 的正确性——同一条通道里会中途换管线，后换上的管线可能把某张纹理当采样输入读，只扫当前管线声明的
采样槽会漏掉它；而"在通道进行中登记布局转换"也是 26.4 的接口才允许的用法。

## 每 draw 的固定开销（0.1.8）

26.4 的绘制路径上，每笔 draw 原本有两处固定成本：

1. `flushPendingBarriersIn` 外面套着 `MemoryStack.stackPush()`，而它自己第一行就是同样的判空。
   空队列时这笔压栈纯属白花，几千笔 draw 就是几千次。改成先用 `hasPendingBarriersIn()`（只读两个
   字段）判一下，空了连栈都不碰。
2. `pushDescriptors()` 每笔都要遍历当前管线的**全部** uniform 槽、逐个 `instanceof`，只为凑出
   "哪些纹理正被采样"这张表。这张表只在绑定变化时才变，而缓冲切片偏移每笔都换却不影响它。
   改成代计数器：绑定变化才重建。

真机读数（26.4 正式版，未锁帧）：

| | `p50` | `gpu` | fps |
| --- | --- | --- | --- |
| 改前 | 高于 `gpu` | 6.9～7.4ms | ~130 |
| 改后 | **7.46～7.52ms** | **7.28～7.43ms** | ~134 |

CPU 已经压到 GPU 之下。这意味着**继续削 CPU 不会再涨帧**——瓶颈翻到显卡侧了，而显卡侧是地形着色
（`Main` 通道）与后期链（`blur×5`），那是 Minecraft 自己的决定，不是后端能改的。

## 日志：不带 `-D` 参数时会打印什么

没有每帧无条件打印的日志。性能行（`[lavaflow:frame]` / `[hot]` / `[map]` / `[gpu]` / `[draw]`）
全在 `-Dlavaflow.frameStats=true` 后面；其余诊断是"每个标签只打一次"的一次性输出。

一次典型会话（960 行日志里属于本模组的约 55 行）：

| 行 | 条数 | 触发条件 |
| --- | --- | --- |
| `[pass] ...` | 25 | 每个通道标签第一次建通道时一行 |
| `[bind] ...` | 28 | 每条管线第一次绑定时一行 |
| `[split] ...` | 1 | 通道被拆时 |
| `[cache] ...` | 2 | 进程启动/退出各一行 |
| `[pipe] ... 编译耗时` | 0～8 | 单条管线编译超过 50ms（首次启动、换画质设置时才有） |

真机上那 8 条 `[pipe]` 出现在新实例第一次启动——`lavaflow-pipeline-cache.bin` 还不存在，全部重编。
第二次启动应当消失；如果还在，说明缓存没被用上或画质设置变了。

## 状态

LavaFlow 是实验性软件。渲染正确性与性能已在有限的桌面与 ARM64 设备上测试，但 Vulkan 驱动差异可能暴露设备特定问题。测试新构建时请保留一个已知可用的 JAR。

### 已实测环境

以下环境已完整运行（主菜单、资源重载、进入世界、Sodium 地形渲染）：

| 项 | 值 |
| --- | --- |
| 设备 | vivo PD1962（Exynos 980） |
| GPU | ARM Mali-G76，Vulkan 1.1.108，驱动 19.0.0 |
| 设备扩展 | 仅 `VK_KHR_swapchain` |
| 全部可选能力 | 均为 false（dynamic rendering / push descriptors / multi-draw indirect / 非 solid fill / 顶点属性除数） |
| 环境 | FCL 1.3.3.2，Java 25，Android 10（SDK 29） |
| 模组 | Fabric Loader 0.19.5，Sodium 0.9.2+mc26.3 |

第二台设备走的是**没有 Sodium** 的路径（`0.1.3-alpha (964c9f0)`），覆盖到的是原版云的绘制与 vanilla 的透明度阶段：

| 项 | 值 |
| --- | --- |
| 设备 | vivo PD2284（天玑 8100 / MT6896Z） |
| GPU | ARM Mali-G610 MC6，Vulkan 1.1.177，驱动 32.1.0 |
| 环境 | FCL 1.3.3.7，Java 25，Android 15（SDK 35） |
| 模组 | Fabric Loader 0.19.5，**无 Sodium**（只有 LavaFlow 一个模组） |
| 结果 | 0.1.3-alpha 上进入世界约 1 秒后崩溃（已定位并修复，见下）；关闭云渲染即可进入世界 |

第三组数据来自**外挂驱动**（同一台 Exynos 980，换成 Panfrost / PanVK），它同时是"能用上现代特性"的对照：

| 项 | 值 |
| --- | --- |
| 驱动 | Mesa 27.0.0-devel（PanVK），`device 1.3.368`，167 个扩展 |
| 关键能力 | `multiDrawIndirect=true`、`maxDrawIndirectCount=65535`、`pushDescriptors`、`fillModeNonSolid`、`vertexAttributeDivisor`，含 `VK_KHR_synchronization2` 与 `VK_KHR_dynamic_rendering` |
| 缺的能力 | 队列不报时间戳（`gpu=-`）；**没有 `VK_EXT_multi_draw`** |
| 结果 | 动态渲染 34.4 fps / 29.1 ms；旧版通道 32.7 fps / 30.6 ms；与原版后端持平 |

这套驱动上 Sodium 会把地形从"交错直接多绘制"降级成 indirect（缺 `VK_EXT_multi_draw`），因此每帧能看到 469（8 区块）到 1521（32 区块）条 indirect 记录——`packMultiDraw` 打包的正是这批降级记录。

它是目前**唯一**走到"原版云渲染 + 空顶点缓冲"那条路径的设备，也因此抓到了下面那个崩溃。

该设备会走 LavaFlow 的**全部回退路径**（旧版渲染通道、descriptor-set 而非 push descriptor、逐条 `vkCmdDrawIndexed` 而非 multi-draw），因此这些路径已有真机覆盖。尚未覆盖的是桌面驱动，以及具备上述可选能力的设备。 资源重载（连续三轮）在该设备上跑通，管线关闭→描述符集失效的路径每轮都会走到。

同一个 JAR（`0.1.0-alpha (64e8b68)`）后来在这台设备上又跑过一轮，JVM 参数带 `-Dlavaflow.validation=true`：
结果证实移动端无法启用验证层（日志里只有那两条 WARNING），其余表现一致——启动、建世界、渲染、退出码 0，无崩溃。

### 一次未解释的驱动崩溃（Mali-G76）

**现象**：渲染线程在**刚进入世界后的 lightmap 绘制**里，于驱动的 `vkUpdateDescriptorSets` 内部触发
`libGLES_mali.so` 原生崩溃（Java 层无异常，进程直接死）。当时构建里含一处"复用 descriptor 写入结构体"
的改动（`4c308d5`：把 `calloc` 出的 `VkWriteDescriptorSet` 与 info 结构体换成跨帧复用的堆缓冲）。

**当时的处置与它的漏洞**：`20485cb` 把它撤掉了（26.2 对齐于 `dc20fed`）。撤销后同一设备连续多轮运行干净，
其中包括一轮**反复进出世界 12 次、20888 帧**的压力测试——而"进出世界"正是崩溃发生的那个时刻。当时复读代码
得出的结论是"该改动与崩溃没有可解释的因果"：两版交给驱动的**字段**完全一致，每次 push 都重设
`sType / dstSet / dstBinding / dstArrayElement / descriptorCount / descriptorType`，未被该 entry 类型使用
的联合成员两版都是 NULL。

**那份分析有个盲点：它只比较了每个 entry 写了哪些字段，没有比较"告诉驱动要读几条"。**

**成因（2026-10-02 找到，已在本层证明）**：`WriteScratch.writes(count)` 只按 `capacity` 决定是否重建，
**从不调整 limit**；而 LWJGL 把 buffer 的 `remaining()` 当作 `descriptorWriteCount`
（`vkUpdateDescriptorSets` 的字节码里就是 `invokestatic Checks.remainingSafe(CustomBuffer)`），调用点又是把
整个 buffer 直接交给它。于是**一旦某次推入的条数少于此前的高水位，驱动被告知要读的条数就是那个高水位**——
多出来的槽位里是上一次 push 留下的 `dstSet` 与 buffer/image 句柄，可能指向早已销毁的对象。这解释了崩溃的
全部特征：概率性（取决于各次 push 条数的先后序列）、发生在刚进入世界时（各 pass 的条数在此变化）、崩在
驱动读取写入结构体的那一刻。

**证实方式**：在未修复的那版上，`WriteScratchTest.theDriverIsToldTheCurrentEntryCount` 直接失败：

```text
a push of 3 entries must tell the driver to read 3 ==> expected: <3> but was: <8>
```

先推 8 条、再推 3 条，驱动会去读 8 条。原来的用例断言的是 `capacity()`（"装得下"）——这在计数对不对的
情况下都成立，所以抓不到它。

**现状**：该改动**已重加**（反向应用 `20485cb`），并把 `writes(count)` 改成让 `remaining()` 等于本次的 entry
数；`WriteScratchTest` 补了两条用例，分别钉住"驱动被告知读几条"与"收缩后陈旧槽位仍在、只有计数把它挡在
外面"（正是这道题的两半）。修复后 5 条用例全过。

**重加后的复测（2026-10-02，构建 `9d02f08`，同一台设备）**：两轮各反复进出世界——第一轮 7 次、18,681
帧，第二轮 12 次、2,424 帧，**合计 19 次进出世界、约 21,100 帧，均正常退出（exit 0），无崩溃**。而"进出世界"
正是当年崩溃发生的时刻，19 次也已经超过当初判 B 有罪时那轮 12 次 / 20,888 帧的压力测试。

这仍然只是**未再现**，不是"已排除"——当年同一构建就先跑过一整场、之后才崩，所以"跑过没崩"这条证据本身很弱。
它的价值不在于次数够多，而在于修复针对的是一个**被用例钉住的缺陷**：复测结果与"那就是成因"相符，而不是
"把可疑代码拿掉之后碰巧没事"。

**仍未被证明的部分**：这里证明的是一个**本层的缺陷**，并没有在真机上复现出崩溃——所以"它就是那次的成因"
仍是推断，只是现在有了可检验的机制。收益也依然很小（实测每帧只省 8~27 次小 `calloc`，量级见
`pushes_per_frame`），所以若它再现，首选就是把它再撤掉。

处置：

- **若再现**：保留完整日志（尤其是崩溃前那几帧的上下文），并直接 revert 掉这次重加。注意崩溃是概率性的——
  一次干净运行不构成反证（当年同一构建就是先跑过一整场、之后才崩）。
- 剩余可疑方向：Mali 驱动自身的问题；以及别的"已销毁句柄仍被写进 descriptor"的路径。后者正是验证层能抓的，
  但 `buildWrites` 这条路径本地的设备用例**仍未覆盖**（见「验证与诊断」）。

### 云渲染的空顶点缓冲与 Mali-G610 的 SIGSEGV（0.1.3-alpha 崩溃，已定位并修复）

**现象**：vivo PD2284（天玑 8100，Mali-G610 MC6，驱动 32.1.0，Android 15，FCL 1.3.3.7）在
`0.1.3-alpha (964c9f0)` 上，进入世界约 1 秒后进程死亡，Java 层无异常。hs_err 的 `Problematic frame` 是
`libGLES_mali.so+0x1664004`，`siginfo` 为 `SIGSEGV / SEGV_MAPERR`，`si_addr=0x20`，寄存器 `R1=0`。

Java 栈把位置指得很准：

```text
GameRenderer.render
→ LevelRenderer.executeClassicTransparency
→ CloudRenderer.render
→ FrontendRenderPass.drawIndexed → LavaFlowRenderPass.drawIndexed
→ pushDescriptors → ensureBegun → vkCmdBindVertexBuffers
```

**成因不是"绑了已销毁的 buffer"，而是"绑了一个空句柄"。** `CloudRenderer.render` 的字节码里那一步是

```text
iconst_0            // slot = 0
aconst_null         // buffer = null
invokeinterface RenderPass.setVertexBuffer
```

云的几何走 `CloudFaces` / `CloudInfo` 两个 storage buffer，顶点槽位它从来不用，于是直接传 `null`。前端这个
`null` 的语义是**"别碰这个 binding"**，不是"绑一个空句柄"：Minecraft 自带的 Vulkan 后端在 `setVertexBuffer`
开头就 `if (buffer == null) return;`（字节码里 `ifnonnull` 之后紧跟 `return`），GL 后端同样跳过不绑。LavaFlow
却把它转成了 `VK_NULL_HANDLE` 交给驱动。

传 null 句柄本身**合法**——`VUID-vkCmdBindVertexBuffers-pBuffers-parameter` 的措辞就是 "valid or
VK_NULL_HANDLE"，`nullDescriptor` 特性只决定着色器能否读到零值——但 Mali 在**录制**这条命令时就解引用了它，
这与"崩在 `vkCmdBindVertexBuffers` 内部、根本还没走到 draw"完全吻合。

**为什么只有这一台崩**：Sodium 会替换云的绘制路径。另一台已实测的 Mali-G76 设备装了 Sodium 0.9.2，从未走到
这里；这台只装 LavaFlow，第一帧画云就撞上了。这也解释了"两台 Mali 设备只有一台崩"。

**修复**：`LavaFlowRenderPass.setVertexBuffer` 遇到 null 直接返回——不往待绑定表里放句柄，也不录命令，与
Minecraft 自带后端的语义一致（0.1.4-alpha 起）。同时新增 report 字段 `vertex_binds_per_frame`（真正录进命令
缓冲的 `vkCmdBindVertexBuffers` 条数），它让"前端要绑、后端没录"这件事在设备日志里可见。

### 顶点绑定的去重（0.1.7-alpha）

设备实测的 92.8 条/帧 `vkCmdBindVertexBuffers` 对应 92.8 次 draw：前端每画一次就把同样的槽位再绑一次。顶点
绑定是**命令缓冲的状态**——通道边界不影响它，我们也不解绑——所以"已经是它了"的请求可以直接丢掉。这跟
`setPipeline`/`setUniform` 是同一个问题，只是答案要问编码器而不是通道：绑定活过了录制它的那一趟，问通道就会
在下一趟白录一次。

计数器照老规矩分两侧：`vertex_bind_calls_per_frame` 记前端的每一次请求（一次不漏），`vertex_rebind_ratio` 是
其中重复的比例，`vertex_binds_per_frame` 才是真录进命令缓冲的条数——只有最后一个允许变小。**注意**：这个去重
对 GPU 受限的场景不产生帧率收益（设备实测 GPU 占帧 98.5%），它清掉的是 CPU 侧"万一哪天是 CPU 顶住"的那部分。

**测试**：`LavaFlowVertexBindElisionTest`（需要设备；断言分两侧，所以既不能多省也不能少省）：

· 对照 A（把去重关掉）：红在 `vertex_rebind_ratio` 的分子——重复请求数从 2 变 0。
· 对照 B（把绑定状态退回"每通道一份"，等价于把状态挂在通道而不是编码器上）：同样红——那正是这个测试存在的
  理由。两次对照都先撞上 repeats 那条断言（它排在最前），录制数的那条只是没走到。

**测试**：`LavaFlowNullVertexBufferTest` 直接驱动真实渲染通道——null slice 之后不得录任何顶点绑定，随后绑一个
真 buffer 必须录一条。第二条是负面对照，否则"没录"对一个从不计数的计数器同样成立。把修复反转回旧行为后，
该用例红在：

```text
null slice 的语义是别碰这个 binding，不是绑一个空句柄 ==> expected: <0> but was: <1>
```

**设备侧绕开**：关闭云渲染即可正常进入世界（已在该设备上确认，与"崩溃点在云的绘制里"一致）。

### 采样纹理的布局：默认只读，`-Dlavaflow.sampledReadOnlyLayout=false` 退回

0.1.7-alpha 里这是个默认关的实验；**0.1.8-alpha 起它成了默认行为**，因为真机验证的结果支持它。

· **默认（`SHADER_READ_ONLY_OPTIMAL`）**：采样纹理停在只读布局。Mali 的建议就是"着色器只读的纹理放这里"
  ——tiler 可以把它保持压缩在显存里；同时 barrier 的作用域从 all-commands 收窄到顶点/片元阶段（编码器里
  `sourceStageForLayout`/`destinationStageForLayout` 的那两个 case）。
· **退回（`-Dlavaflow.sampledReadOnlyLayout=false`）**：回到 `VK_IMAGE_LAYOUT_GENERAL`，即 0.1.6 的行为。
  一个属性、不用重编。该属性**只有显式写 `false` 才生效**，写别的（或根本不写）都是默认的只读布局——这样打错
  字不会悄悄换掉布局。

**凭什么翻默认**：一次真机 Mali-G76 会话开着验证层跑下来，**0 条验证层报错、画面无异常**，而且
`pass_splits_per_frame=0.00`、`barriers_per_frame≈17.4`（与旧日志的 18 相当）——**这个改动预期会坏的那个形态
（纹理在同一帧里既被渲染又被采样，于是多出往返转换）没有出现**。CI 里两条布局也都过一遍冒烟，所以退回那条路
不会变成没人走过的小路。

**还没量到的**：同场景下两个布局的 `gpu_ms` 对照。0.1.7 那次的数字来自另一个世界、另一个分辨率，和 0.1.5 的
基线不能相减。所以要定案就按这个来：**同一个场景、同一个位置各跑一次**（一次默认、一次加 `=false`），比
`gpu_ms`——帧率被上限锁住时不要用 fps 判断。那个退回开关同时也是这个对照的控制组。

### F3 上的 GPU 时间（`lavaflow.debug` 条目）

装了这个模组，F3 上会多出一行自己的 GPU 读数：

```
GPU (LavaFlow): 12.69 ms, 98% of a 12.88 ms frame
```

**比例才是要读的数**：接近 100% 说明 GPU 在顶着这一帧，那么 CPU 侧再省命令也换不来帧率；明显小于 100%
（且帧率没被 60 上限锁住）才是 CPU 受限度。这是 0.1.5 起 `report` 里那个 `gpu_ms` 的同一份数据，只是搬到
眼前——Minecraft 自己那栏 GPU% 来自前端自己 poll 的 timer query，在 Mali 上会算出负数，所以两栏并排放着，
谁不可信一眼可见。

它是一个**独立的调试条目**（`lavaflow:gpu_time`，分类 RENDERER），不是往 Minecraft 那行后面追加的一行：
追加等于写进别人的集合，而那个集合可能已被别的模组换成拒绝写入的实现（固定长度列表在渲染期抛
`UnsupportedOperationException` 是真实发生过的事故），也没法让使用者把这一行关掉。作为条目它出现在调试
选项屏里，可以像其它条目一样开合。

几个实现上的取舍：

· 注册走的是 Minecraft 自己的私有 `register(Identifier, DebugScreenEntry)`（`@Invoker`），和它自己的条目
  同一条路——没有官方口子：`fabric-debug-api-v1` 只管实体调试订阅，`allEntries()` 返回的是
  `Map.copyOf` 副本，`PROFILES` 是 `Map.of` 不可变。
· 默认状态用 `putIfAbsent(IN_OVERLAY)` 加在 `resetStatuses` 末尾：不在 profile 里的 id 状态默认是 NEVER，
  只注册等于看不见；用 `putIfAbsent` 而不是 `put`，是为了不覆盖使用者自己保存的选择（`resetStatuses` 是
  `clear` + `putAll`，保存过的自定义状态会覆盖 profile）。
· 注册与状态写在同处，且**注册失败就不写状态**：重建启用列表时会拿每个启用 id 去 `getEntry()` 查，有状态
  没条目等于在 Minecraft 自己的代码里空指针。这个功能不能把自己变成崩溃源。
· 它单独占一个 `lavaflow-debug.mixins.json`，**`required: false`**：诊断功能不该有能力让游戏启动失败，配置
  真出问题只在日志里留一条警告，那一行不出现而已。
· 数据侧的滚动窗口（120 帧的 GPU 样本与帧间隔）**不看 `lavaflow.frameStats` 开关**：F3 打开时每帧都要有数，
  只在传了 JVM 参数时才存在的读数是"要用的时候恰恰没有"的典型。采样本身是常开的（时间戳每帧本来就在写），
  所以这一行不增加每帧开销。

`tools/check_mixin_targets.py <minecraft-merged-deobf.jar>` 按 javap 核对每个 Minecraft 目标的 `@Mixin`/
`@Inject`/`@Shadow`/`@Accessor`/`@Invoker` 名字与静态形式，外部模组目标按名字跳过；CI 会在构建后跑它。
mixin 目标漂移编译期无感、只有启动时才炸，这个脚本就是为这件事存在的。

## 致谢

- 原始项目：[BZLZHH/LavaFlow](https://github.com/BZLZHH/LavaFlow) —— Vulkan 1.1 后端的设计与实现（NeoForge 版）。
- Fabric 移植：[EternityQwQ/LavaFlow-Fabric](https://github.com/EternityQwQ/LavaFlow-Fabric) —— 将后端移植到 Fabric Loader。
- 本 a11y 分支：[Huangjiang-a11y/LavaFlow-Fabric-a11y](https://github.com/Huangjiang-a11y/LavaFlow-Fabric-a11y) —— 面向移动端 Mali GPU 与第三方模组的 Vulkan 兼容性修复。
- 工具链：[Fabric Loader](https://fabricmc.net/)、[Fabric Loom](https://github.com/FabricMC/fabric-loom)、[LWJGL 3](https://www.lwjgl.org/)。

## 许可证

LavaFlow 依据 [MIT License](LICENSE) 分发。Copyright (c) 2026 BZLZHH。
