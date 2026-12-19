package dev.dataradar.radar

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll

/**
 * 点播 CMS 联网发现（对齐归档 `film/cms_discovery.dart` + `_WebRadar`）。
 *
 * 流程：联网搜候选 → 抓地址递归拆配置 → 只留标准 CMS 接口 → 并发体检 → 去重/跳过已知 → 排序。
 * 不执行任何 jar / 脚本类爬虫：type=3/4、.jar、csp_ 只登记不运行。
 *
 * 分叉 1 甲：联网走自包含 [RadarNet]，不引用运行环境引擎；探活是轻量 CMS 请求，
 * 分类数 / 影片数 / 延迟 / 评分只在本轮内部排序用，不交运行环境、不落存储（分叉 2 纯乙）。
 */
object FilmDiscovery {

    /** 四组词表，按信号强度分组（照抄归档，不自造种子）。 */
    private val queryGroups = linkedMapOf(
        "a" to listOf("tvbox", "tvbox config", "tvbox api", "影视仓", "影视仓 接口", "影视tv", "tvboxos"),
        "b" to listOf("苹果cms", "maccms", "采集站", "采集接口", "点播接口", "vod 接口", "cms 接口"),
        "c" to listOf("provide/vod", "api.php/provide/vod", "ac=list", "ac=detail", "sites name api"),
        "d" to listOf("config.json 影视", "自用接口", "订阅地址 json", "接口 配置 json"),
    )
    private val terms: List<String> = queryGroups.values.flatten()

    /** 仓库内要拉的常见配置文件名。 */
    private val repoPaths = listOf(
        "config.json", "api.json", "tvbox.json", "config/api.json", "config/config.json", "sites.json", "README.md",
    )

    private val bingSkip = listOf(
        "bing.com", "microsoft", "msn.", "github", "w3.org", "schema",
        "creativecommons", "jsdelivr", "gstatic", "google", "cloudflare",
    )

    /**
     * 非采集大站 / 平台域名：即使被配置解析误收，也不拼假接口探活。
     * 覆盖通用门户、云厂商、代码托管、文档/教程、社交视频与官方站点。
     */
    private val nonCmsHost = listOf(
        "baidu", "baike", "csdn", "zhihu", "ibm", "redhat", "deepseek", "apple", "amazon",
        "jd.com", "taobao", "tmall", "1688", "alipay", "weibo", "163.com", "sina", "sohu",
        "qq.com", "bilibili", "youku", "iqiyi", "douban", "douyin", "kuaishou", "toutiao",
        "people", "xinhuanet", "cctv", "gov.cn", "edu.cn", "ac.cn", "org.cn", "gov", "edu",
        "facebook", "twitter", "youtube", "instagram", "reddit", "quora", "medium",
        "wikipedia", "wiki", "mozilla", "apache", "npm", "pypi", "maven", "docker",
        "gitlab", "bitbucket", "sourceforge", "stackoverflow", "gitee", "github",
        "jsdelivr", "gstatic", "google", "cloudflare", "microsoft", "bing.com", "msn.",
        "w3.org", "schema", "creativecommons", "blogspot", "wordpress", "archive.org",
    )

    /** 纯 IP host 也不是采集站域名（接口站一般是域名）。 */
    private val ipHost = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

    private fun looksNonCmsHost(host: String): Boolean {
        val h = host.lowercase()
        if (ipHost.matches(h)) return true
        return nonCmsHost.any { h.contains(it) }
    }

    /** 一轮发现结果：usable 是探活通过的候选；notes 供摘要上屏。 */
    data class Result(
        val usable: List<RadarFilmCandidate> = emptyList(),
        val crawlers: List<RadarFilmCandidate> = emptyList(),
        val notes: List<String> = emptyList(),
    )

