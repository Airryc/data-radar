package com.lingying.lingying_tv.data.extensions

/**
 * 一次运行的上下文。宿主负责把设置、来源地址、限额、已知库都灌进来，
 * 扩展自己不需要知道调用方是手动按钮 / 后台定时 / 订阅同步。
 */
data class ExtRunContext(
    val sink: ExtSourceSink,
    val settings: ExtSettings,
    val caps: Set<ExtCapability>,
    /** 手动触发走满额（找得深一点），后台定时走省电档。 */
    val manual: Boolean,
    /** 已知的订阅配置地址；空 = 只靠联网雷达。 */
    val urls: List<String> = emptyList(),
    /** 是否允许联网雷达（订阅同步是「只抓这个地址」，关掉雷达）。 */
    val webRadar: Boolean = true,
    val maxFetch: Int = 120,
    val maxProbe: Int = 100,
    val radarRepos: Int = 12,
    val timeoutMs: Long = 10_000L,
    /** 进度回调：三条能力各自上报，界面分三段显示，不糊成一个总条。 */
    val onProgress: ((ExtCapability, String) -> Unit)? = null,
    /** 宿主已有的点播源 api 列表；引擎据此跳过已知库，不重复入库。 */
    val knownSourceApis: List<String> = emptyList(),
    /** 宿主已有的直播表地址列表；引擎据此跳过已知表。 */
    val knownLiveUrls: List<String> = emptyList(),
    /** 宿主现有直播频道（tvg-id / 台名），供节目单命中匹配；空表场景按频道数门槛验收。 */
    val ourChannels: List<ExtChannelRef> = emptyList(),
    /** 宿主当前已配置的节目单地址；节目单发现器先验它是否仍合用。 */
    val currentEpgUrl: String = "",
    /** 扩展专属键值持久化口；空 = 本扩展不落跨轮状态。 */
    val persist: ExtPersistentStore? = null,
    /** 诊断日志口：扩展内部异常只经这里落宿主运行日志，不进界面文案；空 = 不落日志。 */
    val log: ((String) -> Unit)? = null,
)
