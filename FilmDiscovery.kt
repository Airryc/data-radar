package dev.dataradar.radar

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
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

    /** 一轮发现结果：configs 是待上交的配置快照（多源仓库 + 单源配置）。 */
    data class Result(
        val configs: List<RadarRepoCandidate> = emptyList(),
        val repoCount: Int = 0,
        val singleCount: Int = 0,
        val notes: List<String> = emptyList(),
    )

    suspend fun discover(
        ctx: RadarRunInput,
        knownApis: Set<String>,
        cursor: Int,
    ): Result {
        val notes = mutableListOf<String>()
        if (!ctx.findRepos && !ctx.findSingles) return Result()
        val targets = mutableListOf<String>()
        val directApis = mutableListOf<String>()
        val repoHits = mutableListOf<RadarRepoCandidate>()
        val knownRepoKeys = ctx.knownRepoUrls
            .map { RadarCmsMatch.repoKey(it) }
            .filter { it.isNotEmpty() }
            .toSet()
        val knownApiKeys = knownApis.map { RadarCmsMatch.apiKey(it) }.filter { it.isNotEmpty() }.toSet()

        ctx.urls.filter { it.trim().startsWith("http") }.forEach { targets.add(it.trim()) }
        ctx.log?.invoke("点播：种子地址 ${targets.size} 个，webRadar=${ctx.webRadar}，找仓库=${ctx.findRepos}，找单源=${ctx.findSingles}")

        if (ctx.webRadar) {
            val scan = scanWeb(cursor, ctx.radarRepos, ctx.timeoutMs, ctx.onProgress)
            notes.addAll(scan.notes)
            targets += scan.configs.take(24)
            directApis += scan.apis.take(40)
            repoHits += scan.repos
            ctx.log?.invoke("点播：联网扫仓拿到配置 ${scan.configs.size} 个、仓库 ${scan.repos.size} 个、直连接口 ${scan.apis.size} 个")
        }
        if (targets.isNotEmpty()) {
            val crawl = crawl(targets, ctx.maxFetch, ctx.timeoutMs, ctx.onProgress)
            notes.addAll(crawl.notes)
            repoHits += crawl.repos
            directApis += crawl.sources.map { it.api }
            ctx.log?.invoke("点播：爬取拆出仓库 ${crawl.repos.size} 个、直连接口 ${crawl.sources.size} 个")
        }

        val allRepoHits = dedupeRepos(repoHits)

        // ── 多源仓库：体检后分档，只有明确全死且没有其它来源类型的才跳过 ──
        val multiRepos = mutableListOf<RadarRepoCandidate>()
        if (ctx.findRepos) {
            val freshMultiCount = allRepoHits.count {
                !it.single && !knownRepoKeys.contains(RadarCmsMatch.repoKey(it.url))
            }
            val multiCandidates = allRepoHits
                .filterNot { it.single }
                .filterNot { knownRepoKeys.contains(RadarCmsMatch.repoKey(it.url)) }
                .take(MAX_REPO_CHECKS)
            val checked = mutableListOf<CheckedRepo>()
            for (repo in multiCandidates) {
                val health = checkRepoHealth(repo, ctx.timeoutMs, ctx.onProgress)
                ctx.log?.invoke(
                    "仓库体检 ${repo.name}: ${healthTierLabel(health.tier)}，" +
                        "探活 ${health.healthy}/${health.probeable}（已测 ${health.probed}，临时异常 ${health.uncertain}，" +
                        "明确失败 ${health.definiteFail}${if (health.budgetHit) "，超预算" else ""}${if (health.capped) "，超出上限" else ""}）"
                )
                checked += CheckedRepo(repo, health)
            }
            val kept = checked
                .filter { it.health.tier != RepoHealthTier.DEAD }
                .sortedWith(
                    compareBy<CheckedRepo> { healthRank(it.health.tier) }
                        .thenByDescending { it.health.healthy }
                        .thenByDescending { it.candidate.sourceCount }
                )
            val finalKept = kept.take(MAX_REPOS)
            multiRepos += finalKept.map { it.candidate }
            val ok = finalKept.count { it.health.tier == RepoHealthTier.OK }
            val partial = finalKept.count { it.health.tier == RepoHealthTier.PARTIAL }
            val unverified = finalKept.count { it.health.tier == RepoHealthTier.UNVERIFIED }
            val dead = checked.count { it.health.tier == RepoHealthTier.DEAD }
            notes += "仓库 ${multiRepos.size} 个（可用 $ok / 少量可用 $partial / 未验证 $unverified，不可用跳过 $dead）"
            if (freshMultiCount > MAX_REPO_CHECKS) {
                notes += "仓库候选 ${freshMultiCount} 个，本轮只体检前 ${MAX_REPO_CHECKS} 个"
            }
        }

        // ── 单源：直连接口 + 配置里拆出的单个 CMS 源，全部逐个探活，只交活的 ──
        val singleConfigs = mutableListOf<RadarRepoCandidate>()
        if (ctx.findSingles) {
            val configSources = when {
                // 只找单源：把搜到的仓库配置里的单个 CMS 源全拆出来判活，不交仓库本体。
                !ctx.findRepos -> allRepoHits
                // 仓库与单源同开：只拆「本身就是单源」的配置，不重复拆多源仓库里的源。
                else -> allRepoHits.filter { it.single }
            }
            val extracted = configSources.flatMap { extractCmsSites(it.raw, it.name) }
            val seenApi = mutableSetOf<String>()
            val candidates = mutableListOf<ConfigHit>()
            fun addCandidate(rawApi: String, name: String = "") {
                val api = RadarCmsMatch.normalizeApi(rawApi)
                if (!RadarCmsMatch.looksCms(api)) return
                if (looksNonCmsHost(hostOf(api))) return
                val key = RadarCmsMatch.apiKey(api)
                if (knownApiKeys.contains(key)) return
                if (!seenApi.add(key)) return
                candidates += ConfigHit(name.ifBlank { hostOf(api) }, api)
            }
            directApis.forEach { addCandidate(it) }
            extracted.forEach { addCandidate(it.api, it.name) }

            val toProbe = candidates.take(ctx.maxProbe)
            ctx.log?.invoke("点播：单源候选 ${candidates.size} 个，去已知库后待体检 ${toProbe.size} 个")
            if (candidates.size > toProbe.size) {
                notes.add("单源候选 ${candidates.size} 个，本轮只体检前 ${toProbe.size} 个")
            }

            val usable = mutableListOf<RadarFilmCandidate>()
            val probeBatch = 8
            for (start in toProbe.indices step probeBatch) {
                val batch = toProbe.subList(start, minOf(start + probeBatch, toProbe.size))
                ctx.onProgress?.invoke("probe", "正在体检单源 ${start + batch.size} / ${toProbe.size}")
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
            usable.take(MAX_SINGLE_CONFIGS).forEach { c ->
                singleConfigs += RadarRepoCandidate(
                    name = c.name,
                    url = "",
                    raw = singleConfigRaw(c.name, c.api),
                    sourceCount = 1,
                    single = true,
                )
            }
            notes += "单源 ${singleConfigs.size} 个（判活通过）"
        }

        val configs = multiRepos + singleConfigs
        ctx.log?.invoke("点播：待上交配置 ${configs.size} 个（仓库 ${multiRepos.size} / 单源 ${singleConfigs.size}）")
        return Result(
            configs = configs,
            repoCount = multiRepos.size,
            singleCount = singleConfigs.size,
            notes = notes,
        )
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
        val repos = mutableListOf<RadarRepoCandidate>()
        val searchRepos = mutableListOf<RadarRepo>()
        val seenRepo = mutableSetOf<String>()

        onProgress?.invoke("radar", "正在联网搜索配置仓库")
        val terms = (0 until 3).map { terms[(cursor + it) % terms.size] }
        for (q in terms) {
            if (searchRepos.size >= maxRepos) break
            try {
                RadarNet.searchRepos(q, timeoutMs).forEach { r ->
                    if (searchRepos.size >= maxRepos) return@forEach
                    if (seenRepo.add(r.full)) searchRepos.add(r)
                }
            } catch (_: Exception) {
                notes.add("「$q」没搜成")
            }
            onProgress?.invoke("radar", "已定位 ${searchRepos.size} 个候选配置仓库")
        }

        // 4 仓一组并发，库里 6 个文件名并发，避免一次开几十路连接。
        for (start in searchRepos.indices step 4) {
            val batch = searchRepos.subList(start, minOf(start + 4, searchRepos.size))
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
                // 命中多个配置文件时，一个 GitHub 仓库只挑解析出有效站点最多的那一个地址，连同正文一起上交。
                var bestUrl = ""
                var bestRaw = ""
                var bestCount = 0
                bodies.forEach { (u, body) ->
                    val out = parseBody(body, u, depth = 1)
                    configs += out.children.filter { it.startsWith("http") && !isRepoFile(it) }
                    val count = sitesConfigCount(body) ?: 0
                    if (count >= REPO_MIN_SOURCES && count > bestCount) {
                        bestUrl = u
                        bestRaw = body
                        bestCount = count
                    }
                }
                if (bestUrl.isNotEmpty()) {
                    repos += RadarRepoCandidate(
                        name = repoLabel(bestUrl),
                        url = bestUrl,
                        raw = bestRaw,
                        sourceCount = bestCount,
                        single = false,
                    )
                }
            }
            onProgress?.invoke("radar", "已读 ${start + batch.size} / ${searchRepos.size} 个仓库，发现 ${repos.size} 个配置仓库")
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
            repos = dedupeRepos(repos),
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
        val repos = mutableListOf<RadarRepoCandidate>()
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
                val configCount = sitesConfigCount(body) ?: 0
                if (configCount > 0) {
                    // 宿主能直接解析的 sites 配置：连同正文一起作为配置快照候选；不再拆成散源。
                    repos += RadarRepoCandidate(
                        name = repoLabel(item.url),
                        url = item.url,
                        raw = body,
                        sourceCount = configCount,
                        single = configCount <= 1,
                    )
                } else {
                    hits += out.sources
                    crawlers += out.crawlers
                }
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
            repos = dedupeRepos(repos),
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
        /** 正文是不是一份配置（含 sites / urls 字段）。 */
        val isConfig: Boolean = false,
    )

    private fun parseBody(body: String, base: String, depth: Int): BodyOutcome =
        // 外部配置内容不可信：单份配置字段类型异常（如 sites 不是数组）只当这一份没解析出东西，不能拖垮整条点播链路。
        runCatching { parseBodyChecked(body, base, depth) }
            .getOrElse { runCatching { parseText(body, base) }.getOrDefault(BodyOutcome()) }

    private fun parseBodyChecked(body: String, base: String, depth: Int): BodyOutcome {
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

        val urls = decoded.get("urls")?.takeIf { it.isJsonArray }?.asJsonArray
        val sites = decoded.get("sites")?.takeIf { it.isJsonArray }?.asJsonArray
        val isConfig = urls != null || sites != null
        when {
            urls != null -> urls.forEach { handle(it) }
            sites != null -> sites.forEach { handle(it) }
            decoded.has("api") || decoded.has("url") -> handle(decoded)
            decoded.has("list") && decoded.has("class") ->
                sources += ConfigHit(hostOf(base), RadarCmsMatch.normalizeApi(base))
        }
        return BodyOutcome(sources, crawlers, children, isConfig)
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

    private enum class ProbeState { OK, FAILED, UNKNOWN }

    private data class ProbeOutcome(
        val ok: Boolean,
        val latency: Int,
        val categories: Int,
        val videos: Int,
        val score: Int,
        val state: ProbeState = if (ok) ProbeState.OK else ProbeState.FAILED,
    )

    private suspend fun probe(hit: ConfigHit, timeoutMs: Long): ProbeOutcome {
        val start = System.currentTimeMillis()
        if (looksNonCmsHost(hostOf(hit.api))) return ProbeOutcome(false, 0, 0, 0, 0, ProbeState.FAILED)
        val fetch = RadarNet.getTextDetailed(appendListUrl(hit.api), timeoutMs)
        val body = fetch.body
        if (body == null) {
            // 超时 / 连接异常 / 403 / 429 / 5xx 归为临时异常，不能直接判死；404 / 410 等明确失败。
            return ProbeOutcome(false, 0, 0, 0, 0, if (fetch.transient) ProbeState.UNKNOWN else ProbeState.FAILED)
        }
        val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return ProbeOutcome(false, 0, 0, 0, 0, ProbeState.UNKNOWN)
        val list: JsonArray = json.get("list")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
        val classes: JsonArray = json.get("class")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
        var videos = 0
        list.forEach { el ->
            val o = el as? JsonObject
            val vodId = (o?.get("vod_id") as? JsonPrimitive)?.asString.orEmpty()
            if (vodId.isNotBlank()) videos++
        }
        // 返回了合法 JSON 但没有影片条目：空壳接口，判明确失败。
        if (videos <= 0) return ProbeOutcome(false, 0, 0, 0, 0, ProbeState.FAILED)
        val lat = (System.currentTimeMillis() - start).toInt()
        val classCount = classes.count()
        val catScore = (classCount.coerceIn(0, 60) / 60.0 * 30).toInt()
        val speedScore = (40 - lat / 50).coerceIn(0, 40)
        val score = 30 + catScore + speedScore
        return ProbeOutcome(true, lat, classCount, videos, score, ProbeState.OK)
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

    private fun dedupeRepos(repos: List<RadarRepoCandidate>): List<RadarRepoCandidate> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<RadarRepoCandidate>()
        repos.forEach { r ->
            val k = RadarCmsMatch.repoKey(r.url)
            if (k.isNotEmpty() && seen.add(k)) out += r
        }
        return out
    }

    /** 仓库展示名：GitHub / jsDelivr 地址取 owner/repo，其余取域名。 */
    private fun repoLabel(url: String): String {
        val lower = url.lowercase()
        val path = when {
            lower.contains("jsdelivr.net/gh/") -> url.substringAfter("jsdelivr.net/gh/")
            lower.contains("raw.githubusercontent.com/") -> url.substringAfter("raw.githubusercontent.com/")
            else -> ""
        }.substringBefore('?').substringBefore('#')
        if (path.isNotBlank()) {
            val parts = path.substringBefore('@').trim('/').split('/')
            if (parts.size >= 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                return parts[0] + "/" + parts[1]
            }
        }
        return hostOf(url)
    }

    /** 宿主可解析的配置：JSON 对象且含 sites 数组；返回可计入的站点条目数，非配置返回 null。 */
    private fun sitesConfigCount(body: String): Int? {
        val obj = runCatching { JsonParser.parseString(body.trim()).asJsonObject }.getOrNull() ?: return null
        val sites = obj.get("sites")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        var count = 0
        sites.forEach { el ->
            val site = el as? JsonObject ?: return@forEach
            val name = jsonStr(site.get("name"))
            val api = jsonStr(site.get("api"))
            if (name.isNotBlank() || api.isNotBlank()) count++
        }
        return count
    }

    /** 从配置正文的 sites 里拆出可探活的单个 CMS 源（type=3/4、JAR、爬虫源不算）。 */
    private fun parseSites(raw: String): List<SiteEntry> {
        val obj = runCatching { JsonParser.parseString(raw.trim()).asJsonObject }.getOrNull() ?: return emptyList()
        val sites = obj.get("sites")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        val out = mutableListOf<SiteEntry>()
        sites.forEach { el ->
            val site = el as? JsonObject ?: return@forEach
            val name = jsonStr(site.get("name"))
            val api = RadarCmsMatch.normalizeApi(jsonStr(site.get("api") ?: site.get("url")))
            val type = jsonStr(site.get("type"))
            val spider = jsonStr(site.get("spider") ?: site.get("spider_api") ?: site.get("spiderUrl"))
            val jar = jsonStr(site.get("jar") ?: site.get("spider_jar"))
            val isSpider = type == "3" || type == "4" || api.startsWith("csp_") ||
                api.lowercase().contains(".jar") || spider.isNotEmpty() || jar.lowercase().endsWith(".jar")
            val isCms = api.startsWith("http") && !isSpider && !looksNonCmsHost(hostOf(api)) &&
                RadarCmsMatch.looksCms(api)
            if (name.isNotBlank() || api.isNotBlank()) out += SiteEntry(name = name, api = api, isCms = isCms)
        }
        return out
    }

    private fun extractCmsSites(raw: String, fallbackName: String): List<ConfigHit> =
        parseSites(raw).filter { it.isCms }
            .map { ConfigHit(it.name.ifBlank { fallbackName.ifBlank { hostOf(it.api) } }, it.api) }

    private enum class RepoHealthTier { OK, PARTIAL, UNVERIFIED, DEAD }

    private data class RepoHealth(
        val tier: RepoHealthTier,
        val healthy: Int,
        val probeable: Int,
        val probed: Int,
        val uncertain: Int,
        val definiteFail: Int,
        val capped: Boolean,
        val budgetHit: Boolean,
        val earlyStop: Boolean,
        val nonCms: Int,
    )

    private data class CheckedRepo(val candidate: RadarRepoCandidate, val health: RepoHealth)

    private fun healthRank(tier: RepoHealthTier): Int = when (tier) {
        RepoHealthTier.OK -> 0
        RepoHealthTier.PARTIAL -> 1
        RepoHealthTier.UNVERIFIED -> 2
        RepoHealthTier.DEAD -> 3
    }

    private fun healthTierLabel(tier: RepoHealthTier): String = when (tier) {
        RepoHealthTier.OK -> "可用"
        RepoHealthTier.PARTIAL -> "少量可用"
        RepoHealthTier.UNVERIFIED -> "未验证"
        RepoHealthTier.DEAD -> "不可用"
    }

    /**
     * 仓库体检：对配置里的 CMS 源做限时全量探活（不抽样判死）。
     * 先并发扫一批，找到 2 个可用即提前通过；找不到就继续扫完全部，只有全部明确失败且没有其它类型源才判不可用。
     * 超时 / 限流 / 5xx 记为未验证，不误杀；超过单仓探测上限或时间预算也只标未验证。
     */
    private suspend fun checkRepoHealth(
        repo: RadarRepoCandidate,
        timeoutMs: Long,
        onProgress: ((String, String) -> Unit)?,
    ): RepoHealth {
        val sites = parseSites(repo.raw)
        val cmsHits = dedupeHits(
            sites.filter { it.isCms }.map { ConfigHit(it.name.ifBlank { hostOf(it.api) }, it.api) }
        )
        val nonCms = sites.count { !it.isCms }
        if (cmsHits.isEmpty()) {
            return RepoHealth(RepoHealthTier.UNVERIFIED, 0, 0, 0, 0, 0, false, false, false, nonCms)
        }
        val probeList = cmsHits.take(MAX_REPO_PROBE)
        val capped = cmsHits.size > probeList.size
        val probeTimeout = minOf(timeoutMs.coerceAtLeast(1200L), REPO_PROBE_TIMEOUT_MS)
        val startedAt = System.currentTimeMillis()
        var healthy = 0
        var uncertain = 0
        var definiteFail = 0
        var probed = 0
        var budgetHit = false
        var earlyStop = false
        var idx = 0
        while (idx < probeList.size) {
            if (System.currentTimeMillis() - startedAt >= REPO_PROBE_BUDGET_MS) {
                budgetHit = true
                break
            }
            val end = minOf(idx + REPO_PROBE_BATCH, probeList.size)
            val batch = probeList.subList(idx, end)
            onProgress?.invoke("probe", "正在体检仓库 ${repo.name} ${idx + 1}-$end / ${probeList.size}")
            val outcomes = coroutineScope {
                batch.map { hit -> async { probe(hit, probeTimeout) } }.awaitAll()
            }
            outcomes.forEach { o ->
                probed++
                when (o.state) {
                    ProbeState.OK -> healthy++
                    ProbeState.UNKNOWN -> uncertain++
                    ProbeState.FAILED -> definiteFail++
                }
            }
            if (healthy >= REPO_ACCEPT_GOOD) {
                earlyStop = true
                break
            }
            idx = end
        }
        val allCmsProbed = !earlyStop && !budgetHit && !capped && probed >= probeList.size
        val tier = when {
            healthy >= REPO_ACCEPT_GOOD || (cmsHits.size == 1 && healthy == 1) -> RepoHealthTier.OK
            healthy == 1 -> RepoHealthTier.PARTIAL
            // 只有全部 CMS 源都明确失败、且没有超时 / 限流 / 非 CMS 源时才判不可用。
            allCmsProbed && uncertain == 0 && nonCms == 0 && definiteFail > 0 -> RepoHealthTier.DEAD
            else -> RepoHealthTier.UNVERIFIED
        }
        return RepoHealth(
            tier = tier,
            healthy = healthy,
            probeable = cmsHits.size,
            probed = probed,
            uncertain = uncertain,
            definiteFail = definiteFail,
            capped = capped,
            budgetHit = budgetHit,
            earlyStop = earlyStop,
            nonCms = nonCms,
        )
    }

    private data class SiteEntry(val name: String, val api: String, val isCms: Boolean)

    /** 把一条探活通过的 CMS 接口包装成宿主可直接导入的最小单源配置。 */
    private fun singleConfigRaw(name: String, api: String): String =
        JsonObject().apply {
            add("sites", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("name", name)
                    addProperty("api", api)
                })
            })
        }.toString()

    private fun jsonStr(el: JsonElement?): String = when {
        el == null || el.isJsonNull -> ""
        el.isJsonPrimitive -> runCatching { el.asString }.getOrDefault(el.toString()).trim()
        else -> el.toString().trim()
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

    private data class WebScan(
        val configs: List<String>,
        val apis: List<String>,
        val notes: List<String>,
        val repos: List<RadarRepoCandidate> = emptyList(),
    )
    private data class CrawlOutcome(
        val sources: List<ConfigHit>,
        val crawlers: List<ConfigHit>,
        val notes: List<String>,
        val repos: List<RadarRepoCandidate> = emptyList(),
    )

    /** 配置仓门槛：解析出至少 2 个有效站点才作为多源仓库；每轮最多上交 10 个仓库、10 个单源。 */
    private const val REPO_MIN_SOURCES = 2
    private const val MAX_REPOS = 10
    private const val MAX_REPO_CHECKS = 24
    private const val MAX_REPO_PROBE = 60
    private const val REPO_PROBE_BATCH = 8
    private const val REPO_PROBE_TIMEOUT_MS = 2500L
    private const val REPO_PROBE_BUDGET_MS = 8000L
    private const val REPO_ACCEPT_GOOD = 2
    private const val MAX_SINGLE_CONFIGS = 10
}