    suspend fun discover(
        ctx: RadarRunInput,
        knownApis: Set<String>,
        cursor: Int,
    ): Result {
        val notes = mutableListOf<String>()
        val targets = mutableListOf<String>()
        val directApis = mutableListOf<String>()

        ctx.urls.filter { it.trim().startsWith("http") }.forEach { targets.add(it.trim()) }
        ctx.log?.invoke("点播：种子地址 ${targets.size} 个，webRadar=${ctx.webRadar}")

        if (ctx.webRadar) {
            val scan = scanWeb(cursor, ctx.radarRepos, ctx.timeoutMs, ctx.onProgress)
            notes.addAll(scan.notes)
            targets += scan.configs.take(24)
            directApis += scan.apis.take(40)
            ctx.log?.invoke("点播：联网扫仓拿到配置 ${scan.configs.size} 个、接口 ${scan.apis.size} 个")
        }
        if (targets.isEmpty() && directApis.isEmpty()) {
            return Result(notes = listOf(if (notes.isEmpty()) "这轮没在网上搜到配置地址" else notes.first()))
        }

        val crawl = crawl(targets, ctx.maxFetch, ctx.timeoutMs, ctx.onProgress)
        notes.addAll(crawl.notes)
        ctx.log?.invoke("点播：爬取拆出接口 ${crawl.sources.size} 个")

        val seenApi = mutableSetOf<String>()
        val candidates = mutableListOf<ConfigHit>()
        directApis.forEach { a ->
            val api = RadarCmsMatch.normalizeApi(a)
            if (!RadarCmsMatch.looksCms(api)) return@forEach
            if (seenApi.add(RadarCmsMatch.apiKey(api))) {
                candidates.add(ConfigHit(hostOf(api), api))
            }
        }
        crawl.sources.forEach { c ->
            if (seenApi.add(RadarCmsMatch.apiKey(c.api))) candidates.add(c)
        }

        val fresh = candidates.filterNot { knownApis.contains(RadarCmsMatch.apiKey(it.api)) }
        val toProbe = fresh.take(ctx.maxProbe)
        ctx.log?.invoke("点播：候选 ${candidates.size} 个，去已知库后新鲜 ${fresh.size} 个，本轮体检 ${toProbe.size} 个")
        if (fresh.size > toProbe.size) {
            notes.add("候选 ${fresh.size} 个，本轮只体检前 ${toProbe.size} 个")
        }

        val usable = mutableListOf<RadarFilmCandidate>()
        val crawlers = crawl.crawlers.map { it.toCandidate() }
        val probeBatch = 8
        for (start in toProbe.indices step probeBatch) {
            val batch = toProbe.subList(start, minOf(start + probeBatch, toProbe.size))
            ctx.onProgress?.invoke("probe", "正在体检 ${start + batch.size} / ${toProbe.size}")
            val outcomes = coroutineScope {
                batch.map { hit -> async { probe(hit, ctx.timeoutMs) } }
            }.awaitAll()
            batch.zip(outcomes).forEach { (hit, outcome) ->
                if (outcome.ok) {
                    usable += RadarFilmCandidate(
                        name = hit.name,
                        api = hit.api,
                        latency = outcome.latency,
                        categories = outcome.categories,
                        videos = outcome.videos,
                        score = outcome.score,
                    )
                }
            }
        }

        usable.sortWith(
            compareByDescending<RadarFilmCandidate> { it.score }
                .thenBy { it.latency },
        )
        ctx.log?.invoke("点播：探活通过 ${usable.size} 个")
        notes += "新增可用 ${usable.size} 个"
        return Result(usable = usable, crawlers = crawlers, notes = notes)
    }

    // ── 联网发现：GitHub 搜仓 + jsDelivr 读文件 + Bing 特征检索 ──────────

