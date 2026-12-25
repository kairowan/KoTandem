@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.rpc.protocol

import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.zlib.Z_BUF_ERROR
import platform.zlib.Z_DEFAULT_COMPRESSION
import platform.zlib.Z_DEFAULT_STRATEGY
import platform.zlib.Z_DEFLATED
import platform.zlib.Z_FINISH
import platform.zlib.Z_NO_FLUSH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.deflate
import platform.zlib.deflateEnd
import platform.zlib.deflateInit2
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2
import platform.zlib.z_stream

private const val GZIP_WINDOW_BITS = 15 + 16
private const val GZIP_CHUNK_BYTES = 8_192

actual val gzipAvailable: Boolean = true

actual fun gzipEncode(input: ByteArray): ByteArray? = memScoped {
    val stream = alloc<z_stream>()
    if (deflateInit2(
            stream.ptr,
            Z_DEFAULT_COMPRESSION,
            Z_DEFLATED,
            GZIP_WINDOW_BITS,
            8,
            Z_DEFAULT_STRATEGY,
        ) != Z_OK
    ) {
        return null
    }
    try {
        val chunks = mutableListOf<ByteArray>()
        var total = 0
        val outBuffer = ByteArray(GZIP_CHUNK_BYTES)
        fun drain(): Boolean {
            var completed = false
            outBuffer.usePinned { outPinned ->
                while (true) {
                    stream.next_out = outPinned.addressOf(0).reinterpret<UByteVar>()
                    stream.avail_out = outBuffer.size.convert()
                    val status = deflate(stream.ptr, Z_FINISH)
                    val produced = outBuffer.size - stream.avail_out.toInt()
                    if (produced > 0) {
                        chunks.add(outBuffer.copyOf(produced))
                        total += produced
                    }
                    when (status) {
                        Z_STREAM_END -> {
                            completed = true
                            break
                        }
                        Z_OK, Z_BUF_ERROR -> {
                            if (produced == 0) break
                        }
                        else -> break
                    }
                }
            }
            return completed
        }
        val ok = if (input.isEmpty()) {
            stream.next_in = null
            stream.avail_in = 0u
            drain()
        } else {
            input.usePinned { inPinned ->
                stream.next_in = inPinned.addressOf(0).reinterpret<UByteVar>()
                stream.avail_in = input.size.convert()
                drain()
            }
        }
        if (!ok) return null
        joinChunks(chunks, total)
    } finally {
        deflateEnd(stream.ptr)
    }
}

actual fun gzipDecode(input: ByteArray, maxOutputBytes: Int): ByteArray {
    require(maxOutputBytes >= 0) { "maxOutputBytes must not be negative" }
    if (input.isEmpty()) throw IllegalArgumentException("Invalid gzip data")
    return memScoped {
        val stream = alloc<z_stream>()
        if (inflateInit2(stream.ptr, GZIP_WINDOW_BITS) != Z_OK) {
            throw IllegalArgumentException("Invalid gzip data")
        }
        try {
            val chunks = mutableListOf<ByteArray>()
            var total = 0
            val chunkSize = minOf(maxOf(maxOutputBytes + 1, 1), GZIP_CHUNK_BYTES)
            val outBuffer = ByteArray(chunkSize)
            input.usePinned { inPinned ->
                stream.next_in = inPinned.addressOf(0).reinterpret<UByteVar>()
                stream.avail_in = input.size.convert()
                outBuffer.usePinned { outPinned ->
                    while (true) {
                        stream.next_out = outPinned.addressOf(0).reinterpret<UByteVar>()
                        stream.avail_out = outBuffer.size.convert()
                        val status = inflate(stream.ptr, Z_NO_FLUSH)
                        val produced = outBuffer.size - stream.avail_out.toInt()
                        if (produced > 0) {
                            total += produced
                            if (total > maxOutputBytes) throw GzipLimitExceeded()
                            chunks.add(outBuffer.copyOf(produced))
                        }
                        when (status) {
                            Z_STREAM_END -> {
                                if (stream.avail_in != 0u) throw IllegalArgumentException("Invalid gzip data")
                                break
                            }
                            Z_OK -> {
                                if (produced == 0 && stream.avail_in == 0u) {
                                    throw IllegalArgumentException("Invalid gzip data")
                                }
                            }
                            else -> throw IllegalArgumentException("Invalid gzip data")
                        }
                    }
                }
            }
            joinChunks(chunks, total)
        } finally {
            inflateEnd(stream.ptr)
        }
    }
}

private fun joinChunks(chunks: List<ByteArray>, total: Int): ByteArray {
    if (total == 0) return ByteArray(0)
    if (chunks.size == 1) return chunks[0]
    val result = ByteArray(total)
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(result, destinationOffset = offset)
        offset += chunk.size
    }
    return result
}
