package io.kotandem.cache.codec

/**
 * Project Name: KoTandem
 * Class Name: CacheCodec
 * Description: 把缓存值编码为 L2 字节负载并还原，不处理空值标记和过期时间。
 */
interface CacheCodec<V : Any> {
    /** 编码为缓存负载；空值由 Cache 使用独立标记，不交给编解码器。 */
    fun encode(value: V): ByteArray

    /** 解码有效负载；数据损坏时抛出异常，缓存会按未命中处理。 */
    fun decode(bytes: ByteArray): V
}
