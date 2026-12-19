package com.lingying.lingying_tv.data.extensions

/**
 * 扩展契约。
 *
 * 只声明「我能做什么」和「怎么跑一次」，不碰界面、不碰存储内部：
 * 入库通过 [ExtRunContext.sink] 这一条口令走，界面由宿主注入。
 *
 * 宿主与外置扩展包都编译本模块的这一份接口；运行时扩展类由独立 ClassLoader
 * 加载，父加载器是 App 的，接口类身份以 App 侧为准。
 *
 * 宿主不内置任何具体插件的信息：名字、简介、描述、版本、能力、设置项
 * 全部由插件自己（manifest / 本接口）声明。
 */
interface Extension {
    val id: String
    val name: String

    /** 列表卡片上的一行副标题，说清能力范围。 */
    val tagline: String

    /** 长描述（详情浮窗展示）；默认空。 */
    val description: String get() = ""

    val version: String

    /** 能力标签集合：key + label 都由插件自带。 */
    val capabilities: Set<ExtCapability>

    /** 插件自定义设置项声明；宿主按这份 schema 动态渲染设置开关并存通用键值。 */
    val settingsSchema: List<ExtSettingSchema> get() = emptyList()

    suspend fun run(ctx: ExtRunContext): ExtRunOutcome
}