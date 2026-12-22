package io.kotandem.file.store

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileChecksumMismatchException
import io.kotandem.file.model.FileLimits
import io.kotandem.file.model.FileRange
import io.kotandem.file.transfer.FilePolicy
import io.kotandem.file.transfer.FilePolicyException
import io.kotandem.file.transfer.FilePolicyReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: InMemoryFileStorageTest
 * Description: 验证内存文件存储的保存、快照读取、范围、覆盖、策略上限、校验和、并发与取消行为。
 */
class InMemoryFileStorageTest {
    @Test
    fun savesOpensRangesDeletesAndSnapshotsBeforeOverwrite() = runTest {
        val storage = InMemoryFileStorage()
        val bytes = "hello 世界".encodeToByteArray()
        val request = FileWriteRequest(
            id = "doc1",
            name = "报告 2026.PDF",
            contentType = "application/pdf",
            expectedSize = bytes.size.toLong(),
            expectedChecksum = FileChecksum.fnv1a64(bytes),
        )
        val info = storage.save(request, ByteArrayFileSource(bytes))
        assertEquals("doc1", info.id)
        assertEquals(bytes.size.toLong(), info.size)
        assertEquals(FileChecksum.fnv1a64(bytes), info.checksum)
        assertNotNull(info.createdAtMillis)
        assertEquals(info, storage.stat("doc1"))
        assertNull(storage.stat("missing"))
        assertNull(storage.open("missing"))
        assertContentEquals(bytes, readAllBytes(assertNotNull(storage.open("doc1"))))

        val rangeSource = assertNotNull(storage.open("doc1", FileRange(1, 4)))
        assertEquals(4L, rangeSource.size)
        assertContentEquals(bytes.copyOfRange(1, 3), assertNotNull(rangeSource.read(0, 2)))
        assertNull(rangeSource.read(4, 2))
        rangeSource.close()
        assertContentEquals(bytes.copyOfRange(1, 5), readAllBytes(assertNotNull(storage.open("doc1", FileRange(1, 4)))))
        assertFailsWith<IllegalArgumentException> { storage.open("doc1", FileRange(0, bytes.size.toLong())) }

        val snapshot = assertNotNull(storage.open("doc1"))
        assertContentEquals(bytes.copyOfRange(0, 3), assertNotNull(snapshot.read(0, 3)))
        val replacement = "replacement".encodeToByteArray()
        storage.save(
            request.copy(expectedSize = null, expectedChecksum = null, overwrite = true),
            ByteArrayFileSource(replacement),
        )
        assertContentEquals(bytes.copyOfRange(3, bytes.size), assertNotNull(snapshot.read(3, 1024)))
        assertNull(snapshot.read(bytes.size.toLong(), 1))
        snapshot.close()
        assertContentEquals(replacement, readAllBytes(assertNotNull(storage.open("doc1"))))

        val duplicate = assertFailsWith<FileExistsException> {
            storage.save(request.copy(expectedSize = null, expectedChecksum = null), ByteArrayFileSource(bytes))
        }
        assertEquals("doc1", duplicate.id)
        assertFalse(storage.delete("missing"))
        assertTrue(storage.delete("doc1"))
        assertNull(storage.stat("doc1"))
        assertNull(storage.open("doc1"))
        assertFalse(storage.delete("doc1"))

        val emptyRequest = FileWriteRequest("empty", "empty.txt", "text/plain", expectedSize = 0)
        val emptyInfo = storage.save(emptyRequest, ByteArrayFileSource(ByteArray(0)))
        assertEquals(0L, emptyInfo.size)
        assertEquals(FileChecksum.fnv1a64(ByteArray(0)), emptyInfo.checksum)
        assertContentEquals(ByteArray(0), readAllBytes(assertNotNull(storage.open("empty"))))
        assertFailsWith<IllegalArgumentException> { storage.open("empty", FileRange(0, 0)) }
    }

