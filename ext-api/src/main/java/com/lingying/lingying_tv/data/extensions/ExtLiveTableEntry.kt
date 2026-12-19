package com.lingying.lingying_tv.data.extensions

/**
 * 扩展上交的一张直播频道表候选（中性值类型，不耦合 App 的 `LiveChannel`）。
 *
 * 宿主拿到后并入自己的直播清单链；扩展不碰直播存储内部。
 *
 * @param from 来源：`config` 配置 lives[]；`sibling` 同目录兄弟表；`watch` 观察名单；
 *   `source` 已有直播源；`web` 联网雷达当场搜到。
 */
data class ExtLiveTableEntry(
    val name: String,
    val url: String,
    val from: String = "config",
)
