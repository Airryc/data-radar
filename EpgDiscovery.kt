package dev.dataradar.radar

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll

/**
 * 节目单（XMLTV）找址验收发现（对齐归档 `epg/epg_discovery.dart`）。
 *
 * 流程：先验现有节目单是否仍合用 → 同域猜名 + 配置 epg 字段 + 联网扫仓建候选池 →
 * 逐个拉 XMLTV 解析，按命中门槛验收 → 择优上交运行环境写 EPG 地址。
 *
 * 命中口径：我们有频道时至少对上 2 台；空表场景节目单至少含 20 个频道。
 */
object EpgDiscovery {

    /** 三组关键词（照抄归档 `epg_discovery.dart` EpgRadar._groups，12 词，组间轮换）。 */
    private val groups = linkedMapOf(
        "a" to listOf("epg xmltv", "xmltv 节目单", "iptv epg", "电视 节目单"),
        "b" to listOf("epg.xml", "xmltv.xml", "tvg-id epg", "直播源 epg"),
        "c" to listOf("节目单 xmltv", "央视 节目单", "xmltv 中国", "直播源"),
    )
    private val terms: List<String> = groups.values.flatten()

    private const val MAX_TRY = 6
    private const val MATCH_MIN = 2
    private const val CHANNEL_MIN = 20

    /**
     * 单份节目单拉取总时长。归档 `LiveEpgService.ensure` 用 25s；原生 readBytes 入口链封顶 8s，
     * 这里对齐到 8s（慢 VPS 上节目单动辄几百 KB，4s 内读不全就被判空）。
     * 待确认：整轮并发预算下是否需要再放宽到 12~15s。
     */
    private const val EPG_TIMEOUT_MS = 8_000L

    private val preferredName = Regex(
        """(epg|xmltv|tvguide|program|节目单|^e\.xml)""", RegexOption.IGNORE_CASE,
    )
    private val excludeFile = Regex(
        """channels?|logos?|sources?|index\.xml""", RegexOption.IGNORE_CASE,
    )
    /** IDE / 工程配置目录：这些目录下的 .xml 不是节目单（归档未排，靠解析为空兜底，这里前置剔除省预算）。 */
    private val excludePath = Regex(
        """(^|/)(\.idea|\.vscode|inspectionProfiles|node_modules)(/)""", RegexOption.IGNORE_CASE,
    )
    /** IDE 配置文件名：vcs.xml / modules.xml / workspace.xml / settings.xml / profiles_settings.xml。 */
    private val excludeConfig = Regex(
        """(vcs|modules|workspace|settings|profiles_settings)\.xml$""", RegexOption.IGNORE_CASE,
    )
    private val epgFile = Regex("""\.xml(?:\.gz)?$""", RegexOption.IGNORE_CASE)
    private val guessNames = listOf("epg.xml", "epg.xml.gz", "e.xml", "xmltv.xml", "xmltv.xml.gz")
    private val guessExcludeHost = Regex(
        """raw\.githubusercontent\.com|jsdelivr\.net|gh-proxy\.com|ghfast\.top""", RegexOption.IGNORE_CASE,
    )

    data class EpgHit(
        val url: String,
        val from: String,
        val channelCount: Int,
        val matched: Int,
    )

    data class Result(val best: EpgHit?, val notes: List<String>)

