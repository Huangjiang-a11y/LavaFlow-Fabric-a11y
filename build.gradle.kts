plugins {
    java
    application
    id("net.fabricmc.fabric-loom") version "1.18-SNAPSHOT"
}

group = "dev.lavaflow"
version = "1.0.0-alpha"

val lwjglVersion = "3.4.1"
val lwjglArch = System.getProperty("os.arch").lowercase()
val lwjglNatives = when {
    System.getProperty("os.name").startsWith("Windows") && lwjglArch in setOf("aarch64", "arm64") ->
        "natives-windows-arm64"
    System.getProperty("os.name").startsWith("Windows") -> "natives-windows"
    System.getProperty("os.name").startsWith("Mac") && lwjglArch in setOf("aarch64", "arm64") ->
        "natives-macos-arm64"
    System.getProperty("os.name").startsWith("Mac") -> "natives-macos"
    lwjglArch in setOf("aarch64", "arm64") -> "natives-linux-arm64"
    else -> "natives-linux"
}

repositories {
    mavenCentral()
    maven("https://maven.fabricmc.net/") {
        content {
            includeGroup("net.fabricmc")
        }
    }
    // AsyncParticles 只发布在 Modrinth 的 Maven 上，编译期需要它，守卫才能把 VkCommands.Unsupported
    // 当作类型用而不是按名字反射。
    maven("https://api.modrinth.com/maven") {
        content {
            includeGroup("maven.modrinth")
        }
    }
}

dependencies {
    implementation(platform("org.lwjgl:lwjgl-bom:$lwjglVersion"))
    implementation("org.lwjgl:lwjgl")
    implementation("org.lwjgl:lwjgl-glfw")
    implementation("org.lwjgl:lwjgl-shaderc")
    implementation("org.lwjgl:lwjgl-spvc")
    implementation("org.lwjgl:lwjgl-vma")
    implementation("org.lwjgl:lwjgl-vulkan")
    implementation("org.joml:joml:1.10.8")

    minecraft("com.mojang:minecraft:${property("minecraft_version")}")
    implementation("net.fabricmc:fabric-loader:${property("loader_version")}")

    // 运行时可选、编译期必需。compileOnly 保证 AsyncParticles 不会被打进我们的 jar；测试源集需要它
    // 才能加载提到这个类型的类。
    compileOnly("maven.modrinth:asyncparticles:${property("asyncparticles_version")}")
    testImplementation("maven.modrinth:asyncparticles:${property("asyncparticles_version")}")

    runtimeOnly("org.lwjgl:lwjgl::$lwjglNatives")
    runtimeOnly("org.lwjgl:lwjgl-glfw::$lwjglNatives")
    runtimeOnly("org.lwjgl:lwjgl-shaderc::$lwjglNatives")
    runtimeOnly("org.lwjgl:lwjgl-spvc::$lwjglNatives")
    runtimeOnly("org.lwjgl:lwjgl-vma::$lwjglNatives")
    // jemalloc 是通过依赖图带进来的独立模块（LWJGL 的 VKAllocationCallbacks 会用它），
    // 它的原生 jar 因此不在上面的 runtimeOnly 列表里；缺了它，测试起设备时会报
    // "Failed to locate library: libjemalloc.so"。
    runtimeOnly("org.lwjgl:lwjgl-jemalloc::$lwjglNatives")

    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

application {
    mainClass = "dev.lavaflow.smoke.LavaFlowSmoke"
}

// Signature-only stubs for the Sodium classes the compatibility mixins target. Sodium supplies the
// real classes at runtime, so this output is never packaged.
val sodiumStub by sourceSets.creating {
    java.setSrcDirs(listOf("src/sodiumStub/java"))
    resources.setSrcDirs(emptyList<String>())
    // Loom wires the resolved Minecraft classes (net.minecraft:minecraft-merged-deobf) onto the
    // main sourceSet's compileClasspath, so reusing it gives the stubs the MC types they need.
    // (The `minecraft` configuration itself is a non-resolvable bucket, so it can't be used directly.)
    compileClasspath += configurations.compileClasspath.get()
}

val minecraft by sourceSets.creating {
    java.setSrcDirs(listOf("src/minecraft/java"))
    resources.setSrcDirs(listOf("src/minecraft/resources"))
    resources.srcDir("build/generated/lavaflowVersion")
    compileClasspath += sourceSets.main.get().output + configurations.compileClasspath.get() + sodiumStub.output
    runtimeClasspath += output + compileClasspath
}

/** Runs git and returns its trimmed output, or null when git is missing or the command fails. */
fun gitOutput(vararg args: String): String? = try {
    val process = ProcessBuilder(listOf("git") + args)
        .directory(rootDir).redirectErrorStream(true).start()
    // Read before waiting: a full pipe buffer would deadlock the child.
    val output = process.inputStream.bufferedReader().readText().trim()
    if (process.waitFor() == 0) output.ifEmpty { null } else null
} catch (ignored: Exception) {
    null
}

// Build identity, embedded in the jar and reported by LavaFlowVersion at runtime. The commit is
// recorded because the version alone cannot identify a build: it changes only when someone bumps it,
// so two jars built from different commits are otherwise indistinguishable in a device log, leaving
// file timestamps as the only way to tell them apart.
val buildCommit: String = gitOutput("rev-parse", "--short", "HEAD")?.let { commit ->
    if (gitOutput("status", "--porcelain") == null) commit else "$commit-dirty"
} ?: "unknown"

// Writes the build identity to a classpath resource LavaFlowVersion reads at runtime. Needed
// because FML's transforming classloader never populates java.lang.Package version info from the
// jar manifest, so Package.getImplementationVersion() always returns null for a mod's own classes.
val generateLavaFlowVersion by tasks.registering {
    val outputDir = layout.buildDirectory.dir("generated/lavaflowVersion")
    val outputFile = outputDir.map { it.file("lavaflow-version.txt") }
    inputs.property("version", project.version.toString())
    // Without the commit as an input the task stays up-to-date across commits and keeps embedding
    // whichever revision it happened to run against first.
    inputs.property("commit", buildCommit)
    outputs.dir(outputDir)
    doLast {
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            // Version on the first line, commit on the second; see LavaFlowVersion.
            writeText(project.version.toString() + "\n" + buildCommit + "\n")
        }
    }
}

