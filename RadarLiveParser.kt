package dev.dataradar.radar

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/**
 * 插件内自带的频道表解析器（分叉 1 甲：不引用运行环境 `parseM3u / parseTxt`）。
 *
 * 对齐归档 `live_parser.dart`：m3u / txt / 结构化 JSON 三种长相都吃，
 * 同名频道合并线路。探活只取主线路，分组 / tvgId 供节目单命中匹配用。
 */
object RadarLiveParser {

    private val attrLogo = Regex("""tvg-logo="([^"]*)"""", RegexOption.IGNORE_CASE)
    private val attrGroup = Regex("""group-title="([^"]*)"""", RegexOption.IGNORE_CASE)
    private val attrName = Regex("""tvg-name="([^"]*)"""", RegexOption.IGNORE_CASE)
    private val attrTvgId = Regex("""tvg-id="([^"]*)"""", RegexOption.IGNORE_CASE)

    fun parse(text: String): List<RadarChannel> {
        val raw = text.replace("\r\n", "\n").replace("\r", "\n").trim()
        if (raw.isEmpty()) return emptyList()
        runCatching { tryJson(raw) }.getOrNull()?.let { return it }
        return if (raw.contains("#EXTINF", true) || raw.contains("#EXTM3U", true)) {
            parseM3u(raw)
        } else {
            parseTxt(raw)
        }
    }

    private fun parseM3u(raw: String): List<RadarChannel> {
        val out = mutableListOf<RadarChannel>()
        var name: String? = null
        var group = ""
        var logo = ""
        var tvgId = ""
        var tvgName = ""
        raw.lineSequence().forEach { line ->
            val s = line.trim()
            if (s.isEmpty()) return@forEach
            if (s.startsWith("#EXTINF", true)) {
                logo = attrLogo.find(s)?.groupValues?.get(1).orEmpty()
                group = attrGroup.find(s)?.groupValues?.get(1).orEmpty()
                tvgId = attrTvgId.find(s)?.groupValues?.get(1).orEmpty()
                tvgName = attrName.find(s)?.groupValues?.get(1).orEmpty()
                val comma = s.lastIndexOf(',')
                val tail = if (comma >= 0) s.substring(comma + 1).trim() else ""
                name = tail.ifEmpty { tvgName }
                return@forEach
            }
            if (s.startsWith("#")) return@forEach
            val currentName = name ?: return@forEach
            val urls = splitUrls(s, '#', '$')
            if (urls.isEmpty()) {
                name = null
                return@forEach
            }
            out.add(
                RadarChannel(
                    id = tvgId.ifEmpty { currentName },
                    name = currentName,
                    urls = urls,
                    group = group.ifEmpty { "未分组" },
                    logo = logo,
                    tvgId = tvgId,
                ),
            )
            name = null
            logo = ""
            group = ""
            tvgId = ""
            tvgName = ""
        }
        return dedupe(out)
    }

    private fun parseTxt(raw: String): List<RadarChannel> {
        val out = mutableListOf<RadarChannel>()
        var group = "未分组"
        raw.lineSequence().forEach { line ->
            val s = line.trim()
            if (s.isEmpty() || s.startsWith("#")) return@forEach
            val comma = Regex("[,，]").find(s)?.range?.first ?: -1
            if (comma < 0) return@forEach
            val name = s.substring(0, comma).trim()
            val rest = s.substring(comma + 1).trim()
            if (rest.contains("#genre#") || rest.contains("genre#")) {
                group = name.ifEmpty { "未分组" }
                return@forEach
            }
            val urls = splitUrls(rest, '#')
            if (name.isEmpty() || urls.isEmpty()) return@forEach
            out.add(
                RadarChannel(
                    id = name,
                    name = name,
                    urls = urls,
                    group = group,
                ),
            )
        }
        return dedupe(out)
    }

    private fun tryJson(raw: String): List<RadarChannel>? {
        if (!raw.startsWith("{") && !raw.startsWith("[")) return null
        val decoded = runCatching { JsonParser.parseString(raw) }.getOrNull() ?: return null
        val out = mutableListOf<RadarChannel>()
        fun str(obj: JsonObject, key: String): String =
            (obj.get(key) as? JsonPrimitive)?.asString.orEmpty()
        fun arr(obj: JsonObject, key: String): JsonArray? =
            obj.get(key)?.takeIf { it.isJsonArray }?.asJsonArray

        fun add(obj: JsonObject, group: String) {
            val name = str(obj, "name")
                .ifBlank { str(obj, "tvg-name") }
                .ifBlank { str(obj, "title") }
            if (name.isBlank()) return
            val arrayUrls = arr(obj, "urls")
                ?.mapNotNull { (it as? JsonPrimitive)?.asString }
                ?.joinToString("#")
                .orEmpty()
            val urlText = str(obj, "url")
                .ifBlank { str(obj, "urls") }
                .ifBlank { arrayUrls }
                .ifBlank { str(obj, "api") }
                .ifBlank { str(obj, "playUrl") }
            if (urlText.isBlank()) return
            val urls = splitUrls(urlText, '#', '$', ',')
            if (urls.isEmpty()) return
            out.add(
                RadarChannel(
                    id = str(obj, "tvg-id").ifBlank { str(obj, "tvgId") }.ifBlank { name },
                    name = name.trim(),
                    urls = urls,
                    group = group.ifEmpty { "未分组" },
                    logo = str(obj, "logo").ifBlank { str(obj, "tvg-logo") },
                    tvgId = str(obj, "tvg-id").ifBlank { str(obj, "tvgId") },
                ),
            )
        }

        when {
            decoded.isJsonArray -> decoded.asJsonArray.forEach { (it as? JsonObject)?.let { o -> add(o, "") } }
            decoded.isJsonObject -> {
                val root = decoded.asJsonObject
                val groups = arr(root, "lives") ?: arr(root, "channels")
                groups?.forEach { g ->
                    val obj = g as? JsonObject ?: return@forEach
                    val gName = str(obj, "group").ifBlank { str(obj, "name") }
                    val chs = arr(obj, "channels") ?: arr(obj, "list")
                    chs?.forEach { c -> (c as? JsonObject)?.let { o -> add(o, gName) } }
                }
            }
        }
        return if (out.isEmpty()) null else dedupe(out)
    }

    private fun splitUrls(text: String, vararg separators: Char): List<String> {
        val out = mutableListOf<String>()
        var token = StringBuilder()
        text.forEach { ch ->
            if (ch in separators) {
                out += token.toString().trim()
                token = StringBuilder()
            } else {
                token.append(ch)
            }
        }
        out += token.toString().trim()
        return out.filter { it.startsWith("http") }.distinct()
    }

    /** 同名同组合并线路，后面的线路去重后追加。 */
    private fun dedupe(list: List<RadarChannel>): List<RadarChannel> {
        val byKey = LinkedHashMap<String, MutableList<RadarChannel>>()
        list.forEach { ch ->
            val key = ch.group.trim().lowercase() + "|" + ch.name.trim().lowercase()
            byKey.getOrPut(key) { mutableListOf() }.add(ch)
        }
        return byKey.values.map { group ->
            val primary = group.first()
            val rest = group.drop(1).flatMap { it.urls }.filter { it != primary.url }.distinct()
            primary.copy(urls = (primary.urls + rest).distinct())
        }
    }
}