    private suspend fun scanWeb(
        cursor: Int,
        maxRepos: Int,
        timeoutMs: Long,
        onProgress: ((String, String) -> Unit)?,
    ): WebScan {
        val notes = mutableListOf<String>()
        val configs = mutableListOf<String>()
        val apis = mutableListOf<String>()
        val repos = mutableListOf<RadarRepo>()
        val seenRepo = mutableSetOf<String>()

        onProgress?.invoke("radar", "正在联网搜索配置仓库")
        val terms = (0 until 3).map { terms[(cursor + it) % terms.size] }
        for (q in terms) {
            if (repos.size >= maxRepos) break
            try {
                RadarNet.searchRepos(q, timeoutMs).forEach { r ->
                    if (repos.size >= maxRepos) return@forEach
                    if (seenRepo.add(r.full)) repos.add(r)
                }
            } catch (_: Exception) {
                notes.add("「$q」没搜成")
            }
            onProgress?.invoke("radar", "已定位 ${repos.size} 个候选配置仓库")
        }

        // 4 仓一组并发，库里 6 个文件名并发，避免一次开几十路连接。
        for (start in repos.indices step 4) {
            val batch = repos.subList(start, minOf(start + 4, repos.size))
            coroutineScope {
                batch.map { repo ->
                    async {
                        repoPaths.map { path ->
                            "https://gcore.jsdelivr.net/gh/${repo.full}@${repo.branch}/$path"
                        }.map { u ->
                            async { RadarNet.getText(u, timeoutMs)?.let { u to it } }
                        }.awaitAll().filterNotNull()
                    }
                }.awaitAll()
            }.forEach { bodies ->
                bodies.forEach { (u, body) ->
                    val out = parseBody(body, u, depth = 1)
                    apis += out.sources.map { it.api }
                    configs += out.children.filter { it.startsWith("http") && !isRepoFile(it) }
                }
            }
            onProgress?.invoke("radar", "已读 ${start + batch.size} / ${repos.size} 个仓库，拿到 ${apis.size} 个接口")
        }

        // 通道②：按接口特征串查页面，域名 + 标准路径拼候选。
        onProgress?.invoke("radar", "正在检索公开接口特征")
        try {
            val q = encode("\"api.php/provide/vod\" OR \"影视仓 配置地址\" OR \"苹果cms 采集接口\"")
            val html = RadarNet.getText("https://www.bing.com/search?q=$q&count=30", timeoutMs)
            if (html != null) {
                val hosts = mutableSetOf<String>()
                Regex("""https?://([a-zA-Z0-9.\-]{4,})/api\.php/provide/vod""", RegexOption.IGNORE_CASE)
                    .findAll(html).forEach { hosts += it.groupValues[1].lowercase() }
                Regex("""cite[^>]*>https?://([a-zA-Z0-9.\-]{4,})""", RegexOption.IGNORE_CASE)
                    .findAll(html).forEach { hosts += it.groupValues[1].lowercase() }
                var added = 0
                for (h in hosts) {
                    if (bingSkip.any { h.contains(it) }) continue
                    apis += "https://$h/api.php/provide/vod"
                    if (++added >= 30) break
                }
                if (added == 0) notes.add("检索页里没抽到接口域名")
            }
        } catch (_: Exception) {
            notes.add("检索通道没连上")
        }

        return WebScan(
            configs = dedupeUrls(configs),
            apis = dedupeUrls(apis),
            notes = notes,
        )
    }

    // ── 递归拆配置 ──────────────────────────────────────────────────────

    private suspend fun crawl(
        targets: List<String>,
        maxFetch: Int,
        timeoutMs: Long,
        onProgress: ((String, String) -> Unit)?,
    ): CrawlOutcome {
        val queue = ArrayDeque(targets.map { UrlDepth(it, depth = 3) })
        val seen = mutableSetOf<String>()
        val hits = mutableListOf<ConfigHit>()
        val crawlers = mutableListOf<ConfigHit>()
        val notes = mutableListOf<String>()
        var fetched = 0

        while (queue.isNotEmpty() && fetched < maxFetch) {
            val batch = mutableListOf<UrlDepth>()
            while (queue.isNotEmpty() && batch.size < 12 && fetched + batch.size < maxFetch) {
                val item = queue.removeFirst()
                val key = RadarCmsMatch.urlKey(item.url)
                if (key.isEmpty() || !seen.add(key)) continue
                batch.add(item)
            }
            if (batch.isEmpty()) break
            fetched += batch.size
            onProgress?.invoke("crawl", "已抓取 $fetched 个配置，拆出 ${hits.size} 个接口")

            val results = coroutineScope {
                batch.map { item ->
                    async { runCatching { RadarNet.getText(item.url, timeoutMs) }.getOrNull() to item }
                }
            }.awaitAll()

            results.forEach { (body, item) ->
                // 拉取失败的地址只进网络层诊断日志，不上屏摘要（对齐归档口径，避免把域名/路径字母串摆到界面）。
                if (body == null) {
                    return@forEach
                }
                val out = parseBody(body, item.url, item.depth)
                hits += out.sources
                crawlers += out.crawlers
                if (item.depth > 1) {
                    out.children.filter { it.startsWith("http") }.forEach {
                        queue.add(UrlDepth(it, depth = item.depth - 1))
                    }
                }
            }
        }
        return CrawlOutcome(
            sources = dedupeHits(hits),
            crawlers = dedupeHits(crawlers),
            notes = notes,
        )
    }

