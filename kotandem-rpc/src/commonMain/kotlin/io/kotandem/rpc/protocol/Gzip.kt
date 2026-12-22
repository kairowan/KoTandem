package io.kotandem.rpc.protocol

/**
 * Project Name: KoTandem
 * Class Name: GzipLimitExceeded
 * Description: gzip 解压后的字节数超过调用方给定上限时抛出；异常不携带输入或输出内容。
 */
class GzipLimitExceeded : Exception()

/** 当前平台是否提供 gzip 实现；未实现的平台不会声明支持，也不会压缩或解压。 */
expect val gzipAvailable: Boolean

/** 使用平台 gzip 编码；当前平台不支持时返回 null，调用方必须回退到未压缩正文。 */
expect fun gzipEncode(input: ByteArray): ByteArray?

/**
 * 将 gzip 数据解压到最多 [maxOutputBytes] 字节。
 * 超过限额抛出 [GzipLimitExceeded]，格式损坏抛出 IllegalArgumentException。
 */
expect fun gzipDecode(input: ByteArray, maxOutputBytes: Int): ByteArray
