package dev.dataradar.radar

import com.google.gson.JsonParser
import java.net.URI
import kotlin.math.floor

/** 扩展内部的一条候选频道（不耦合 App 的 `LiveChannel` 领域模型）。 */
data class RadarChannel(
    val id: String,
    val name: String,
    val urls: List<String>,
    val group: String = "未分组",
    val logo: String = "",
    val tvgId: String = "",
) {
    /** 主线路（首条）。 */
    val url: String get() = urls.firstOrNull().orEmpty()
}

/**
 * 一张候选频道表（旧归档 `live_discovery.dart` 的 `LiveTableCandidate`）。
 *
 * @param from `config` 配置 lives[]；`sibling` 同目录兄弟表；`watch` 观察名单；`source` 已有直播源；`web` 联网发现当场搜到。
 * @param body 雷达阶段已读过正文时带上，判活不再二次拉取（避免 jsDelivr 限流 429）。
 */
data class RadarLiveTableCandidate(
    val name: String,
    val url: String,
    val from: String = "config",
    val body: String? = null,
) {
    val label: String get() = name.ifBlank {
        runCatching { URI(url).host }.getOrNull().orEmpty().ifBlank { url }
    }
}

/** 直播表门槛口径（对齐旧归档，用户拍板值）。 */
object RadarLiveThresholds {
    /** 推算整表可播数 ≥ 5 才写成一条直播源。 */
    const val MIN_PLAYABLE = 5
    /** 单次运行频道探测上限。 */
    const val PROBE_BUDGET = 300
    /** 每张表每轮最多抽多少频道。 */
    const val SAMPLE_PER_TABLE = 60
    /** 单次最多处理多少张表。 */
    const val MAX_TABLES = 24
}

/** 旧归档 `_stripEmptyTail`：清掉 `?#` 尾巴，避免同一条表去重/入库各算一条。 */
private fun stripEmptyTail(url: String): String = url.trimEnd('?', '#')

/** 配置里的相对地址补成绝对地址（旧归档 `absoluteUrl`）。 */
fun absoluteUrl(raw: String, baseUrl: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    if (t.startsWith("http://", true) || t.startsWith("https://", true)) return stripEmptyTail(t)
    val base = runCatching { URI(baseUrl) }.getOrNull()
        ?: return if (t.startsWith("//")) "https:$t" else t
    if (base.scheme == null) return t
    if (t.startsWith("//")) return "${base.scheme}:$t"
    if (t.startsWith("/")) {
        val authority = base.authority ?: return t
        return stripEmptyTail("${base.scheme}://$authority$t")
    }
    return runCatching { stripEmptyTail(base.resolve(t).toString()) }.getOrNull() ?: t
}

/** 从配置 JSON 抽 `lives[]`（认数组 / 键值对 / 单串三种长相）。 */
@Suppress("UNCHECKED_CAST")
fun parseLiveTablesFromConfig(json: Map<*, *>?, baseUrl: String): List<RadarLiveTableCandidate> {
    val out = mutableListOf<RadarLiveTableCandidate>()
    val seen = mutableSetOf<String>()
    fun add(name: String, url: String) {
        val abs = absoluteUrl(url, baseUrl)
        if (abs.isEmpty()) return
        val u = runCatching { URI(abs) }.getOrNull() ?: return
        if (u.scheme != "http" && u.scheme != "https") return
        if (!seen.add(abs)) return
        out.add(RadarLiveTableCandidate(name.trim(), abs))
    }

    if (json == null) return out
    val lives = json["lives"]
    when (lives) {
        is List<*> -> for (e in lives) {
            when (e) {
                is String -> add("", e)
                is Map<*, *> -> {
                    val url = RadarCmsMatch.str(e["url"] ?: e["api"] ?: e["link"] ?: e["path"])
                    val name = RadarCmsMatch.str(e["name"] ?: e["title"] ?: e["group"])
                    add(name, url)
                }
            }
        }
        is Map<*, *> -> for ((k, v) in lives) add("$k", RadarCmsMatch.str(v))
        is String -> if (lives.trim().isNotEmpty()) add("", lives)
        else -> Unit
    }
    return out
}

/** 同站同目录的兄弟表：只对「名字像频道表」的地址生成候选。 */
fun siblingLiveTables(tableUrl: String): List<RadarLiveTableCandidate> {
    val u = runCatching { URI(tableUrl) }.getOrNull() ?: return emptyList()
    if (u.scheme == null || u.path.isEmpty()) return emptyList()
    val path = u.path
    val slash = path.lastIndexOf('/')
    if (slash < 0) return emptyList()
    val dir = path.substring(0, slash + 1)
    val base = path.substring(slash + 1).lowercase()
    val looksTable = base.contains("live") || base.contains("tv") ||
        base.contains("iptv") || base.contains("m3u") || base.contains("txt")
    if (!looksTable) return emptyList()

    val names = listOf("live.m3u", "live.txt", "tv.m3u", "tv.txt", "iptv.txt", "live.m3u8")
    val origin = "${u.scheme}://${u.authority}"
    return names.filter { it != base }.map { n ->
        RadarLiveTableCandidate("", stripEmptyTail("$origin$dir$n"), from = "sibling")
    }
}

/** 抓回来的东西像不像一张频道表（m3u / txt / 结构化 JSON）。 */
fun looksLikeLivePlaylist(text: String): Boolean {
    val t = text.trim()
    if (t.length < 30) return false
    val lower = if (t.length > 400) t.substring(0, 400).lowercase() else t.lowercase()
    if (lower.contains("<html") || lower.contains("<!doctype")) return false
    if (lower.contains("#extm3u") || lower.contains("#extinf")) return true

    if (t.startsWith("{")) {
        runCatching {
            val j = JsonParser.parseString(t).asJsonObject
            val ch = j.get("channels") ?: j.get("lives") ?: j.get("list")
            if (ch != null && ch.isJsonArray) return true
        }
    }

    var hits = 0
    t.lineSequence().forEach { rawLine ->
        val s = rawLine.trim()
        if (s.isEmpty()) return@forEach
        if (s.contains("#genre#")) hits += 2
        if (s.contains(",") && s.contains("http")) hits++
        if (hits >= 5) return true
    }
    return false
}

private fun RadarChannel.bucketKey(): String =
    id.trim().lowercase() + "|" + name.trim().lowercase()

/** 按抽样推算整表可播数（口径是「推算全表」，不是抽样命中几个）。 */
fun estimatePlayable(channels: Int, sampled: Int, alive: Int): Int {
    if (channels <= 0 || sampled <= 0) return 0
    val ratio = alive.toDouble() / sampled
    val est = floor(channels * ratio).toInt()
    if (alive > 0 && est == 0) return alive
    return est
}

/** 均匀抽一批频道（每表最多 [RadarLiveThresholds.SAMPLE_PER_TABLE]，再受整轮预算约束）。 */
fun sampleChannels(channels: List<RadarChannel>, budget: Int): List<RadarChannel> {
    if (channels.isEmpty() || budget <= 0) return emptyList()
    val cap = if (budget < RadarLiveThresholds.SAMPLE_PER_TABLE) budget else RadarLiveThresholds.SAMPLE_PER_TABLE
    if (channels.size <= cap) return channels
    val step = channels.size / cap
    val out = mutableListOf<RadarChannel>()
    val seen = mutableSetOf<String>()
    for (i in 0 until cap) {
        val idx = floor((i * step).toDouble()).toInt().coerceIn(0, channels.size - 1)
        val c = channels[idx]
        if (seen.add(c.bucketKey())) out.add(c)
    }
    return out
}