    @Test
    fun policyAndExpectedMetadataRejectWithoutPublishingOrReplacing() = runTest {
        val small = InMemoryFileStorage(
            FilePolicy(
                maxFileSizeBytes = 4,
                allowedContentTypes = setOf("text/plain"),
                allowedExtensions = setOf("txt"),
                deniedContentTypes = emptySet(),
                deniedExtensions = emptySet(),
            ),
        )
        val violation = assertFailsWith<FilePolicyException> {
            small.save(FileWriteRequest("large", "a.txt", "text/plain"), ByteArrayFileSource(ByteArray(5)))
        }.violation
        assertEquals(FilePolicyReason.FileTooLarge, violation.reason)
        assertEquals(4L, violation.limitBytes)
        assertNull(small.stat("large"))
        assertFailsWith<FilePolicyException> {
            small.save(
                FileWriteRequest("large2", "a.txt", "text/plain", expectedSize = 5),
                ByteArrayFileSource(ByteArray(0)),
            )
        }
        assertNull(small.stat("large2"))

        val tooLong = assertFailsWith<FileSizeMismatchException> {
            small.save(
                FileWriteRequest("short", "a.txt", "text/plain", expectedSize = 2),
                ByteArrayFileSource(byteArrayOf(1, 2, 3)),
            )
        }
        assertEquals(2, tooLong.expectedSize)
        assertEquals(3, tooLong.actualSize)
        assertNull(small.stat("short"))
        val tooShort = assertFailsWith<FileSizeMismatchException> {
            small.save(
                FileWriteRequest("long", "a.txt", "text/plain", expectedSize = 3),
                ByteArrayFileSource(byteArrayOf(1, 2)),
            )
        }
        assertEquals(3, tooShort.expectedSize)
        assertEquals(2, tooShort.actualSize)
        assertNull(small.stat("long"))

        val defaults = InMemoryFileStorage()
        val cases = listOf(
            Triple(FileWriteRequest("html", "page.html", "text/html"), FilePolicyReason.ContentTypeDenied, "html"),
            Triple(FileWriteRequest("script", "run.sh", "text/plain"), FilePolicyReason.ExtensionDenied, "run.sh"),
            Triple(
                FileWriteRequest("exe", "run.exe", "application/octet-stream"),
                FilePolicyReason.ExtensionDenied,
                "run.exe",
            ),
            Triple(
                FileWriteRequest("binary", "note.bin", "application/octet-stream"),
                FilePolicyReason.ExtensionNotAllowed,
                "note.bin",
            ),
            Triple(
                FileWriteRequest("unknown", "note.txt", "application/x-kotandem"),
                FilePolicyReason.ContentTypeNotAllowed,
                "note.txt",
            ),
            Triple(FileWriteRequest("noext", "README", "text/plain"), FilePolicyReason.ExtensionNotAllowed, "README"),
        )
        for ((policyRequest, reason, displayName) in cases) {
            val thrown = assertFailsWith<FilePolicyException> {
                defaults.save(policyRequest, ByteArrayFileSource(byteArrayOf(1)))
            }
            assertEquals(reason, thrown.violation.reason, displayName)
            assertNull(defaults.stat(policyRequest.id))
        }
        val original = "old content".encodeToByteArray()
        defaults.save(FileWriteRequest("keep", "keep.txt", "text/plain"), ByteArrayFileSource(original))
        val expected = FileChecksum.fnv1a64("different".encodeToByteArray())
        val mismatch = assertFailsWith<FileChecksumMismatchException> {
            defaults.save(
                FileWriteRequest("keep", "keep.txt", "text/plain", expectedChecksum = expected, overwrite = true),
                ByteArrayFileSource("new content".encodeToByteArray()),
            )
        }
        assertEquals(expected, mismatch.expected)
        assertEquals(FileChecksum.fnv1a64("new content".encodeToByteArray()), mismatch.actual)
        assertContentEquals(original, readAllBytes(assertNotNull(defaults.open("keep"))))

        assertFailsWith<IllegalArgumentException> { defaults.open("../escape") }
        assertFailsWith<IllegalArgumentException> { defaults.stat("a/b") }
        assertFailsWith<IllegalArgumentException> { defaults.delete("bad.name") }
        assertFailsWith<IllegalArgumentException> {
            FileWriteRequest("../escape", "a.txt", "text/plain")
        }
        assertFailsWith<IllegalArgumentException> {
            FileWriteRequest("bad", "a.txt", "text/plain", expectedChecksum = FileChecksum("sha256", "aabb"))
        }
    }

