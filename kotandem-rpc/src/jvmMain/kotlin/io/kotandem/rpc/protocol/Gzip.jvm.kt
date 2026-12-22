package io.kotandem.rpc.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

actual val gzipAvailable: Boolean = true

actual fun gzipEncode(input: ByteArray): ByteArray? =
    ByteArrayOutputStream().use { bytes ->
        GZIPOutputStream(bytes).use { it.write(input) }
        bytes.toByteArray()
    }

actual fun gzipDecode(input: ByteArray, maxOutputBytes: Int): ByteArray {
    require(maxOutputBytes >= 0) { "maxOutputBytes must not be negative" }
    try {
        GZIPInputStream(ByteArrayInputStream(input)).use { stream ->
            val out = ByteArrayOutputStream(minOf(maxOutputBytes, 8_192))
            val buffer = ByteArray(8_192)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxOutputBytes) throw GzipLimitExceeded()
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    } catch (limit: GzipLimitExceeded) {
        throw limit
    } catch (error: IOException) {
        throw IllegalArgumentException("Invalid gzip data", error)
    }
}
