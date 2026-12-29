package dev.dataradar.radar

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream

/**
 * 一个 GitHub 仓库（搜索结果的精简形态）。
 *
 * @param pushedAt GitHub `pushed_at`（ISO 时间串），用于拉回后按近期推送弱排序；空串排末尾。
 */
data class RadarRepo(val full: String, val branch: String, val pushedAt: String = "") {
    /** 仓库短名（`owner/name` 的最后一段）。 */
    val short: String get() = full.substringAfterLast('/')
}

/** 线路探活结果：只判断通不通 + 多快，不下载整段。 */
data class RadarProbe(val ok: Boolean, val ms: Long, val status: Int)

/**
 * Data Radar 自包含联网层（分叉 1 甲：插件内用 JDK 网络实现，不引用运行环境 App 类）。
 *
 * 对齐归档 `radar_web.dart` + `net.dart` 口径：GitHub 仓库搜索、jsDelivr 列文件树、
 * GitHub raw 镜像轮换读文、首块探活。这里不含任何写死的源地址——查询词是能力描述，
 * 镜像只是转发通道。
 */
object RadarNet {

    /** 可选诊断回调：拉取失败时落异常类名 + 消息，供运行环境诊断日志排障；空 = 不落日志。 */
    @Volatile var diagnostic: ((String) -> Unit)? = null