    @Test
    fun streamingSourceRequestsAreSequentialAndCallerKeepsOwnership() = runTest {
        val storage = InMemoryFileStorage()
        val payload = byteArrayOf(10, 11, 12, 13, 14)
        val requested = mutableListOf<Pair<Long, Int>>()
        var closed = false
        val source = object : FileSource {
            override val size: Long? = payload.size.toLong()

            override suspend fun read(offset: Long, limit: Int): ByteArray? {
                requested += offset to limit
                if (offset >= payload.size) return null
                val count = minOf(2L, payload.size - offset).toInt()
                return payload.copyOfRange(offset.toInt(), offset.toInt() + count)
            }

            override suspend fun close() {
                closed = true
            }
        }
        val info = storage.save(FileWriteRequest("stream", "stream.txt", "text/plain", expectedSize = 5), source)
        assertFalse(closed)
        assertEquals(5L, info.size)
        assertEquals(listOf(0L, 2L, 4L, 5L), requested.map { it.first })
        assertTrue(requested.all { it.second == FileLimits.DEFAULT_CHUNK_SIZE_BYTES })
        assertContentEquals(payload, readAllBytes(assertNotNull(storage.open("stream"))))

        val emptyChunkSource = object : FileSource {
            override val size: Long? = 1

            override suspend fun read(offset: Long, limit: Int): ByteArray = ByteArray(0)

            override suspend fun close() {}
        }
        assertFailsWith<IllegalStateException> {
            storage.save(FileWriteRequest("emptyChunk", "a.txt", "text/plain"), emptyChunkSource)
        }
        assertNull(storage.stat("emptyChunk"))

        val failure = IllegalArgumentException("source failed")
        val failingSource = object : FileSource {
            override val size: Long? = 1

            override suspend fun read(offset: Long, limit: Int): ByteArray? = throw failure

            override suspend fun close() {}
        }
        assertEquals(
            failure,
            assertFailsWith<IllegalArgumentException> {
                storage.save(FileWriteRequest("failing", "a.txt", "text/plain"), failingSource)
            },
        )
        assertNull(storage.stat("failing"))

        val oversizedChunkSource = object : FileSource {
            override val size: Long? = null

            override suspend fun read(offset: Long, limit: Int): ByteArray =
                ByteArray(FileLimits.DEFAULT_CHUNK_SIZE_BYTES + 1)

            override suspend fun close() {}
        }
        assertFailsWith<IllegalStateException> {
            storage.save(FileWriteRequest("oversizedChunk", "a.txt", "text/plain"), oversizedChunkSource)
        }
        assertNull(storage.stat("oversizedChunk"))
    }

    @Test
    fun byteArraySourceCopiesDataOwnsReturnedArraysAndValidatesArguments() = runTest {
        val original = byteArrayOf(1, 2, 3, 4)
        val source = ByteArrayFileSource(original)
        original[0] = 9
        assertEquals(4L, source.size)
        val first = assertNotNull(source.read(0, 2))
        assertContentEquals(byteArrayOf(1, 2), first)
        first[0] = 7
        assertContentEquals(byteArrayOf(1, 2), assertNotNull(source.read(0, 2)))
        assertContentEquals(byteArrayOf(3, 4), assertNotNull(source.read(2, 10)))
        assertNull(source.read(4, 1))
        assertFailsWith<IllegalArgumentException> { source.read(-1, 1) }
        assertFailsWith<IllegalArgumentException> { source.read(0, 0) }
        assertFailsWith<IllegalArgumentException> { source.read(0, FileLimits.MAX_CHUNK_SIZE_BYTES + 1) }
        source.close()
        source.close()
    }

