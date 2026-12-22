package io.kotandem.declarative.runtime

import io.kotandem.cache.codec.CacheCodec
import kotlinx.serialization.KSerializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Project Name: KoTandem
 * Class Name: JsonCacheCodec
 * Description: 使用调用方提供的 kotlinx.serialization serializer 编解码缓存值，不依赖反射。
 */
class JsonCacheCodec<T : Any>(
    private val serializer: KSerializer<T>,
    private val json: Json = Json,
) : CacheCodec<T> {
    override fun encode(value: T): ByteArray =
        json.encodeToString(serializer, value).encodeToByteArray()

    override fun decode(bytes: ByteArray): T =
        json.decodeFromString(serializer, bytes.decodeToString())
}
