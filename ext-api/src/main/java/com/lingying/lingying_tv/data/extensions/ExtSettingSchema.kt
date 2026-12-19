package com.lingying.lingying_tv.data.extensions

/**
 * 插件自定义设置项的声明（契约留口）。
 *
 * 方向：插件自己声明「我有哪些可配置项」，宿主按这份声明渲染子菜单，
 * 不替插件写死开关。本批只在契约层留口，子菜单 UI 暂不遍历这套 schema，
 * 仍沿用现有固定设置；全量 schema 接入放下一批。
 *
 * @param key 设置项键名，与 [ExtSettings] 里的取值对应。
 * @param label 界面文案（如「只抓高清源」）。
 * @param kind 控件类型：开关 / 数值 / 文本 / 选择项。
 * @param defaultValue 默认值（字符串形态，按 kind 解释）。
 * @param options 选择项可选值；kind=option 时非空。
 */
data class ExtSettingSchema(
    val key: String,
    val label: String,
    val kind: Kind = Kind.TOGGLE,
    val defaultValue: String = "",
    val options: List<String> = emptyList(),
) {
    enum class Kind { TOGGLE, NUMBER, TEXT, OPTION }
}