    // ── 正文解析 ────────────────────────────────────────────────────────

    private data class ConfigHit(val name: String, val api: String, val type: String = "cms",
                                 val spider: String = "", val jar: String = "") {
        fun toCandidate() = RadarFilmCandidate(
            name = name, api = api, type = type, spider = spider, jar = jar,
        )
    }

    private data class UrlDepth(val url: String, val depth: Int)

    private class BodyOutcome(
        val sources: List<ConfigHit> = emptyList(),
        val crawlers: List<ConfigHit> = emptyList(),
        val children: List<String> = emptyList(),
    )

    private fun parseBody(body: String, base: String, depth: Int): BodyOutcome {
        val decoded = runCatching { JsonParser.parseString(body.trim()).asJsonObject }.getOrNull()
        if (decoded == null) return parseText(body, base)

        val sources = mutableListOf<ConfigHit>()
        val crawlers = mutableListOf<ConfigHit>()
        val children = mutableListOf<String>()

        fun handle(entry: Any?) {
            if (entry is String) {
                if (entry.startsWith("http")) {
                    if (RadarCmsMatch.looksCms(entry)) {
                        sources += ConfigHit(hostOf(entry), RadarCmsMatch.normalizeApi(entry))
                    } else if (depth > 0) {
                        children += entry
                    }
                }
                return
            }
            if (entry !is Map<*, *>) return
            val api = str(entry["api"] ?: entry["url"] ?: entry["api_url"])
            val type = str(entry["type"])
            val spider = str(entry["spider"] ?: entry["spider_api"] ?: entry["spiderUrl"])
            val jar = str(entry["jar"] ?: entry["spider_jar"])
            val name = str(entry["name"] ?: entry["title"] ?: entry["key"])
            val isSpider = type == "3" || type == "4" || api.startsWith("csp_") ||
                api.lowercase().contains(".jar") || spider.isNotEmpty() ||
                jar.lowercase().endsWith(".jar")
            if (isSpider) {
                val label = name.ifBlank {
                    if (api.startsWith("http")) hostOf(api) else "爬虫源"
                }
                crawlers += ConfigHit(label, api, type = "spider", spider = spider, jar = jar)
                return
            }
            if (api.isEmpty() || !api.startsWith("http")) return
            if (RadarCmsMatch.looksCms(api)) {
                sources += ConfigHit(name.ifBlank { hostOf(api) }, RadarCmsMatch.normalizeApi(api))
            } else if (depth > 0) {
                children += api
            }
        }

        val urls = decoded.getAsJsonArray("urls")
        val sites = decoded.getAsJsonArray("sites")
        when {
            urls != null -> urls.forEach { handle(it) }
            sites != null -> sites.forEach { handle(it) }
            decoded.has("api") || decoded.has("url") -> handle(decoded)
            decoded.has("list") && decoded.has("class") ->
                sources += ConfigHit(hostOf(base), RadarCmsMatch.normalizeApi(base))
        }
        return BodyOutcome(sources, crawlers, children)
    }

