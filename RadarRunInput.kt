package dev.dataradar.radar

import dev.extapi.ExtRunContext

/**
 * 插件层运行输入：把 [ExtRunContext] 适配进雷达发现器，
 * 发现器不直接引用契约上下文，便于纯 JVM 单测替换。
 *
 * @param onProgress 阶段（radar/crawl/probe/channels）+ 消息。
 */
data class RadarRunInput(
    val urls: List<String>,
    val webRadar: Boolean,
    val maxFetch: Int,
    val maxProbe: Int,
    val radarRepos: Int,
    val timeoutMs: Long,
    val onProgress: ((String, String) -> Unit)?,
    /** 诊断日志口：发现器内部计数 / 失败经这里落运行环境运行日志；空 = 不落日志。 */
    val log: ((String) -> Unit)? = null,
    /** 运行环境已有的订阅仓库地址（去重用）；空 = 不跳过。 */
    val knownRepoUrls: List<String> = emptyList(),
    /** 是否交多源仓库配置快照（「仓库」开关）。 */
    val findRepos: Boolean = true,
    /** 是否交逐个判活通过的单源配置（「单源」开关）；只找单源时只拆配置里的单个源并判活。 */
    val findSingles: Boolean = true,
) {
    companion object {
        fun from(ctx: ExtRunContext): RadarRunInput = RadarRunInput(
            urls = ctx.urls,
            webRadar = true,
            maxFetch = ctx.maxFetch,
            maxProbe = ctx.maxProbe,
            radarRepos = 12,
            timeoutMs = ctx.timeoutMs,
            onProgress = null,
            log = ctx.log,
            knownRepoUrls = runCatching { ctx.knownRepoUrls }.getOrElse { emptyList() },
        )
    }
}