    suspend fun discover(
        input: RadarRunInput,
        our: List<RadarChannel>,
        currentEpgUrl: String,
        knownLiveUrls: List<String>,
        cursor: Int,
    ): Result {
        val notes = mutableListOf<String>()
        val ourMatches = our

        // 1. 现有节目单仍合用就直接沿用，不重找。
        if (currentEpgUrl.isNotBlank()) {
            val guide = fetchGuide(currentEpgUrl)
            if (guide != null && qualifies(guide, ourMatches)) {
                val hit = EpgHit(currentEpgUrl, "existing", guide.size, matchCount(guide, ourMatches))
                notes += "现有节目单仍合用：${hit.channelCount} 频道"
                return Result(hit, notes)
            }
        }

        // 2. 建候选池：配置 epg 字段 + 同域猜名 + 联网扫仓。
        val pool = linkedMapOf<String, String>() // url -> from

        // 2a. 配置地址里的 epg 字段 / tvg 链接。
        input.urls.filter { it.startsWith("http") }.forEach { cfg ->
            val body = RadarNet.getText(cfg, input.timeoutMs) ?: return@forEach
            val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            if (json != null) {
                val map: Map<String, Any?>? = Gson().fromJson(
                    json, object : com.google.gson.reflect.TypeToken<Map<String, Any?>>() {}.type,
                )
                RadarEpgMatch.parseEpgUrlsFromConfig(map, cfg).forEach { pool.putIfAbsent(it, "config") }
            } else {
                RadarEpgMatch.extractEpgUrls(body).forEach { pool.putIfAbsent(it, "config") }
                RadarEpgMatch.extractTvgEpgUrls(body).forEach { pool.putIfAbsent(it, "tvg") }
            }
        }

        // 2b. 同域猜名（已有直播表域名下常见节目单文件名）。
        guessNearTables(knownLiveUrls).forEach { pool.putIfAbsent(it, "near") }

        // 2c. 联网扫仓。
        if (input.webRadar) {
            scanWeb(cursor, input.radarRepos, input.timeoutMs, pool, input.log)
        }

        input.log?.invoke("节目单：候选池 ${pool.size} 个")
        if (pool.isEmpty()) {
            return Result(null, notes + "没有可验收的节目单候选")
        }

        // 3. 逐个验收，门槛通过才择优。
        val usable = mutableListOf<EpgHit>()
        var tried = 0
        for ((url, from) in pool) {
            if (usable.size >= MAX_TRY) break
            if (tried >= MAX_TRY * 2) break
            tried++
            input.onProgress?.invoke("epg", "正在验收节目单 $tried / ${pool.size}")
            val guide = fetchGuide(url) ?: run {
                input.log?.invoke("节目单：候选拉取/解析为空 · $url")
                continue
            }
            val matched = matchCount(guide, ourMatches)
            if (!qualifies(guide, ourMatches)) {
                input.log?.invoke("节目单：候选 ${guide.size} 频道，匹配 ${matched} 未达标 · $url")
                continue
            }
            usable += EpgHit(url, from, guide.size, matched)
            input.log?.invoke("节目单：候选 ${guide.size} 频道，匹配 ${matched} 达标 · $url")
        }

        input.log?.invoke("节目单：验收通过 ${usable.size} 个")
        if (usable.isEmpty()) {
            notes += "候选节目单都没对上我们的频道"
            return Result(null, notes)
        }

        val best = usable.sortedWith(
            compareByDescending<EpgHit> { it.matched }.thenByDescending { it.channelCount },
        ).first()
        notes += "选中节目单：${best.channelCount} 频道，对上 ${best.matched} 台"
        return Result(best, notes)
    }

    // ── 验收 ─────────────────────────────────────────────────────────────

    private fun qualifies(guide: Map<String, List<RadarEpgProgram>>, our: List<RadarChannel>): Boolean {
        if (guide.isEmpty()) return false
        return if (our.isNotEmpty()) matchCount(guide, our) >= MATCH_MIN else guide.size >= CHANNEL_MIN
    }

    private fun matchCount(guide: Map<String, List<RadarEpgProgram>>, our: List<RadarChannel>): Int =
        RadarXmltv.matchCount(guide, our)

    private suspend fun fetchGuide(url: String): Map<String, List<RadarEpgProgram>>? {
        val (bytes, _) = RadarNet.readBytes(url, EPG_TIMEOUT_MS)
        val raw = bytes ?: return null
        val decoded = decodeGzipIfNeeded(url, raw) ?: return null
        return RadarXmltv.parse(String(decoded, Charsets.UTF_8)).takeIf { it.isNotEmpty() }
    }

    private fun decodeGzipIfNeeded(url: String, bytes: ByteArray): ByteArray? {
        val isGz = url.lowercase().endsWith(".gz") ||
            (bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte())
        return if (isGz) RadarNet.decodeGzipLimited(bytes) else bytes
    }

    // ── 候选池 ───────────────────────────────────────────────────────────

    /**
     * 同域猜名（对齐归档 `_guessNearTables`）：只对非转发地址，按「表所在目录」拼
     * `origin$dir$n`；先 Range 探 2KB，通了才算候选，避免一堆 404 占验收预算；最多 4 条。
     */
    private suspend fun guessNearTables(tableUrls: List<String>): List<String> {
        val out = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (raw in tableUrls.take(3)) {
            if (guessExcludeHost.containsMatchIn(raw)) continue
            val u = runCatching { java.net.URI(raw) }.getOrNull() ?: continue
            if (u.scheme.isNullOrEmpty() || u.host.isNullOrEmpty()) continue
            val path = u.path
            val slash = path.lastIndexOf('/')
            val dir = if (slash >= 0) path.substring(0, slash + 1) else "/"
            val origin = "${u.scheme}://${u.authority}"
            for (n in guessNames) {
                val cand = "$origin$dir$n"
                if (!seen.add(cand)) continue
                val p = RadarNet.probe(cand, EPG_TIMEOUT_MS)
                if (!p.ok) continue
                out += cand
                if (out.size >= 4) return out
            }
        }
        return out
    }