    private fun parseText(body: String, base: String): BodyOutcome {
        val sources = mutableListOf<ConfigHit>()
        val links = mutableSetOf<String>()
        Regex("""https?://[^\s"'<>\\]{6,}?(?:api\.php/provide/vod|api\.php/[a-z]+/vod)[^\s"'<>\\]*""",
            RegexOption.IGNORE_CASE).findAll(body).forEach { m ->
            val api = RadarCmsMatch.normalizeApi(m.value.replace("\\/", "/"))
            if (api.startsWith("http")) sources += ConfigHit(hostOf(api), api)
        }
        Regex("""https?://[^\s"'<>]+?\.(?:json|txt)(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE)
            .findAll(body).forEach { links += it.value }
        val baseUri = runCatching { java.net.URI(base) }.getOrNull()
        Regex("""["']([^"']+\.(?:json|txt))["']""").findAll(body).forEach { m ->
            val rel = m.groupValues[1]
            if (rel.startsWith("http")) links += rel
            else if (baseUri != null) runCatching { baseUri.resolve(rel).toString() }
                .getOrNull()?.let { if (it.startsWith("http")) links += it }
        }
        return BodyOutcome(sources = sources, children = links.toList())
    }

    // ── 探活（轻量 CMS 请求） ────────────────────────────────────────────

    private data class ProbeOutcome(
        val ok: Boolean,
        val latency: Int,
        val categories: Int,
        val videos: Int,
        val score: Int,
    )

    private suspend fun probe(hit: ConfigHit, timeoutMs: Long): ProbeOutcome {
        val start = System.currentTimeMillis()
        if (looksNonCmsHost(hostOf(hit.api))) return ProbeOutcome(false, 0, 0, 0, 0)
        val outcome = runCatching {
            val url = appendListUrl(hit.api)
            val body = RadarNet.getText(url, timeoutMs) ?: return@runCatching null
            val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            val list: JsonArray = json?.getAsJsonArray("list") ?: JsonArray()
            val classes: JsonArray = json?.getAsJsonArray("class") ?: JsonArray()
            var videos = 0
            list.forEach { el ->
                val o = el as? JsonObject
                val vodId = o?.get("vod_id")?.asString.orEmpty()
                if (vodId.isNotBlank()) videos++
            }
            // 有影片条目才算活；空壳分类表不计。
            if (videos <= 0) return@runCatching ProbeOutcome(false, 0, 0, 0, 0)
            val lat = (System.currentTimeMillis() - start).toInt()
            val classCount = classes.count()
            val catScore = (classCount.coerceIn(0, 60) / 60.0 * 30).toInt()
            val speedScore = (40 - lat / 50).coerceIn(0, 40)
            val score = 30 + catScore + speedScore
            ProbeOutcome(true, lat, classCount, videos, score)
        }
        return outcome.getOrNull() ?: ProbeOutcome(false, 0, 0, 0, 0)
    }

    private fun appendListUrl(api: String): String {
        val sep = if (api.contains('?')) '&' else '?'
        return "$api${sep}ac=list"
    }

    // ── 去重 / 工具 ──────────────────────────────────────────────────────

    private fun dedupeHits(hits: List<ConfigHit>): List<ConfigHit> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<ConfigHit>()
        hits.forEach { h ->
            val key = h.api.ifBlank { "${h.spider}|${h.jar}|${h.name}".lowercase() }
            if (seen.add(key)) out += h
        }
        return out
    }

    private fun dedupeUrls(urls: List<String>): List<String> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<String>()
        urls.forEach { u ->
            val k = RadarCmsMatch.urlKey(u)
            if (k.isNotEmpty() && seen.add(k)) out += u
        }
        return out
    }

    private fun hostOf(api: String): String =
        runCatching { java.net.URI(api).host }.getOrNull().orEmpty().ifBlank { api }

    private fun isRepoFile(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("jsdelivr.net/gh/") || u.contains("raw.githubusercontent.com")
    }

    private fun str(v: Any?): String = v?.toString()?.trim().orEmpty()

    private fun encode(raw: String): String =
        java.net.URLEncoder.encode(raw, "UTF-8").replace("+", "%20")

    private data class WebScan(val configs: List<String>, val apis: List<String>, val notes: List<String>)
    private data class CrawlOutcome(
        val sources: List<ConfigHit>,
        val crawlers: List<ConfigHit>,
        val notes: List<String>,
    )
}
