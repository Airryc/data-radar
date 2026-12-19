package com.lingying.lingying_tv.data.extensions

/**
 * 扩展专属的轻量键值持久化口。
 *
 * 扩展包运行时由独立 ClassLoader 加载，自己拿不到 Context / DataStore；
 * 需要跨轮记住的少量状态（如雷达词表游标）由宿主经此口落地，键名按扩展命名空间隔离。
 * 本接口只存标量；不向外暴露宿主的领域模型与存储内部。
 */
interface ExtPersistentStore {
    /** 读整型；缺省返回 [def]。 */
    suspend fun getInt(key: String, def: Int): Int

    /** 写整型。 */
    suspend fun putInt(key: String, value: Int)

    /** 读字符串；空串表示未存。 */
    suspend fun getString(key: String): String

    /** 写字符串；空串等同清除该键。 */
    suspend fun putString(key: String, value: String)
}
