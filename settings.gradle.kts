pluginManagement {
    // Fabric 只给 -SNAPSHOT 发插件 marker；固定版本（如 1.19.7）只有模块本身，
    // 没有 net.fabricmc.fabric-loom.gradle.plugin 那条 marker。用 id -> module 的映射绕过 marker。
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "net.fabricmc.fabric-loom") {
                useModule("net.fabricmc:fabric-loom:${requested.version}")
            }
        }
    }
    repositories {
        gradlePluginPortal()
        maven("https://maven.aliyun.com/repository/central")
        maven("https://maven.fabricmc.net")
    }
}
rootProject.name = "lavaflow"
