package dev.dataradar.radar

import com.google.gson.JsonParser
import java.net.URI

/**
 * 节目单（XMLTV）候选地址抽取的纯规则层（对齐旧归档 `epg_discovery.dart`）。
 * 网络拉取与 XML 解析在 B2 接入，这里只负责从已读到的正文 / 配置里挑地址。
 */
object RadarEpgMatch {

    private val tvgEpgRegex = Regex(
        """(?:url-tvg|x-tvg-url)\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val epgUrlRegex = Regex(
        """https?://[^\s"`<>()\[\]{}]+\.xml(?:\.gz)?""",
        RegexOption.IGNORE_CASE,
    )

    /** m3u 表头里的 `url-tvg="..."` / `x-tvg-url="..."`；多地址逗号拆分。 */
    fun extractTvgEpgUrls(text: String, limit: Int = 4): List<String> {
        val out = mutableListOf<String>()
        tvgEpgRegex.findAll(text).forEach { m ->
            m.groupValues[1].split(',').forEach { part ->
                val u = part.trim().trimEnd(')', ']', ';')
                if (!u.startsWith("http") || out.contains(u)) return@forEach
                out.add(u)
                if (out.size >= limit) return out
            }
        }
        return out
    }

    /** 正文里的 `.xml` / `.xml.gz` 节目单地址。 */
    fun extractEpgUrls(text: String, limit: Int = 6): List<String> {
        val out = mutableListOf<String>()
        epgUrlRegex.findAll(text).forEach { m ->
            val u = m.value.trimEnd(',', ')', '.', ';')
            if (u.isEmpty() || out.contains(u)) return@forEach
            out.add(u)
            if (out.size >= limit) return out
        }
        return out
    }

    /** 从 TVBox 配置里递归找 `epg / epgs / epgUrl / epg_url` 节点。 */
    @Suppress("UNCHECKED_CAST")
    fun parseEpgUrlsFromConfig(json: Map<*, *>?, baseUrl: String): List<String> {
        val out = mutableListOf<String>()
        fun add(raw: Any?) {
            when (raw) {
                is String -> {
                    val t = raw.trim()
                    if (t.isEmpty()) return
                    val u = absoluteUrl(t, baseUrl)
                    if (u.isEmpty() || out.contains(u)) return
                    val p = runCatching { URI(u) }.getOrNull() ?: return
                    if (p.scheme != "http" && p.scheme != "https") return
                    out.add(u)
                }
                is List<*> -> raw.forEach { add(it) }
                is Map<*, *> -> add(raw["url"] ?: raw["api"] ?: raw["link"] ?: raw["epg"])
                else -> Unit
            }
        }

        fun walk(node: Any?) {
            when (node) {
                is Map<*, *> -> for ((k, v) in node) {
                    val key = "$k".lowercase()
                    if (key == "epg" || key == "epgs" || key == "epgurl" || key == "epg_url") {
                        add(v)
                    } else if (v is Map<*, *> || v is List<*>) {
                        walk(v)
                    }
                }
                is List<*> -> node.forEach { if (it is Map<*, *>) walk(it) }
                else -> Unit
            }
        }

        walk(json)
        return out
    }

    /** 配置正文是否长得像 JSON（供探测层决定走配置解析还是走链接抽取）。 */
    fun looksLikeConfigJson(text: String): Boolean {
        val t = text.trim()
        if (!t.startsWith("{")) return false
        return runCatching { JsonParser.parseString(t).isJsonObject }.getOrDefault(false)
    }
}