val modVersion = project.version.toString()

tasks.named<ProcessResources>(minecraft.processResourcesTaskName) {
    dependsOn(generateLavaFlowVersion)
    // 模组版本只有一个来源：项目的 version。启动器读的是 fabric.mod.json 里这一行，它曾经被手写死，
    // 两处走岔时游戏里显示的是一个不存在的版本，而构建照样通过（0.1.7-beta 那次就是这样）。
    //
    // 这里只替换 ${version} 这个字面量，**不要换成 expand()**：Groovy 的模板引擎会把 JSON 字符串里的
    // \n 转义解释成真正的换行，产出的 fabric.mod.json 就不再是合法 JSON 了。
    // filter 是纯字符串替换，不碰转义；形参类型是 Transformer<String?, String>，不是 <String, String>。
    inputs.property("modVersion", modVersion)
    filesMatching("fabric.mod.json") {
        filter(org.gradle.api.Transformer<String?, String> { line -> (line ?: "").replace("\${version}", modVersion) })
    }
}

configurations[minecraft.implementationConfigurationName].extendsFrom(configurations.implementation.get())

loom {
    mods {
        create("lavaflow") {
            sourceSet(sourceSets["minecraft"])
        }
    }
    fabricModJsonPath = file("src/minecraft/resources/fabric.mod.json")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 21
}

tasks.named<JavaCompile>(minecraft.compileJavaTaskName) {
    options.release = 25
}

tasks.named<JavaCompile>(sodiumStub.compileJavaTaskName) {
    options.release = 25
}

tasks.jar {
    from(minecraft.output)
    from("LICENSE") {
        into("META-INF")
    }
    manifest.attributes(
        "Implementation-Title" to "LavaFlow",
        "Implementation-Version" to project.version
    )
}

tasks.test {
    useJUnitPlatform()
}

// 最终产物文件名：模组名-游戏版本名-模组版本名 (例如 lavaflow-26.2-0.1.0-alpha.jar)
val mcVersion = property("minecraft_version").toString()
tasks.withType<org.gradle.jvm.tasks.Jar>().configureEach {
    archiveBaseName.set(rootProject.name)
    archiveAppendix.set(mcVersion)
    archiveVersion.set(project.version.toString())
}

// Tests that exercise classes in the minecraft sourceSet (Blaze3D API on the classpath).
val minecraftTest by sourceSets.creating {
    java.setSrcDirs(listOf("src/minecraft-test/java"))
    resources.setSrcDirs(emptyList<String>())
    compileClasspath += minecraft.output + minecraft.runtimeClasspath
    runtimeClasspath += output + minecraft.output + minecraft.runtimeClasspath
}

configurations[minecraftTest.implementationConfigurationName]
    .extendsFrom(configurations.testImplementation.get())
// 测试要真的起设备、开窗口，就必须能加载 LWJGL 的原生库——而 main 把原生库声明为 runtimeOnly，
// minecraft 源集只从 main 继承了 implementation，于是这些 jar 根本不在测试的 classpath 上。
// 少了它们，LavaFlowVulkanContextTest 会在创建上下文时抛 UnsatisfiedLinkError；而这个失败还
// 很容易被掩盖：只要 java.io.tmpdir 里留着别处解压过的同版本原生库，LWJGL 就会复用，
// 测试于是"通过"而实际缺东西——本仓库就在本地为此多绿了一轮。
configurations[minecraftTest.runtimeOnlyConfigurationName]
    .extendsFrom(configurations.testRuntimeOnly.get(), configurations.runtimeOnly.get())

tasks.named<JavaCompile>(minecraftTest.compileJavaTaskName) {
    options.release = 25
}

tasks.register<Test>("minecraftTest") {
    description = "Runs unit tests for classes that depend on the Minecraft sourceSet"
    group = "verification"
    testClassesDirs = minecraftTest.output.classesDirs
    classpath = minecraftTest.runtimeClasspath
    useJUnitPlatform()
    // 与 26.3 同步：退役计数由系统属性门控，且类加载时只读一次，只能在这里给——
    // 少了它，读计数的断言恒为 0 而空过。
    systemProperty("lavaflow.frameStats", "true")
}

tasks.named("check") {
    dependsOn("minecraftTest")
}
