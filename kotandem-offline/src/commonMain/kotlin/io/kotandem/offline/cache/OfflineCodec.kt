package io.kotandem.offline.cache

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** 将缓存值编码为可持久化文本；实现必须可重复解码并自行处理不合法输入。 */
interface OfflineCodec<T> {
    /** 将业务值编码为字符串，结果由存储层负责 JSON 转义。 */
    fun encode(value: T): String

    /** 从 [encode] 的输出还原业务值；格式损坏时应抛出非取消异常，由仓库视为缓存未命中。 */
    fun decode(encoded: String): T
}

/** 直接使用字符串的恒等编码，适用于 payload 已经是 JSON 或纯文本的调用方。 */
object StringOfflineCodec : OfflineCodec<String> {
    override fun encode(value: String): String = value

    override fun decode(encoded: String): String = encoded
}

/**
 * 使用 kotlinx.serialization JSON 树和调用方提供的转换函数编码值，不要求 serialization 编译器插件。
 *
 * [encodeValue] 必须能处理所有业务值，[decodeValue] 必须只接受预期的 JSON 形状；两者抛出的非取消异常
 * 会被仓库视为编码失败或缓存损坏。JSON 树在保存前序列化为单个字符串，不暴露具体序列化库给存储层。
 */
class JsonOfflineCodec<T>(
    private val encodeValue: (T) -> JsonElement,
    private val decodeValue: (JsonElement) -> T,
) : OfflineCodec<T> {
    override fun encode(value: T): String = encodeValue(value).toString()

    override fun decode(encoded: String): T = decodeValue(Json.parseToJsonElement(encoded))
}
