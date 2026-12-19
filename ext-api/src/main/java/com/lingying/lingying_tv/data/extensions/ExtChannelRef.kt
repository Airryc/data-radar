package com.lingying.lingying_tv.data.extensions

/**
 * 中性频道引用：宿主把现有直播频道的 tvg-id / 台名交给扩展，供节目单命中匹配用。
 * 不暴露宿主 `LiveChannel` 领域模型。
 */
data class ExtChannelRef(
    val id: String,
    val name: String,
)
