package com.lingying.lingying_tv.data.extensions

/**
 * 扩展能力标签。一个扩展可以同时声明多条能力，互不拖累：
 * 每条能力各自上报进度、各自成败，不糊成一个总条。
 *
 * 宿主不内置任何能力表：具体有哪些能力、中文叫什么，一律由插件包 `manifest.json`
 * 自带（key 是程序标识，label 是界面展示文案）。旧格式只写了 key 的 manifest /
 * 实例，label 回退成 key 本身，保证界面能显示。
 */
data class ExtCapability(val key: String, val label: String) {

    companion object {
        /** 只给 key 时的回退：label 用 key 本身。 */
        fun ofKey(key: String): ExtCapability {
            val k = key.trim()
            return ExtCapability(k, k)
        }
    }
}