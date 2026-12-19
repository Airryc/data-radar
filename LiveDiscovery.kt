package dev.dataradar.radar

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll

/**
 * 直播频道表联网判活发现（对齐归档 `live/live_discovery.dart` + `live_radar.dart`）。
 *
 * 流程：观察名单 + 配置 lives[] + 联网扫仓抽表 + 兄弟表 → 拉表解析频道 → 抽样探活 →
 * 按门槛推算整表可播数，达标上交运行环境直播清单链；不达标进内存观察名单。
 *
 * 边界：不执行 jar/js 爬虫、不预连直播流（只抽样首块判活）、不做节目单找址。
 * 观察名单由扩展入口经运行环境 persist 跨轮持久化（上限裁剪），这里只读写传入的 map。
 */
object LiveDiscovery {

    /** 三组关键词，按信号强度分组；每轮取 3 个，组间轮换（照抄归档）。 */
    private val groups = linkedMapOf(
        "a" to listOf("iptv m3u", "直播源", "tvbox live", "国内 直播源"),
        "b" to listOf("m3u8 直播", "iptv txt", "ipv6 直播源", "电视直播 列表"),
        "c" to listOf("live m3u", "iptv-org", "m3u 电视", "直播 频道 列表"),
    )
    private val terms: List<String> = groups.values.flatten()

    private const val PROBE_CONCURRENCY = 8
    private const val CHANNEL_PROBE_TIMEOUT_MS = 3_000L

    /** gson 对象转纯 Map，供纯规则层按 Map 取值（JsonObject 与 Kotlin Map 泛型不直接兼容）。 */
    private fun toMap(json: JsonObject?): Map<String, Any?>? {
        if (json == null) return null
        return Gson().fromJson(json, object : TypeToken<Map<String, Any?>>() {}.type)
    }

    /** 一张表的判活结果。 */
    data class Hit(
        val name: String,
        val url: String,
        val channels: Int,
        val sampled: Int,
        val alive: Int,
        val estimated: Int,
        val latency: Long,
    ) {
        val passed: Boolean get() = estimated >= RadarLiveThresholds.MIN_PLAYABLE
        val label: String get() = name.ifBlank { runCatching { java.net.URI(url).host }.getOrNull().orEmpty().ifBlank { url } }
    }

    data class Result(
        val usable: List<Hit> = emptyList(),
        val weak: List<Hit> = emptyList(),
        val failed: List<String> = emptyList(),
        val notes: List<String> = emptyList(),
        val webTables: Int = 0,
    )

