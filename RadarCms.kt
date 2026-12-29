package dev.dataradar.radar

import dev.extapi.ExtConfigSnapshotEntry
import dev.extapi.ExtRepoEntry
import dev.extapi.ExtSourceEntry
import java.net.URI

/**
 * 点播候选（旧归档 `cms_discovery.dart` 的 `SourceCandidate`）。
 *
 * 体检口径（延迟 / 分类数 / 影片数 / 评分）由探测层回填，上交运行环境走 [toEntry]。
 */
data class RadarFilmCandidate(
    val name: String,
    val api: String,
    val group: String = "",
    val latency: Int = 0,
    val categories: Int = 0,
    val videos: Int = 0,
    val score: Int = 0,
    /** `cms` 普通 CMS 接口；`spider` JAR/爬虫（只登记不运行）。 */
    val type: String = "cms",
    val spider: String = "",
    val jar: String = "",
) {
    fun toEntry(): ExtSourceEntry = ExtSourceEntry(
        name = name,
        api = api,
        group = group,
        type = type,
        jar = jar,
    )
}

/**
 * 配置快照候选：一份拉取成功、宿主能解析的配置正文。
 *
 * - 多源配置：`url` 是配置文件地址，`sourceCount > 1`，作为仓库卡上交；
 * - 单源配置：插件把一条 CMS 接口包装成最小 `{"sites":[...]}` 正文，`url` 为空、`single = true`，
 *   作为只有 1 个源的配置卡上交；
 * - 二者都通过 [toConfigEntry] 交给新宿主；[toEntry] 只用于旧宿主降级为仓库地址上交。
 */
data class RadarRepoCandidate(
    val name: String,
    val url: String,
    val raw: String = "",
    val sourceCount: Int = 0,
    val single: Boolean = false,
) {
    fun toEntry(): ExtRepoEntry = ExtRepoEntry(name = name, url = url)

    fun toConfigEntry(): ExtConfigSnapshotEntry =
        ExtConfigSnapshotEntry(name = name, url = url, raw = raw)
}

/**
 * CMS 接口与配置链接的纯匹配规则（不碰网络，可单测）。
 * 规则对齐旧归档 `SourceDiscovery` 的 `_looksCms / _normApi / _apiKey / _urlKey/_parseText`。
 */
object RadarCmsMatch {

    private val cmsUrlRegex = Regex(
        """https?://[^\s"'<>\\]{6,}?(?:api\.php/provide/vod|api\.php/[a-z]+/vod)[^\s"'<>\\]*""",
        RegexOption.IGNORE_CASE,
    )
    private val configLinkRegex = Regex(
        """https?://[^\s"'<>]+?\.(?:json|txt)(?:\?[^\s"'<>]*)?""",
        RegexOption.IGNORE_CASE,
    )
    private val relativeRegex = Regex("""["']([^"']+\.(?:json|txt))["']""")

    /** 像不像标准 CMS 接口（供判断裸接口地址能不能直接进体检队列）。 */
    fun looksCms(api: String): Boolean {
        val a = api.lowercase()
        return a.contains("api.php") ||
            a.contains("provide/vod") ||
            a.substringBefore('?').endsWith(".php") ||
            a.contains("ac=list") ||
            a.contains("ac=detail")
    }

    fun normalizeApi(api: String): String = api.trim().trimEnd('/')

    fun apiKey(api: String): String = normalizeApi(api).lowercase()

    fun urlKey(url: String): String = url.trim().trimEnd('/').lowercase()

    /** 仓库去重键：忽略协议、大小写、www. 前缀与末尾斜杠（与运行环境订阅仓库的归一化口径一致）。 */
    fun repoKey(url: String): String =
        url.trim().lowercase().substringAfter("://").trimEnd('/').removePrefix("www.")

    /** 从正文里抽裸 CMS 接口地址。 */
    fun extractCmsApis(text: String): List<String> =
        cmsUrlRegex.findAll(text).map {
            normalizeApi(it.value.replace("\\/", "/"))
        }.filter { it.startsWith("http") }.distinct().toList()

    /** 从正文里抽配置/清单链接（绝对 + 相对补全）。 */
    fun extractConfigLinks(text: String, baseUrl: String): List<String> {
        val links = LinkedHashSet<String>()
        configLinkRegex.findAll(text).forEach { links.add(it.value) }
        val base = runCatching { URI(baseUrl) }.getOrNull()
        relativeRegex.findAll(text).forEach { m ->
            val rel = m.groupValues[1]
            if (rel.startsWith("http")) {
                links.add(rel)
            } else if (base != null && rel.isNotBlank()) {
                runCatching { base.resolve(rel).toString() }.getOrNull()?.let { links.add(it) }
            }
        }
        return links.filter { it.startsWith("http") }.distinct()
    }

    fun str(v: Any?): String = v?.toString()?.trim().orEmpty()
}
