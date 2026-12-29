package dev.dataradar.radar

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import dev.extapi.ExtCapability
import dev.extapi.ExtChannelRef
import dev.extapi.ExtLiveTableEntry
import dev.extapi.ExtRunContext
import dev.extapi.ExtRunOutcome
import dev.extapi.ExtSettingSchema
import dev.extapi.Extension
import dev.dataradar.extradar.BuildConfig
import kotlinx.coroutines.CancellationException

/**
 * Data Radar 扩展（extId `data.radar`）。
 *
 * 展示信息全部由 manifest / 本类自描述：名称、简介、描述、能力标签、设置项。
 * 三条能力各自 try/catch：一条挂了只写自己的摘要，不拖累另外两条。
 * 技术错误详情不外露给界面，只进日志；摘要只报「失败」。
 * 协程取消原样抛出，不算失败、不推进游标。
 */
class RadarExtension @JvmOverloads constructor(
    private val engine: RadarEngine = RealRadarEngine,
) : Extension {

    override val id: String = "data.radar"
    override val name: String = BuildConfig.RADAR_NAME
    override val tagline: String = BuildConfig.RADAR_TAGLINE
    override val description: String = BuildConfig.RADAR_DESCRIPTION

    // 版本单一来源：本工程 gradle.properties 的 radarVersion → BuildConfig.RADAR_VERSION（与 manifest / zip 名同源）。
    override val version: String = BuildConfig.RADAR_VERSION

    // 能力标签统一写通用「找」，不再使用具体命名。
    override val capabilities: Set<ExtCapability> = setOf(FILM, LIVE, EPG)

    override val settingsSchema: List<ExtSettingSchema> = listOf(
        ExtSettingSchema("auto", "自动跑", ExtSettingSchema.Kind.TOGGLE, "true"),
        ExtSettingSchema("film", "点播", ExtSettingSchema.Kind.TOGGLE, "true"),
        ExtSettingSchema("live", "直播", ExtSettingSchema.Kind.TOGGLE, "true"),
        ExtSettingSchema("epg", "节目单", ExtSettingSchema.Kind.TOGGLE, "true"),
        ExtSettingSchema("repo", "仓库", ExtSettingSchema.Kind.TOGGLE, "false"),
        ExtSettingSchema("single", "单源", ExtSettingSchema.Kind.TOGGLE, "true"),
    )

    /** 观察名单持久化：最近一次达标失败（弱候选）的表，下轮优先再试；经运行环境 persist 跨轮保留。 */
    private suspend fun loadWatch(ctx: ExtRunContext): MutableMap<String, String> {
        val raw = ctx.persist?.getString(WATCH_KEY).orEmpty()
        if (raw.isBlank()) return LinkedHashMap()
        val type = object : TypeToken<Map<String, String>>() {}.type
        val saved: Map<String, String>? = runCatching { Gson().fromJson<Map<String, String>>(raw, type) }
            .getOrNull()
        val out = LinkedHashMap<String, String>()
        val list = (saved ?: emptyMap()).entries.toList()
        val start = maxOf(0, list.size - WATCH_MAX)
        for (i in start until list.size) {
            val e = list[i]
            out[e.key] = e.value
        }
        return out
    }

    private suspend fun saveWatch(ctx: ExtRunContext, watch: Map<String, String>) {
        val store = ctx.persist ?: return
        val trimmed = LinkedHashMap<String, String>()
        val list = watch.entries.toList()
        val start = maxOf(0, list.size - WATCH_MAX)
        for (i in start until list.size) {
            val e = list[i]
            trimmed[e.key] = e.value
        }
        store.putString(WATCH_KEY, Gson().toJson(trimmed))
    }

    /** 摘要只留人话汇总：剔除发现器 notes 里夹带网址的明细行（失败地址已进诊断日志，不上屏）。 */
    private fun cleanNotes(raw: List<String>): List<String> =
        raw.filter { !it.contains("http://") && !it.contains("https://") }.distinct()

    private fun runInput(
        ctx: ExtRunContext,
        cap: ExtCapability,
        findRepos: Boolean = true,
        findSingles: Boolean = true,
    ): RadarRunInput {
        RadarNet.diagnostic = { msg -> ctx.log?.invoke("[扩展网络] $msg") }
        return RadarRunInput(
            urls = ctx.urls,
            webRadar = true,
            maxFetch = ctx.maxFetch,
            maxProbe = ctx.maxProbe,
            radarRepos = 12,
            timeoutMs = ctx.timeoutMs,
            onProgress = { _, msg -> ctx.onProgress?.invoke(cap, msg) },
            log = ctx.log,
            // 旧运行环境没有该字段时降级为空表（只是不跳过已知仓库）。
            knownRepoUrls = runCatching { ctx.knownRepoUrls }.getOrElse { emptyList() },
            findRepos = findRepos,
            findSingles = findSingles,
        )
    }

    override suspend fun run(ctx: ExtRunContext): ExtRunOutcome {
        val notes = mutableListOf<String>()
        var added = 0
        var firstError = ""

        // 设置从通用键值里按本插件自己声明的 key 读取。
        val filmOn = ctx.settings.bool("film", true)
        val liveOn = ctx.settings.bool("live", true)
        val epgOn = ctx.settings.bool("epg", true) && liveOn
        val repoOn = ctx.settings.bool("repo", false)
        val singleOn = ctx.settings.bool("single", true)
        val enabled = ctx.caps.filter { cap ->
            when (cap.key) {
                FILM.key -> filmOn
                LIVE.key -> liveOn
                EPG.key -> epgOn
                else -> false
            }
        }.toSet()

        val cursor = ctx.persist?.getInt(CURSOR_KEY, 0) ?: 0
        val watch = loadWatch(ctx)

        val our = ctx.ourChannels.map { ref: ExtChannelRef ->
            RadarChannel(id = ref.id, name = ref.name, urls = emptyList(), tvgId = ref.id)
        }

        RadarNet.beginRun()
        try {
            if (FILM in enabled) {
                if (!repoOn && !singleOn) {
                    notes += "点播：仓库与单源均关闭，已跳过"
                } else {
                    try {
                        ctx.onProgress?.invoke(FILM, if (repoOn && singleOn) "正在找点播…" else if (repoOn) "正在找仓库…" else "正在找单源…")
                    val r = engine.discoverFilm(runInput(ctx, FILM, repoOn, singleOn), ctx.knownSourceApis.toSet(), cursor)
                    // 引擎按「仓库」「单源」两个开关分派：仓库关时只交拆出来并判活通过的单源配置。
                    val configs = r.configs
                    var n = 0
                    if (configs.isNotEmpty()) {
                        n = try {
                            ctx.sink.addConfigSnapshots(configs.map { it.toConfigEntry() })
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: LinkageError) {
                            // 旧宿主没有配置快照口：退回只交带地址的仓库；单源配置无法在旧多仓模型落地，跳过。
                            val legacy = configs.filter { it.url.startsWith("http") }
                            if (legacy.isEmpty()) {
                                ctx.log?.invoke("仓库：运行环境不支持配置快照，跳过 ${configs.size} 个")
                                0
                            } else {
                                try {
                                    val ln = ctx.sink.addRepos(legacy.map { it.toEntry() })
                                    notes += "运行环境较旧，仅上交 $ln 个仓库地址"
                                    ln
                                } catch (e2: CancellationException) {
                                    throw e2
                                } catch (e2: Throwable) {
                                    ctx.log?.invoke("仓库：${e2.javaClass.simpleName}: ${e2.message.orEmpty()}")
                                    notes += if (e2 is LinkageError) "仓库：运行环境暂不支持" else "仓库：失败（详见日志）"
                                    0
                                }
                            }
                        }
                    }
                    added += n
                    notes += "点播：$n 个配置入库"
                    notes.addAll(cleanNotes(r.notes))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (firstError.isEmpty()) firstError = "fail"
                    ctx.log?.invoke("点播：${e.javaClass.simpleName}: ${e.message.orEmpty()} | " +
                        e.stackTrace.take(3).joinToString("; ") { it.toString() })
                    notes += "点播：失败（详见日志）"
                }
                }
            }

            if (LIVE in enabled) {
                try {
                    ctx.onProgress?.invoke(LIVE, "正在找直播…")
                    val r = engine.discoverLive(runInput(ctx, LIVE), ctx.knownLiveUrls.toSet(), cursor, watch)
                    val entries = r.usable.map { ExtLiveTableEntry(it.label, it.url, from = "extension") }
                    val n = ctx.sink.addLiveTables(entries)
                    added += n
                    notes += "直播：$n 张表入库（达标 ${r.usable.size} / 观察 ${r.weak.size}）"
                    notes.addAll(cleanNotes(r.notes))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (firstError.isEmpty()) firstError = "fail"
                    ctx.log?.invoke("直播：${e.javaClass.simpleName}: ${e.message.orEmpty()} | " +
                        e.stackTrace.take(3).joinToString("; ") { it.toString() })
                    notes += "直播：失败（详见日志）"
                }
            }

            if (EPG in enabled) {
                try {
                    ctx.onProgress?.invoke(EPG, "正在找节目单…")
                    val r = engine.discoverEpg(runInput(ctx, EPG), our, ctx.currentEpgUrl, ctx.knownLiveUrls, cursor)
                    val hit = r.best
                    if (hit == null) {
                        notes += "节目单：暂无可用候选"
                    } else if (ctx.sink.setEpgUrl(hit.url)) {
                        added += 1
                        notes += "节目单：已写入 ${hit.channelCount} 频道"
                    } else {
                        notes += "节目单：写入被运行环境跳过"
                    }
                    notes.addAll(cleanNotes(r.notes))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (firstError.isEmpty()) firstError = "fail"
                    ctx.log?.invoke("节目单：${e.javaClass.simpleName}: ${e.message.orEmpty()} | " +
                        e.stackTrace.take(3).joinToString("; ") { it.toString() })
                    notes += "节目单：失败（详见日志）"
                }
            }

            // 词表游标跨轮轮换，一轮推进 3 个词；取消时不会走到这里。
            ctx.persist?.putInt(CURSOR_KEY, cursor + 3)
            if (LIVE in enabled) saveWatch(ctx, watch)

            return ExtRunOutcome(
                added = added,
                summary = notes.joinToString("；"),
                error = firstError,
            )
        } finally {
            RadarNet.endRun()
        }
    }

    companion object {
        private const val CURSOR_KEY = "radar.cursor"
        private const val WATCH_KEY = "radar.watch"
        private const val WATCH_MAX = 60

        private val FILM = ExtCapability("film", "找")
        private val LIVE = ExtCapability("live", "找")
        private val EPG = ExtCapability("epg", "找")
    }
}