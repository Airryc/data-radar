package dev.dataradar.radar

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
