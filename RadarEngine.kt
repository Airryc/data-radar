package dev.dataradar.radar

/**
 * 雷达发现器引擎接口：把「联网搜索 / 拉正文 / 体检判活」与扩展契约隔开。
 *
 * 三条能力各自返回结构化结果；扩展只负责按设置分派、把结果交运行环境入库口令。
 * 引擎可在测试期替换为占位实现，运行环境契约不动。
 */
interface RadarEngine {

    /** 找点播 CMS 候选（探活通过的才算 usable）。 */
    suspend fun discoverFilm(
        input: RadarRunInput,
        knownApis: Set<String>,
        cursor: Int,
    ): FilmDiscovery.Result

    /** 找直播频道表候选，达标上交运行环境直播清单链；不达标进内存观察名单。 */
    suspend fun discoverLive(
        input: RadarRunInput,
        knownLiveUrls: Set<String>,
        cursor: Int,
        watch: MutableMap<String, String>,
    ): LiveDiscovery.Result

    /** 找节目单地址候选，验收择优；无可用返回 null。 */
    suspend fun discoverEpg(
        input: RadarRunInput,
        our: List<RadarChannel>,
        currentEpgUrl: String,
        knownLiveUrls: List<String>,
        cursor: Int,
    ): EpgDiscovery.Result
}

/** 占位引擎：跑一轮不入库、不报错，供测试 / 降级使用。 */
object NoopRadarEngine : RadarEngine {

    override suspend fun discoverFilm(
        input: RadarRunInput,
        knownApis: Set<String>,
        cursor: Int,
    ): FilmDiscovery.Result = FilmDiscovery.Result()

    override suspend fun discoverLive(
        input: RadarRunInput,
        knownLiveUrls: Set<String>,
        cursor: Int,
        watch: MutableMap<String, String>,
    ): LiveDiscovery.Result = LiveDiscovery.Result()

    override suspend fun discoverEpg(
        input: RadarRunInput,
        our: List<RadarChannel>,
        currentEpgUrl: String,
        knownLiveUrls: List<String>,
        cursor: Int,
    ): EpgDiscovery.Result = EpgDiscovery.Result(null, emptyList())
}
