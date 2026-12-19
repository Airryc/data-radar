package com.lingying.lingying_tv.data.extensions

/**
 * 扩展上交的一条点播候选（中性值类型，不耦合 App 的领域模型）。
 *
 * 宿主拿到后再映射成自己的 `Source` 入库；扩展不需要知道源在 App 里怎么存。
 *
 * @param type `cms` 普通 CMS 接口；`spider` JAR/爬虫。
 */
data class ExtSourceEntry(
    val name: String,
    val api: String,
    val group: String = "",
    val type: String = "cms",
    val jar: String = "",
)
