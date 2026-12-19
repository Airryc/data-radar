package com.lingying.lingying_tv.data.extensions

/**
 * 扩展入库的唯一口令：扩展不碰存储内部，结果由宿主注入的 [ExtSourceSink] 写回。
 */
interface ExtSourceSink {
    /** 上交点播候选；返回本次真正新增的源数量（重复的不计）。 */
    suspend fun addSources(entries: List<ExtSourceEntry>): Int

    /**
     * 上交判活达标的直播频道表，并入宿主直播清单链；返回真正新增的表数。
     * 重复地址不计入新增。
     */
    suspend fun addLiveTables(entries: List<ExtLiveTableEntry>): Int

    /** 写入验收通过的节目单（XMLTV）地址；返回是否成功写入。 */
    suspend fun setEpgUrl(url: String): Boolean
}