    @Test
    fun cancellationLeavesNoPartialFileOrReplacement() = runTest {
        val storage = InMemoryFileStorage()
        val original = "old content".encodeToByteArray()
        storage.save(FileWriteRequest("existing", "old.txt", "text/plain"), ByteArrayFileSource(original))

        val started = CompletableDeferred<Unit>()
        val overwrite = async {
            storage.save(
                FileWriteRequest("existing", "old.txt", "text/plain", expectedSize = 10, overwrite = true),
                haltingFileSource(byteArrayOf(1, 2, 3, 4), started),
            )
        }
        started.await()
        overwrite.cancel()
        assertTrue(runCatching { overwrite.await() }.exceptionOrNull() is CancellationException)
        assertContentEquals(original, readAllBytes(assertNotNull(storage.open("existing"))))
        assertEquals(original.size.toLong(), assertNotNull(storage.stat("existing")).size)

        val secondStarted = CompletableDeferred<Unit>()
        val newFile = async {
            storage.save(
                FileWriteRequest("new", "new.txt", "text/plain"),
                haltingFileSource(byteArrayOf(5, 6), secondStarted),
            )
        }
        secondStarted.await()
        newFile.cancel()
        assertTrue(runCatching { newFile.await() }.exceptionOrNull() is CancellationException)
        assertNull(storage.stat("new"))
    }

    @Test
    fun concurrentSavesPublishOnlyWholeSnapshots() = runTest {
        val storage = InMemoryFileStorage()
        val candidates = List(12) { index ->
            ByteArray(300 + index) { position -> ((position + index) % 251).toByte() }
        }
        val outcomes = coroutineScope {
            List(12) { index ->
                async(Dispatchers.Default) {
                    try {
                        storage.save(
                            FileWriteRequest("shared", "shared.txt", "text/plain"),
                            ByteArrayFileSource(candidates[index]),
                        )
                        true
                    } catch (_: FileExistsException) {
                        false
                    }
                }
            }.awaitAll()
        }
        assertEquals(1, outcomes.count { it })
        val accepted = readAllBytes(assertNotNull(storage.open("shared")))
        assertTrue(candidates.any { it.contentEquals(accepted) })
        val acceptedInfo = assertNotNull(storage.stat("shared"))
        assertEquals(accepted.size.toLong(), acceptedInfo.size)
        assertEquals(FileChecksum.fnv1a64(accepted), acceptedInfo.checksum)

        val distinct = coroutineScope {
            List(16) { index ->
                async(Dispatchers.Default) {
                    val bytes = ("$index:" + "x".repeat(index * 7)).encodeToByteArray()
                    storage.save(
                        FileWriteRequest("file$index", "file$index.txt", "text/plain"),
                        ByteArrayFileSource(bytes),
                    )
                    index to bytes
                }
            }.awaitAll()
        }
        for ((index, bytes) in distinct) {
            assertContentEquals(bytes, readAllBytes(assertNotNull(storage.open("file$index"))))
        }

        val replacements = List(10) { index ->
            ByteArray(120 + index) { position -> ((position * 3 + index) % 251).toByte() }
        }
        coroutineScope {
            List(10) { index ->
                async(Dispatchers.Default) {
                    storage.save(
                        FileWriteRequest("shared", "shared.txt", "text/plain", overwrite = true),
                        ByteArrayFileSource(replacements[index]),
                    )
                }
            }.awaitAll()
        }
        val finalBytes = readAllBytes(assertNotNull(storage.open("shared")))
        assertTrue(replacements.any { it.contentEquals(finalBytes) })
        assertEquals(FileChecksum.fnv1a64(finalBytes), assertNotNull(storage.stat("shared")).checksum)
    }
}