    suspend fun discover(
        input: RadarRunInput,
        knownLiveUrls: Set<String>,
        cursor: Int,
        watch: MutableMap<String, String>,
    ): Result {
        val notes = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val candidates = mutableListOf<RadarLiveTableCandidate>()
        val seenUrl = mutableSetOf<String>()

        // 1. 观察名单（内存）优先。
        watch.forEach { (u, name) ->
            if (seenUrl.add(u)) candidates += RadarLiveTableCandidate(name, u, from = "watch")
        }

        // 1b. 已有直播源当表根：目录参与兄弟表展开（表本身按地址跳过，不算新增）。
        // 运行环境已通过 knownLiveUrls 给出已有表，这里不重复拉取。

        // 1c. 配置地址抽 lives[]。
        input.urls.filter { it.trim().startsWith("http") }.forEach { cfg ->
            val body = RadarNet.getText(cfg.trim(), input.timeoutMs) ?: return@forEach
            val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return@forEach
            parseLiveTablesFromConfig(toMap(json), cfg.trim()).forEach { c ->
                if (seenUrl.add(c.url)) candidates += c
            }
        }

        // 1d. 联网发现：空手也能找表。
        var webTables = 0
        if (input.webRadar) {
            val scan = scanWeb(cursor, input.radarRepos, input.timeoutMs, input.onProgress, input.log)
            scan.hits.forEach { c -> if (seenUrl.add(c.url)) candidates += c }
            webTables = scan.hits.size
            notes.addAll(scan.notes)
            input.log?.invoke("直播：联网扫仓抽到候选表 ${webTables} 张")
        }

        // 兄弟表只展开前 3 个目录：全展开会把请求数放大几十倍，宁可下轮补。
        val dirs = mutableSetOf<String>()
        var siblingDirs = 0
        candidates.toList().forEach { c ->
            if (c.from == "web") return@forEach
            val u = runCatching { java.net.URI(c.url) }.getOrNull() ?: return@forEach
            val p = u.path
            val s = p.lastIndexOf('/')
            val dir = "${u.host}${if (s >= 0) p.substring(0, s + 1) else "/" }"
            if (!dirs.add(dir)) return@forEach
            if (siblingDirs >= 3) return@forEach
            siblingDirs++
            siblingLiveTables(c.url).forEach { sib -> if (seenUrl.add(sib.url)) candidates += sib }
        }
        if (dirs.size > siblingDirs) notes += "候选目录 ${dirs.size} 个，兄弟表只展开前 $siblingDirs 个"

        if (candidates.isEmpty()) {
            return Result(notes = listOf("没有任何配置地址，也没有可展开的直播源"))
        }

        // 2. 跳过已在库的表。
        val fresh = candidates.filterNot { knownLiveUrls.contains(it.url) }
        val toTry = fresh.take(RadarLiveThresholds.MAX_TABLES)
        input.log?.invoke("直播：候选 ${candidates.size} 张，去已知库后新鲜 ${fresh.size} 张，本轮处理 ${toTry.size} 张")
        if (fresh.size > toTry.size) notes += "候选表 ${fresh.size} 张，本轮只处理前 ${toTry.size} 张"

        val usable = mutableListOf<Hit>()
        val weak = mutableListOf<Hit>()
        var probedChannels = 0

        toTry.forEachIndexed { i, c ->
            input.onProgress?.invoke("probe", "正在判活 ${i + 1} / ${toTry.size} 张表")

            val start = System.currentTimeMillis()
            val bodyCache = c.body
            val text = if (bodyCache != null) {
                bodyCache
            } else {
                runCatching { RadarNet.getText(c.url, input.timeoutMs) }.getOrNull() ?: run {
                    failed += c.label
                    return@forEachIndexed
                }
            }
            val latency = System.currentTimeMillis() - start
            if (!looksLikeLivePlaylist(text)) {
                failed += c.label
                return@forEachIndexed
            }

            val channels = RadarLiveParser.parse(text)
            if (channels.isEmpty()) {
                failed += c.label
                return@forEachIndexed
            }

            val budgetLeft = RadarLiveThresholds.PROBE_BUDGET - probedChannels
            if (budgetLeft <= 0) {
                notes += "探测预算用尽，剩下的表下轮再来"
                return@forEachIndexed
            }
            val sample = sampleChannels(channels, budgetLeft)

            var alive = 0
            for (startIdx in sample.indices step PROBE_CONCURRENCY) {
                val batch = sample.subList(startIdx, minOf(startIdx + PROBE_CONCURRENCY, sample.size))
                val oks = coroutineScope {
                    batch.map { ch -> async { RadarNet.probe(ch.url, CHANNEL_PROBE_TIMEOUT_MS).ok } }
                }.awaitAll()
                oks.forEach { if (it) alive++ }
                probedChannels += batch.size
                input.onProgress?.invoke("channels", "正在抽样频道 $probedChannels / ${RadarLiveThresholds.PROBE_BUDGET}")
            }

            val estimated = estimatePlayable(channels.size, sample.size, alive)
            val hit = Hit(
                name = c.name,
                url = c.url,
                channels = channels.size,
                sampled = sample.size,
                alive = alive,
                estimated = estimated,
                latency = latency,
            )
            if (hit.passed) {
                usable += hit
                watch.remove(c.url)
            } else {
                weak += hit
                watch[c.url] = c.name
            }
            input.log?.invoke("直播：表 ${hit.label} 频道 ${hit.channels} 抽样 ${hit.sampled} 存活 ${hit.alive} 推算 ${hit.estimated} · ${if (hit.passed) "达标" else "观察"}")
        }

        input.log?.invoke("直播：达标 ${usable.size} 张 / 观察 ${weak.size} 张 / 判死 ${failed.size} 张")
        notes += "观察名单 ${watch.size} 张"
        return Result(usable = usable, weak = weak, failed = failed, notes = notes, webTables = webTables)
    }

    // ── 联网扫仓 ────────────────────────────────────────────────────────

    private data class Scan(val hits: List<RadarLiveTableCandidate>, val notes: List<String>)

    private suspend fun scanWeb(
        cursor: Int,
        maxRepos: Int,
        timeoutMs: Long,
        onProgress: ((String, String) -> Unit)?,
        log: ((String) -> Unit)?,
    ): Scan {
        val notes = mutableListOf<String>()
        val hits = mutableListOf<RadarLiveTableCandidate>()
        val seen = mutableSetOf<String>()
        val terms = (0 until 3).map { terms[(cursor + it) % terms.size] }
        val repos = mutableListOf<RadarRepo>()

        terms.forEachIndexed { i, q ->
            if (repos.size >= maxRepos) return@forEachIndexed
            onProgress?.invoke("crawl", "正在搜「$q」")
            try {
                RadarNet.searchRepos(q, timeoutMs).forEach { r ->
                    if (repos.size >= maxRepos) return@forEach
                    if (repos.none { it.full == r.full }) repos.add(r)
                }
            } catch (_: Exception) {
                notes += "搜「$q」没连上"
            }
        }
        log?.invoke("直播：搜索词命中仓库 ${repos.size} 个")
        if (repos.isEmpty()) return Scan(hits = emptyList(), notes = listOf("联网搜索没连上"))

        repos.forEachIndexed { i, repo ->
            onProgress?.invoke("crawl", "正在读仓库 ${i + 1} / ${repos.size}")
            runCatching { inspect(repo, timeoutMs, hits, seen, log) }
        }
        notes += "已检索 ${repos.size} 个仓库，抽到 ${hits.size} 张候选表"
        if (hits.isEmpty()) notes += "搜到的仓库里没抽出频道表"
        return Scan(hits = hits, notes = notes)
    }

