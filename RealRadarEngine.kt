package dev.dataradar.radar

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 真实联网发现引擎：委托三个发现器各自跑一条链路。
 *
 * 分叉 1 甲：联网走插件内自包含 [RadarNet]，不引用运行环境 App 类；
 * 分叉 2 纯乙：探活评分只在本轮内部排序用，不交运行环境、不落存储。
 *
 * 三条链路的 [RadarNet] 调用是同步阻塞 HTTP，必须落在 IO 线程；运行环境 `viewModelScope`
 * 默认主线程调度，不在此切线程会抛 `NetworkOnMainThreadException`。
 */
object RealRadarEngine : RadarEngine {

    override suspend fun discoverFilm(
        input: RadarRunInput,
        knownApis: Set<String>,
        cursor: Int,
    ): FilmDiscovery.Result = withContext(Dispatchers.IO) {
        FilmDiscovery.discover(input, knownApis, cursor)
    }

    override suspend fun discoverLive(
        input: RadarRunInput,
        knownLiveUrls: Set<String>,
        cursor: Int,
        watch: MutableMap<String, String>,
    ): LiveDiscovery.Result = withContext(Dispatchers.IO) {
        LiveDiscovery.discover(input, knownLiveUrls, cursor, watch)
    }

    override suspend fun discoverEpg(
        input: RadarRunInput,
        our: List<RadarChannel>,
        currentEpgUrl: String,
        knownLiveUrls: List<String>,
        cursor: Int,
    ): EpgDiscovery.Result = withContext(Dispatchers.IO) {
        EpgDiscovery.discover(input, our, currentEpgUrl, knownLiveUrls, cursor)
    }
}
