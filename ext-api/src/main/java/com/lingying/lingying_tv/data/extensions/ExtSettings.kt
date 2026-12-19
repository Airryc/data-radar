package com.lingying.lingying_tv.data.extensions

/**
 * 扩展自身的设置：通用键值表，不再写死任何插件的设置字段。
 *
 * 插件通过 [Extension.settingsSchema] / manifest 的 `settingsSchema` 声明自己有哪些
 * 设置项（key / label / 控件类型 / 默认值），宿主按 schema 渲染控件并把取值存在这里；
 * 插件运行里用 [bool] / [string] 按自己声明的 key 读取。
 *
 * 键 [KEY_AUTO]（`auto`）是宿主保留的「自动跑」调度开关，其它 key 全归插件自己定义。
 */
data class ExtSettings(val values: Map<String, String> = emptyMap()) {

    /** 取字符串；没存过返回 [default]。 */
    fun string(key: String, default: String = ""): String = values[key] ?: default

    /** 取布尔；没存过或值无法识别时返回 [default]。 */
    fun bool(key: String, default: Boolean = false): Boolean = when (val raw = values[key]) {
        null -> default
        "true", "1" -> true
        "false", "0" -> false
        else -> default
    }

    fun with(key: String, value: String): ExtSettings = copy(values = values + (key to value))

    fun withBool(key: String, value: Boolean): ExtSettings = with(key, value.toString())

    /** 宿主调度用：自动跑开关（默认关，具体默认值由 schema 的 defaultValue 决定）。 */
    val auto: Boolean get() = bool(KEY_AUTO, false)

    fun toJson(): Map<String, Any?> = values

    companion object {
        const val KEY_AUTO = "auto"

        /**
         * 兼容读取：
         * - 新格式：`{"key":"value"}` 键值表；
         * - 旧格式：`{"auto":true,"film":false,...,"fp":"chrome"}` 固定字段记录，
         *   原样摊平成键值（`fp` 沿用旧键名），不丢用户已存的设置。
         */
        fun fromJson(j: Map<String, Any?>?): ExtSettings {
            if (j == null) return ExtSettings()
            val map = LinkedHashMap<String, String>()
            j.forEach { (k, v) ->
                when (v) {
                    is Boolean -> map[k] = v.toString()
                    is Number -> map[k] = v.toString()
                    is String -> map[k] = v
                    else -> Unit
                }
            }
            return ExtSettings(map)
        }

        /** 按插件声明的 schema 生成一份默认设置（安装时用）。 */
        fun defaultsOf(schema: List<ExtSettingSchema>): ExtSettings {
            if (schema.isEmpty()) return ExtSettings()
            val map = LinkedHashMap<String, String>()
            schema.forEach { item ->
                if (item.key.isNotBlank()) map[item.key] = item.defaultValue
            }
            return ExtSettings(map)
        }
    }
}