    private suspend fun inspect(
        repo: RadarRepo,
        timeoutMs: Long,
        hits: MutableList<RadarLiveTableCandidate>,
        seen: MutableSet<String>,
        log: ((String) -> Unit)?,
    ) {
        val files = RadarNet.listRepoFiles(repo, timeoutMs)
        if (files.isEmpty()) {
            log?.invoke("直播：读仓 ${repo.short} 列树为空，跳过")
            return
        }

        val tables = mutableListOf<String>()
        val configs = mutableListOf<String>()
        files.forEach { f ->
            val lower = f.lowercase()
            when {
                lower.endsWith(".m3u") || lower.endsWith(".m3u8") -> tables += f
                lower.endsWith(".txt") && Regex(
                    """(live|iptv|tv|channel|playlist|cn|hk|tw|直播|频道)""",
                    RegexOption.IGNORE_CASE,
                ).containsMatchIn(RadarNet.basename(f)) -> tables += f
                lower.endsWith("config.json") || lower.endsWith("api.json") || lower.endsWith("tvbox.json") ->
                    configs += f
            }
        }
        if (tables.isEmpty() && configs.isEmpty()) {
            log?.invoke("直播：读仓 ${repo.short} 无表/配置文件，跳过")
            return
        }
        val short = repo.short
        log?.invoke("直播：读仓 $short，表 ${tables.size}，配置 ${configs.size}")

        // 1) 配置 lives[] 信息密度最高，先抽。
        configs.take(2).forEach { c ->
            val (body, url) = RadarNet.readUrl(RadarNet.pubUrl(RadarNet.rawUrl(repo, c)), timeoutMs)
            val b = body ?: return@forEach
            val json = runCatching { JsonParser.parseString(b).asJsonObject }.getOrNull() ?: return@forEach
            parseLiveTablesFromConfig(toMap(json), url).forEach { cand ->
                if (hits.size >= 40) return@forEach
                if (seen.add(cand.url)) {
                    hits += RadarLiveTableCandidate(
                        if (cand.name.isBlank()) "$short · ${RadarNet.basename(c)}" else cand.name,
                        cand.url, from = "web",
                    )
                }
            }
        }

        // 2) 仓库里直接就是表的文件，最多 6 张；当场读正文验真。
        val preferred = Regex(
            """(china|chinese|cn|hong|hk|taiwan|macau|news|global|world|zz_)""",
            RegexOption.IGNORE_CASE,
        )
        val ordered = tables.sortedWith(
            compareBy({ !preferred.containsMatchIn(RadarNet.basename(it)) }, { it }),
        )
        // 6 张候选表并发拉取验真（对齐归档 `Future.wait` 并发度）；拉完再串行回写共享集合。
        val picked = ordered.take(6)
        val fetched = coroutineScope {
            picked.map { t ->
                async {
                    val (body, url) = readPlaylist(RadarNet.pubUrl(RadarNet.rawUrl(repo, t)), timeoutMs)
                    Triple(t, body, url)
                }
            }
        }.awaitAll()
        fetched.forEach { (t, b, url) ->
            if (hits.size >= 40) return@forEach
            if (b != null && seen.add(url)) {
                hits += RadarLiveTableCandidate("$short · ${RadarNet.basename(t)}", url, from = "web", body = b)
            }
        }

        // 3) README 里指向别处的表。
        val (readmeText, _) = RadarNet.readUrl(
            RadarNet.pubUrl(RadarNet.rawUrl(repo, "README.md")), timeoutMs,
        )
        readmeText?.let { text ->
            extractTableUrls(text).forEach { u ->
                if (hits.size >= 40) return@forEach
                val (body, url) = readPlaylist(u, timeoutMs)
                val b = body ?: return@forEach
                if (seen.add(url)) {
                    hits += RadarLiveTableCandidate("$short · 外链", url, from = "web", body = b)
                }
            }
        }
    }

    /** 验真：必须有 `#EXTM3U`，且至少 5 条 `#EXTINF`（单条流的 m3u8 只有 1 条）。 */
    private suspend fun readPlaylist(url: String, timeoutMs: Long): Pair<String?, String> {
        val (text, readUrl) = RadarNet.readUrl(url, timeoutMs)
        val t = text ?: return null to readUrl
        if (!t.contains("#EXTM3U", true)) return null to readUrl
        if (Regex("#EXTINF", RegexOption.IGNORE_CASE).findAll(t).count() < 5) return null to readUrl
        return t to readUrl
    }

    /** 从 README / 配置正文抽 `.m3u` / `.txt` 表链接（.m3u8 是单条流，不收）。 */
    private fun extractTableUrls(text: String, limit: Int = 4): List<String> {
        val out = mutableListOf<String>()
        Regex("""https?://[^\s"`<>()\[\]{}]+\.(?:m3u|txt)""", RegexOption.IGNORE_CASE)
            .findAll(text).forEach { m ->
                val u = m.value.replace(Regex("[),.;]+$"), "")
                if (u.isEmpty() || out.contains(u)) return@forEach
                out += u
                if (out.size >= limit) return out
            }
        return out
    }
}
