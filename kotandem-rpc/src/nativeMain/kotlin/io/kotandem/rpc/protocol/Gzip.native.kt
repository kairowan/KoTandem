package io.kotandem.rpc.protocol

// ponytail: Native 目标暂未链接 zlib；协议层保留 expect 端口，JVM 已支持，接入原生压缩库后替换这里。

actual val gzipAvailable: Boolean = false

actual fun gzipEncode(input: ByteArray): ByteArray? = null

actual fun gzipDecode(input: ByteArray, maxOutputBytes: Int): ByteArray =
    throw IllegalArgumentException("gzip is unavailable on this platform")