    private suspend fun scanWeb(
        cursor: Int,
        maxRepos: Int,
        timeoutMs: Long,
        pool: MutableMap<String, String>,
        log: ((String) -> Unit)?,
    ) {
        val terms = (0 until 3).map { terms[(cursor + it) % terms.size] }
        val repos = mutableListOf<RadarRepo>()
        terms.forEach { q ->
            if (repos.size >= maxRepos) return@forEach
            try {
                RadarNet.searchRepos(q, timeoutMs).forEach { r ->
                    if (repos.size < maxRepos && repos.none { it.full == r.full }) repos.add(r)
                }
            } catch (_: Exception) {
                // 单个词搜不到不中断整轮
            }
        }
        log?.invoke("节目单：搜索词命中仓库 ${repos.size} 个")
        repos.forEach { repo ->
            runCatching { inspect(repo, timeoutMs, pool, log) }
        }
    }

    private suspend fun inspect(
        repo: RadarRepo,
        timeoutMs: Long,
        pool: MutableMap<String, String>,
        log: ((String) -> Unit)?,
    ) {
        val files = RadarNet.listRepoFiles(repo, timeoutMs)
        if (files.isEmpty()) {
            log?.invoke("节目单：读仓 ${repo.short} 列树为空，跳过")
            return
        }
        // 1) 配置里的 epg 字段（信息密度最高，先抽）。
        val configs = files.filter { f ->
            val l = f.lowercase()
            l.endsWith("config.json") || l.endsWith("api.json") || l.endsWith("tvbox.json")
        }.take(2)
        configs.forEach { c ->
            val (body, url) = RadarNet.readUrl(
                RadarNet.pubUrl(RadarNet.rawUrl(repo, c)), timeoutMs,
            )
            val b = body ?: return@forEach
            val map: Map<String, Any?>? = runCatching {
                @Suppress("UNCHECKED_CAST")
                Gson().fromJson<Map<String, Any?>>(b, object : TypeToken<Map<String, Any?>>() {}.type)
            }.getOrNull()
            RadarEpgMatch.parseEpgUrlsFromConfig(map, url).forEach {
                pool.putIfAbsent(it, "radar-config")
            }
        }

        // 1b) `epg` 命名的 .txt 清单：一行一个 XMLTV 地址。
        val lists = files.filter { f ->
            val bn = RadarNet.basename(f).lowercase()
            bn.endsWith(".txt") && bn.contains("epg")
        }.take(2)
        lists.forEach { l ->
            val (body, _) = RadarNet.readUrl(
                RadarNet.pubUrl(RadarNet.rawUrl(repo, l)), timeoutMs,
            )
            val b = body ?: return@forEach
            RadarEpgMatch.extractEpgUrls(b).forEach { pool.putIfAbsent(it, "radar-list") }
        }

        val epgFiles = files.filter { f ->
            val bn = RadarNet.basename(f)
            epgFile.containsMatchIn(bn) &&
                !excludeFile.containsMatchIn(bn) &&
                !excludeConfig.containsMatchIn(bn) &&
                !excludePath.containsMatchIn(f)
        }
        val ordered = epgFiles.sortedWith(
            compareBy({ !preferredName.containsMatchIn(RadarNet.basename(it)) }, { it }),
        )
        ordered.take(6).forEach { f ->
            pool[RadarNet.rawUrl(repo, f)] = "radar"
        }
        log?.invoke("节目单：读仓 ${repo.short}，xml 文件 ${epgFiles.size}，入池 ${ordered.take(6).size}")

        // README 外链。
        val (readmeText, _) = RadarNet.readUrl(
            RadarNet.pubUrl(RadarNet.rawUrl(repo, "README.md")), timeoutMs,
        )
        readmeText?.let { text ->
            Regex("""https?://[^\s"`<>()\[\]{}]+\.xml(?:\.gz)?""", RegexOption.IGNORE_CASE)
                .findAll(text).forEach { m ->
                    val u = m.value.replace(Regex("[),.;]+$"), "")
                    if (u.endsWith(".xml") || u.endsWith(".xml.gz")) pool.putIfAbsent(u, "radar")
                }
        }
    }
}
