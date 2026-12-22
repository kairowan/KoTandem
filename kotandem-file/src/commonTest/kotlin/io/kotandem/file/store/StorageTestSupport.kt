package io.kotandem.file.store

import io.kotandem.file.model.FileLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import okio.FileSystem
import okio.Path
import kotlin.random.Random

internal suspend fun readAllBytes(source: FileSource): ByteArray {
    val chunks = mutableListOf<ByteArray>()
    var total = 0L
    try {
        while (true) {
            val chunk = source.read(total, FileLimits.DEFAULT_CHUNK_SIZE_BYTES) ?: break
            chunks += chunk
            total += chunk.size
        }
    } finally {
        source.close()
    }
    val result = ByteArray(total.toInt())
    var position = 0
    for (chunk in chunks) {
        chunk.copyInto(result, position)
        position += chunk.size
    }
    return result
}

internal fun temporaryFileDirectory(label: String): Path =
    FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "kotandem-file-$label-${Random.nextLong().toString(16)}"

internal fun deleteTemporaryFileDirectory(path: Path) {
    FileSystem.SYSTEM.deleteRecursively(path, mustExist = false)
}

internal fun haltingFileSource(
    firstChunk: ByteArray,
    secondReadStarted: CompletableDeferred<Unit>,
): FileSource = object : FileSource {
    override val size: Long? = null

    override suspend fun read(offset: Long, limit: Int): ByteArray? {
        if (offset == 0L) return firstChunk
        secondReadStarted.complete(Unit)
        awaitCancellation()
    }

    override suspend fun close() {}
}
