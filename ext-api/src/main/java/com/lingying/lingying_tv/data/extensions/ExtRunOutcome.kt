package com.lingying.lingying_tv.data.extensions

/** 一次运行的结果。 */
data class ExtRunOutcome(
    val added: Int = 0,
    val summary: String = "",
    val error: String = "",
) {
    val ok: Boolean get() = error.isEmpty()
}