    /** 本轮共享文本缓存：三条发现链路同一轮内复用同一 URL 的结果，减少重复拉取与 GitHub 限流压力。 */
    private val cacheLock = Any()
    private val runCache = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 40
    }
    private const val MAX_CACHE_TEXT = 200 * 1024
    @Volatile private var runCacheEnabled = false

    /** GitHub 搜索被 403/429 限流后，本轮剩余搜索直接跳过，避免白白撞配额。 */
    @Volatile private var searchBlockedUntil = 0L
    private const val GITHUB_BACKOFF_MS = 60_000L
    private const val GZIP_MAX_BYTES = 2 * 1024 * 1024

    /** 一轮开始：清空本轮缓存与限流状态；必须在 finally 调 [endRun]。 */
    fun beginRun() {
        synchronized(cacheLock) { runCache.clear() }
        runCacheEnabled = true
        searchBlockedUntil = 0L
    }

    /** 一轮结束：清理缓存、诊断回调与限流状态，避免跨轮/并发串状态。 */
    fun endRun() {
        runCacheEnabled = false
        synchronized(cacheLock) { runCache.clear() }
        searchBlockedUntil = 0L
        diagnostic = null
    }

    /** 归档 `net.dart` 默认 UA：Android TV 指纹（部分采集站对桌面 UA 敏感）。 */
    private const val UA =
        "Mozilla/5.0 (Linux; Android 12; TV) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"

    /** 单文件拉取字节上限：验真只需前若干频道/条目，超大表截断即可，避免慢链路上整表下载堵死。 */
    private const val MAX_BODY_BYTES = 512 * 1024

    /** jsDelivr 边缘域名（gcore 已在插件 HttpURLConnection 下验通；fastly 握手有 reset 风险，置次位；主域 cdn 不通）。 */
    private val jsDelivrEdges = listOf("gcore.jsdelivr.net", "fastly.jsdelivr.net")

    /** GitHub raw 转发入口（只做转发，不是源地址）。 */
    private const val GH_PROXY = "https://gh-proxy.com/"

    private fun isGhRawUrl(url: String): Boolean =
        url.startsWith("https://raw.githubusercontent.com/")

    /** 解析 raw 直连地址 →（owner/repo, branch, path）；非 raw 返回 null。 */
    private fun parseRaw(url: String): Triple<String, String, String>? {
        val parts = url.split("/")
        // https: / "" / raw.githubusercontent.com / owner / repo / branch / path...
        if (parts.size < 6 || parts[2] != "raw.githubusercontent.com") return null
        val owner = parts[3]; val repo = parts[4]; val branch = parts[5]
        val path = parts.drop(6).joinToString("/")
        if (owner.isEmpty() || repo.isEmpty() || branch.isEmpty() || path.isEmpty()) return null
        return Triple("$owner/$repo", branch, path)
    }

    /** GitHub raw 地址可读入口链：fastly/gcore jsDelivr 边缘 → gh-proxy 转发 → raw 直连兜底。 */
    fun ghTries(url: String): List<String> {
        val parsed = parseRaw(url) ?: return listOf(url)
        val (repoFull, branch, path) = parsed
        return buildList {
            jsDelivrEdges.forEach { edge -> add("https://$edge/gh/$repoFull@$branch/$path") }
            add("$GH_PROXY$url")
            add(url)
        }
    }

    /** 给 GitHub raw 地址套第一个可达边缘入口，作为默认可读地址。 */
    fun pubUrl(url: String): String {
        val parsed = parseRaw(url) ?: return url
        val (repoFull, branch, path) = parsed
        return "https://${jsDelivrEdges.first()}/gh/$repoFull@$branch/$path"
    }

    /** GitHub 文件原始地址（拉二进制时再按入口链重试）。 */
    fun rawUrl(repo: RadarRepo, path: String): String =
        "https://raw.githubusercontent.com/${repo.full}/${repo.branch}/$path"

    // ── 基础 HTTP ────────────────────────────────────────────────────────

    private fun open(url: String, timeoutMs: Long, accept: String?): HttpURLConnection {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs.toInt()
        conn.readTimeout = timeoutMs.toInt()
        conn.requestMethod = "GET"
        // 显式跟随 301/302 重定向（归档 Dart HttpClient 默认即跟随）；跨 host 一并跟。
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", UA)
        accept?.let { conn.setRequestProperty("Accept", it) }
        return conn
    }

    /** 拉文本；非 2xx / 异常返回 null。统一按 UTF-8 解码，容错乱码（频道表 / 配置专用）。本轮内按 URL 复用。 */
    fun getText(url: String, timeoutMs: Long, accept: String? = null): String? {
        val cacheKey = "${accept.orEmpty()}|$url"
        if (runCacheEnabled) {
            synchronized(cacheLock) { runCache[cacheKey] }?.let { return it }
        }
        val bytes = getBytes(url, timeoutMs, accept) ?: return null
        val text = String(bytes, StandardCharsets.UTF_8)
        if (runCacheEnabled && text.isNotEmpty() && text.length <= MAX_CACHE_TEXT) {
            synchronized(cacheLock) { runCache[cacheKey] = text }
        }
        return text
    }

    /** 带状态的文本拉取结果：供探活区分「明确失败」与「临时异常 / 超时」。 */
    data class TextFetch(val body: String?, val status: Int, val transient: Boolean)

    /**
     * 探活用文本拉取：返回 HTTP 状态，并把超时 / 连接异常 / 限流 / 5xx 归为临时异常；
     * 404 / 410 等明确 4xx 返回非临时失败，正文解析交给调用方判断。
     */
    fun getTextDetailed(url: String, timeoutMs: Long): TextFetch {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(url, timeoutMs, null)
            val code = conn.responseCode
            if (code < 200 || code >= 300) {
                val transient = code == 403 || code == 408 || code == 425 || code == 429 || code >= 500
                return TextFetch(null, code, transient)
            }
            val raw = readLimited(conn.inputStream, timeoutMs, MAX_BODY_BYTES)
            val gz = conn.contentEncoding?.equals("gzip", true) == true
            val bytes = if (gz) decodeGzipLimited(raw) ?: return TextFetch(null, code, true) else raw
            TextFetch(String(bytes, StandardCharsets.UTF_8), code, false)
        } catch (_: Exception) {
            TextFetch(null, 0, true)
        } finally {
            conn?.disconnect()
        }
    }

    /** 拉原始字节；EPG 多为 gzip，调用方按需解压。非 2xx / 异常返回 null。 */
    fun getBytes(url: String, timeoutMs: Long, accept: String? = null, maxBytes: Int = MAX_BODY_BYTES): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(url, timeoutMs, accept)
            val code = conn.responseCode
            if (code < 200 || code >= 300) {
                if ((code == 403 || code == 429) && url.contains("api.github.com/", ignoreCase = true)) {
                    searchBlockedUntil = System.currentTimeMillis() + GITHUB_BACKOFF_MS
                    diagnostic?.invoke("GitHub 搜索被限流 $code，本轮暂停后续搜索")
                }
                diagnostic?.invoke("GET 非 2xx $code $url")
                return null
            }
            val raw = readLimited(conn.inputStream, timeoutMs, maxBytes)
            val gz = conn.contentEncoding?.equals("gzip", true) == true
            if (gz) decodeGzipLimited(raw) ?: return null else raw
        } catch (e: Exception) {
            diagnostic?.invoke("GET 失败 $url：${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** gzip 解压带字节上限，避免压缩炸弹把内存撑爆；超限或损坏返回 null。 */
    fun decodeGzipLimited(bytes: ByteArray, maxBytes: Int = GZIP_MAX_BYTES): ByteArray? = try {
        GZIPInputStream(bytes.inputStream()).use { ins ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (out.size() < maxBytes) {
                val n = ins.read(buf)
                if (n == -1) break
                out.write(buf, 0, minOf(n, maxBytes - out.size()))
            }
            out.toByteArray()
        }
    } catch (_: Exception) {
        null
    }

    /**
     * 整体 deadline 读取（对齐归档 Dart `client.get().timeout(...)` 的总时长语义）：
     * HttpURLConnection 的 readTimeout 只是读间隔超时，慢流持续流入不会触发，
     * 大表会被 `readBytes` 无限下载堵死。这里每块检查总时长上限，并按字节上限截断。
     */
    private fun readLimited(
        input: java.io.InputStream,
        timeoutMs: Long,
        maxBytes: Int,
    ): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        input.use { ins ->
            while (out.size() < maxBytes) {
                if (System.currentTimeMillis() > deadline) throw java.io.IOException("read deadline $timeoutMs ms")
                val n = ins.read(buf)
                if (n == -1) break
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    /**
     * 首块探活：只取前 2KB 测首字节时间，不下载整段。
     * 200 / 206 且首块非空才算通；失败只记没活，不带崩整轮。
     */
    fun probe(url: String, timeoutMs: Long): RadarProbe {
        val start = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        return try {
            conn = open(url, timeoutMs, null)
            conn.setRequestProperty("Range", "bytes=0-2047")
            val code = conn.responseCode
            val headOk = code == 200 || code == 206
            // readNBytes 是 API 33 方法，minSdk 24 会抛 NoSuchMethodError；用 read() 读首字节判空。
            val first = conn.inputStream.use { it.read() != -1 }
            RadarProbe(ok = headOk && first, ms = System.currentTimeMillis() - start, status = code)
        } catch (_: Exception) {
            RadarProbe(ok = false, ms = System.currentTimeMillis() - start, status = 0)
        } finally {
            conn?.disconnect()
        }
    }

    /** 读一个文本地址：不通就按顺序换代理 / jsDelivr。返回（正文, 实际读通地址）。 */
    fun readUrl(url: String, timeoutMs: Long): Pair<String?, String> {
        val t = if (timeoutMs > 8_000) 8_000 else timeoutMs
        for (u in ghTries(url)) {
            val text = getText(u, t) ?: continue
            if (text.trim().isNotEmpty()) return text to u
        }
        return null to url
    }

    /** 读原始字节（镜像回退版，供 EPG gzip 节目单）；返回（字节, 实际读通地址）。 */
    fun readBytes(url: String, timeoutMs: Long): Pair<ByteArray?, String> {
        val t = if (timeoutMs > 8_000) 8_000 else timeoutMs
        for (u in ghTries(url)) {
            val bytes = getBytes(u, t) ?: continue
            if (bytes.isNotEmpty()) return bytes to u
        }
        return null to url
    }

    // ── 仓库搜索与文件树 ─────────────────────────────────────────────────

    /**
     * GitHub 仓库搜索。
     *
     * 不在查询里拼 `pushed:>日期` 硬过滤：该限定符在部分出口会被后端整段降级成 0 条。
     * 新鲜度改为拉回后按 [RadarRepo.pushedAt] 近期优先弱排序，老仓靠后、不被剔除。
     */
    fun searchRepos(term: String, timeoutMs: Long, perPage: Int = 8): List<RadarRepo> {
        if (System.currentTimeMillis() < searchBlockedUntil) return emptyList()
        val q = encode("$term in:name,description")
        val url = "https://api.github.com/search/repositories?q=$q&sort=stars&order=desc&per_page=$perPage"
        val body = getText(url, timeoutMs, accept = "application/vnd.github+json") ?: return emptyList()
        return parseRepoHits(JsonParser.parseString(body).asJsonObject)
    }

    /** 解析 GitHub 搜索响应 →（full_name, 默认分支, pushed_at）；按推送时间近期优先弱排序。 */
    fun parseRepoHits(json: JsonObject?): List<RadarRepo> {
        val out = mutableListOf<RadarRepo>()
        val items = json?.get("items") as? JsonArray ?: return out
        for (e in items) {
            val obj = e as? JsonObject ?: continue
            val full = obj.get("full_name")?.asString.orEmpty()
            if (full.isEmpty() || !full.contains('/')) continue
            var branch = obj.get("default_branch")?.asString.orEmpty()
            if (branch.isEmpty()) branch = "main"
            val pushedAt = obj.get("pushed_at")?.asString.orEmpty()
            out.add(RadarRepo(full, branch, pushedAt))
        }
        out.sortWith(compareByDescending { it.pushedAt })
        return out
    }

    /** 列仓库文件树；失败返回空（调用方当这个仓没东西），失败原因落诊断日志。 */
    fun listRepoFiles(repo: RadarRepo, timeoutMs: Long): List<String> {
        return try {
            val url = "https://data.jsdelivr.com/v1/packages/gh/${repo.full}@${repo.branch}"
            val body = getText(url, timeoutMs) ?: return emptyList()
            flattenJsDelivrFiles(JsonParser.parseString(body).asJsonObject)
        } catch (e: Exception) {
            diagnostic?.invoke("列树解析异常 ${repo.full}：${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            emptyList()
        }
    }

    /** jsDelivr 文件树拍平成文件路径（`/v1/packages/gh/owner/repo@branch`）。 */
    fun flattenJsDelivrFiles(json: JsonObject?, limit: Int = 400): List<String> {
        val out = mutableListOf<String>()
        fun walk(files: JsonArray?, prefix: String) {
            if (files == null || out.size >= limit) return
            for (f in files) {
                if (out.size >= limit) return
                val obj = f as? JsonObject ?: continue
                val name = obj.get("name")?.asString.orEmpty()
                if (name.isEmpty()) continue
                val path = if (prefix.isEmpty()) name else "$prefix/$name"
                if (obj.get("type")?.asString == "directory") {
                    walk(obj.getAsJsonArray("files"), path)
                } else {
                    out.add(path)
                }
            }
        }
        json?.getAsJsonArray("files")?.let { walk(it, "") }
        return out
    }

    private fun encode(raw: String): String =
        URLEncoder.encode(raw, StandardCharsets.UTF_8.name()).replace("+", "%20")

    fun basename(path: String): String =
        if (path.lastIndexOf('/') < 0) path else path.substringAfterLast('/')
}
