# Data Radar（灵影外置扩展插件）

灵影（Numen）扩展插件「Data Radar」的**独立开源工程**：源码、扩展契约、Gradle Wrapper 与打包脚本全部在本仓库内，不引用外部宿主目录。产物是一个可直接交给宿主安装的扩展 zip（`manifest.json` + `classes.dex`）。

- 插件 ID：`data.radar`
- 显示名：`Data Radar`
- 当前版本：`1.0.5`
- 许可证：MIT（见 `LICENSE`）

## 环境要求

- JDK 17
- Android SDK：Platform 37（`android-37.1` 或 `android-37`）、Build-Tools（优先 37.0.0，其他已安装版本会自动回落）
- SDK 路径按以下顺序自动查找：
  1. 仓库根目录 `local.properties` 中的 `sdk.dir=...`
  2. 环境变量 `ANDROID_HOME`
  3. 环境变量 `ANDROID_SDK_ROOT`

`local.properties` 已加入 `.gitignore`，不需要也不应该提交。

## 构建、测试与打包

在仓库根目录执行（Windows 用 `gradlew.bat`，macOS / Linux 用 `./gradlew`）：

```bash
# 运行单测
./gradlew test

# 打扩展安装包
./gradlew packageExtRadarZip
```

产物：

```text
build/outputs/ext/data.radar-<radarVersion>.zip
```

内含 `manifest.json` 与 `classes.dex`，由灵影宿主扩展中心直接安装。外置 zip 不会挂到 `assembleDebug`，需要单独执行 `packageExtRadarZip`。

## 目录结构

```text
ext-api/                 扩展契约编译模块（Extension / ExtRunContext / ExtSourceSink 等）
  src/main/java/...
src/main/java/com/lingying/lingying_tv/data/extensions/radar/
  RadarExtension.kt      插件入口（Extension 契约实现）
  RealRadarEngine.kt     三路发现编排
  FilmDiscovery.kt       点播 JSON CMS 发现 / 探活
  LiveDiscovery.kt       直播频道表发现 / 抽样判活
  EpgDiscovery.kt        XMLTV 节目单地址发现 / 验收
  RadarNet.kt            自包含联网层（缓存 / 限流退避 / 超时截断 / 镜像回落 / gzip 上限）
  RadarLiveParser.kt     M3U / TXT 频道解析
  RadarXmltv.kt          XMLTV 解析
  其余 Radar*.kt         候选、阈值、数据模型
src/test/java/.../radar/RadarPureTest.kt   纯规则单测
gradlew / gradlew.bat / gradle/wrapper/    Gradle Wrapper
build.gradle.kts         Android 库配置 + D8 打包 + manifest 生成
gradle.properties        插件版本单一来源 radarVersion
```

`ext-api/` 是随仓库自带的编译契约副本，仅用于让本仓库独立编译；运行时由宿主扩展加载器提供同一套契约类。如果宿主扩展 ABI 发生变更，需要把新的 `ext-api` 契约同步到本仓库。

## 插件能力

只做「发现地址并交给宿主」，不负责播放，也不下载或运行 JAR：

- **点播**：发现标准 JSON CMS 接口（如 `api.php/provide/vod`），轻量探活后交宿主 `addSources` 入库。
- **直播**：发现 M3U / TXT 频道表，抽样判活达标后交宿主 `addLiveTables` 并入直播清单。
- **节目单**：发现并验收 XMLTV 地址，交宿主 `setEpgUrl` 写入。
- 观察名单经宿主 `persist` 跨轮保存；词表游标跨轮轮换。
- 不发现 JAR 爬虫源、Emby / Alist / WebDAV；这些由用户在宿主设置页自行配置。

## 版本与元信息（单一来源）

- 版本号：`gradle.properties` 的 `radarVersion`，派生到 `BuildConfig.RADAR_VERSION`、`manifest.json` 与 zip 文件名。
- 名称、简介、描述：`build.gradle.kts` 顶部的 `radarName` / `radarTagline` / `radarDescription`，同时派生到 `BuildConfig` 与 `manifest.json`。
- 主操作文案：`manifest.json` 的 `action`（开始 / 停止 / 停止中 / 运行中 / 已停止），由宿主按通用操作槽渲染。

## 边界

- 本仓库只放插件实现与编译契约副本；宿主侧加载器、注册表、安装器、设置页不在本仓库。
- 诊断日志、候选失败地址只进后台诊断口，不上屏摘要。