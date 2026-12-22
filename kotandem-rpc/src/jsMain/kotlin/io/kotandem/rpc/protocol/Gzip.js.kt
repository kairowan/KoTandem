package io.kotandem.rpc.protocol

// ponytail: JS 目标暂未接入 Compression Streams API；协议层保留 expect 端口，接入后替换这里。

actual val gzipAvailable: Boolean = false

actual fun gzipEncode(input: ByteArray): ByteArray? = null

actual fun gzipDecode(input: ByteArray, maxOutputBytes: Int): ByteArray =
    throw IllegalArgumentException("gzip is unavailable on this platform")
