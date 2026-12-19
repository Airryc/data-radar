import java.io.File
import java.util.Properties

plugins {
    id("com.android.library")
}

/** 插件展示元信息单一来源：BuildConfig 与打包 manifest 都从这里派生。 */
val radarName = "Data Radar"
val radarTagline = "通用数据检索 · 结果仅供参考"
val radarDescription =
    "通用数据检索插件：支持发现 CMS 点播接口、M3U/TXT 直播频道表、XMLTV 节目单等通用数据地址。结果来自公开网络，仅供参考，请自行判断可用性与合规性。"

fun buildConfigString(raw: String): String =
    "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/** 插件版本，取自本工程 gradle.properties 的 radarVersion（升级插件只改那一处）。 */
val radarVersion: String = (findProperty("radarVersion") as? String)
    ?.takeIf { it.isNotBlank() }
    ?: error("radar-plugin/gradle.properties 缺少 radarVersion，无法打包扩展")

// 插件实现工程：独立于宿主 :app 构建，不打进宿主 APK。
// 编译只依赖宿主的扩展契约 :ext-api；运行时由宿主扩展加载器用独立 ClassLoader 实例化。
// 宿主不内置本插件的任何名称 / 简介 / 链接 / 设置项，全部展示信息由下面写的 manifest.json 自描述。
android {
    namespace = "com.lingying.lingying_tv.extradar"
    compileSdk = 37

    defaultConfig {
        minSdk = 24
        buildConfigField("String", "RADAR_VERSION", "\"$radarVersion\"")
        buildConfigField("String", "RADAR_NAME", buildConfigString(radarName))
        buildConfigField("String", "RADAR_TAGLINE", buildConfigString(radarTagline))
        buildConfigField("String", "RADAR_DESCRIPTION", buildConfigString(radarDescription))
    }
    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(project(":ext-api"))
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

// ── 外置插件分发包 ──────────────────────────────────────────────────────────
// 产物：`build/outputs/ext/data.radar-<radarVersion>.zip`
// 包内：`manifest.json` + `classes.dex`（构建侧 D8 把 .class 转成 dex）。
// 宿主用 DexClassLoader 读这个 zip，反射实例化 manifest 声明的入口类。

/** Android SDK：优先本仓库 local.properties 的 sdk.dir，其次 ANDROID_HOME / ANDROID_SDK_ROOT，不写死本机路径。 */
val sdkDir: File = run {
    val props = Properties()
    val localProps = rootProject.file("local.properties")
    if (localProps.isFile) props.load(localProps.inputStream())
    val candidates = listOfNotNull(
        props.getProperty("sdk.dir"),
        System.getenv("ANDROID_HOME"),
        System.getenv("ANDROID_SDK_ROOT"),
    ).map { it.trim() }.filter { it.isNotEmpty() }
    candidates.asSequence()
        .map { File(it) }
        .firstOrNull { File(it, "platforms").isDirectory && File(it, "build-tools").isDirectory }
        ?: error("未找到 Android SDK：请在 radar-plugin/local.properties 写 sdk.dir，或设置 ANDROID_HOME / ANDROID_SDK_ROOT")
}
val preferredBuildToolsVersion = "37.0.0"
val d8Jar: File = File(sdkDir, "build-tools/$preferredBuildToolsVersion/lib/d8.jar").takeIf { it.isFile }
    ?: File(sdkDir, "build-tools").listFiles().orEmpty()
        .sortedByDescending { it.name }
        .map { File(it, "lib/d8.jar") }
        .firstOrNull { it.isFile }
    ?: error("Android SDK 缺少 build-tools d8.jar，请安装 Android SDK Build-Tools")
val androidJar: File = listOf("android-37.1", "android-37")
    .map { File(sdkDir, "platforms/$it/android.jar") }
    .firstOrNull { it.isFile }
    ?: File(sdkDir, "platforms").listFiles().orEmpty()
        .sortedByDescending { it.name }
        .map { File(it, "android.jar") }
        .firstOrNull { it.isFile }
    ?: error("Android SDK 缺少 platform android.jar，请安装 Android SDK Platform（compileSdk 37）")

val radarClassesJar =
    layout.buildDirectory.file("intermediates/compile_library_classes_jar/debug/bundleLibCompileToJarDebug/classes.jar")
val apiClassesJar =
    project(":ext-api").layout.buildDirectory.file("intermediates/compile_library_classes_jar/debug/bundleLibCompileToJarDebug/classes.jar")

val extStaging = layout.buildDirectory.dir("ext-staging")

/** D8：把本模块 + 契约模块的 .class 编成 classes.dex，落到暂存目录。 */
val d8ExtRadar by tasks.registering(Exec::class) {
    group = "extension"
    dependsOn(":ext-api:bundleLibCompileToJarDebug", "bundleLibCompileToJarDebug")
    val staging = extStaging.get().asFile
    inputs.property("radarVersion", radarVersion)
    inputs.files(radarClassesJar, apiClassesJar)
    outputs.dir(staging)
    commandLine(
        "java",
        "-cp", d8Jar.absolutePath,
        "com.android.tools.r8.D8",
        "--release",
        "--min-api", "24",
        "--lib", androidJar.absolutePath,
        "--output", staging.absolutePath,
        radarClassesJar.get().asFile.absolutePath,
        apiClassesJar.get().asFile.absolutePath,
    )
    doFirst {
        staging.deleteRecursively()
        staging.mkdirs()
    }
}

/** 写 manifest.json 到暂存目录；名称 / 简介 / 能力标签 / 设置项全部由插件自描述。 */
val writeExtManifest by tasks.registering {
    group = "extension"
    dependsOn(d8ExtRadar)
    val staging = extStaging.get().asFile
    inputs.property("radarVersion", radarVersion)
    inputs.property("radarName", radarName)
    inputs.property("radarTagline", radarTagline)
    inputs.property("radarDescription", radarDescription)
    doLast {
        staging.mkdirs()
        val manifest = """
            {
              "api": 1,
              "id": "data.radar",
              "name": "$radarName",
              "tagline": "$radarTagline",
              "description": "$radarDescription",
              "version": "$radarVersion",
              "entryClass": "com.lingying.lingying_tv.data.extensions.radar.RadarExtension",
              "capabilities": [
                {"key": "film", "label": "找"},
                {"key": "live", "label": "找"},
                {"key": "epg", "label": "找"}
              ],
              "settingsSchema": [
                {"key": "auto", "label": "自动跑", "kind": "TOGGLE", "defaultValue": "true"},
                {"key": "film", "label": "点播", "kind": "TOGGLE", "defaultValue": "true"},
                {"key": "live", "label": "直播", "kind": "TOGGLE", "defaultValue": "true"},
                {"key": "epg", "label": "节目单", "kind": "TOGGLE", "defaultValue": "true"}
              ],
              "action": {
                "startLabel": "开始",
                "stopLabel": "停止",
                "stoppingLabel": "停止中…",
                "runningLabel": "运行中…",
                "stoppedText": "已停止"
              },
              "minHostVersion": "1.0.0"
            }
        """.trimIndent()
        File(staging, "manifest.json").writeText(manifest)
    }
}

/** 打外置插件 zip：manifest.json + classes.dex。文件名随 radarVersion 变化。 */
val packageExtRadarZip by tasks.registering(Zip::class) {
    group = "extension"
    dependsOn(writeExtManifest)
    archiveFileName.set("data.radar-$radarVersion.zip")
    destinationDirectory.set(layout.buildDirectory.dir("outputs/ext"))
    from(extStaging)
}

// 外置 zip 由本工程 `packageExtRadarZip` 单独产出；不挂 assembleDebug，避免 AAR 打包 dex。