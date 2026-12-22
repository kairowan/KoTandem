package io.kotandem.file.store

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileChecksumMismatchException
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
import okio.FileSystem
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
 * Class Name: FileLocalStorageTest
 * Description: 在临时目录验证本地 Okio 存储的原子替换、范围读取、重启、并发、取消、校验与损坏检测。
 */
class FileLocalStorageTest {
    @Test
    fun savesOpensRangesDeletesAndSurvivesReopen() = runTest {
        val root = temporaryFileDirectory("local-basic")
        try {
            val storage = FileLocalStorage(root.toString())
            val bytes = ByteArray(10_000) { index -> (index % 251).toByte() }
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
            assertEquals(listOf("doc1"), FileSystem.SYSTEM.list(root).map { it.name })
            assertEquals(info, storage.stat("doc1"))
            assertNull(storage.stat("missing"))
            assertNull(storage.open("missing"))
            assertContentEquals(bytes, readAllBytes(assertNotNull(storage.open("doc1"))))

            val range = FileRange(4090, 4110)
            assertContentEquals(
                bytes.copyOfRange(4090, 4111),
                readAllBytes(assertNotNull(storage.open("doc1", range))),
            )
            assertFailsWith<IllegalArgumentException> { storage.open("doc1", FileRange(0, bytes.size.toLong())) }

            val reopened = FileLocalStorage(root.toString())
            assertEquals(info, reopened.stat("doc1"))
            assertContentEquals(bytes, readAllBytes(assertNotNull(reopened.open("doc1"))))

            val snapshot = assertNotNull(reopened.open("doc1"))
            assertContentEquals(bytes.copyOfRange(0, 128), assertNotNull(snapshot.read(0, 128)))
            val replacement = "replacement-local".encodeToByteArray()
            reopened.save(
                request.copy(expectedSize = null, expectedChecksum = null, overwrite = true),
                ByteArrayFileSource(replacement),
            )
            assertContentEquals(bytes.copyOfRange(128, bytes.size), assertNotNull(snapshot.read(128, bytes.size)))
            snapshot.close()
            assertContentEquals(replacement, readAllBytes(assertNotNull(reopened.open("doc1"))))
            assertFailsWith<FileExistsException> {
                reopened.save(
                    request.copy(expectedSize = null, expectedChecksum = null),
                    ByteArrayFileSource(bytes),
                )
            }
            assertTrue(reopened.delete("doc1"))
            assertFalse(reopened.delete("doc1"))
            assertNull(reopened.stat("doc1"))
            assertNull(reopened.open("doc1"))
            assertTrue(FileSystem.SYSTEM.list(root).isEmpty())

            val emptyInfo = reopened.save(
                FileWriteRequest("empty", "empty.txt", "text/plain"),
                ByteArrayFileSource(ByteArray(0)),
            )
            assertEquals(0L, emptyInfo.size)
            assertContentEquals(ByteArray(0), readAllBytes(assertNotNull(reopened.open("empty"))))
            assertFailsWith<IllegalArgumentException> { reopened.open("empty", FileRange(0, 0)) }
        } finally {
            deleteTemporaryFileDirectory(root)
        }
    }

    @Test
    fun policyMetadataAndInvalidIdentifiersLeaveNoResidue() = runTest {
        val root = temporaryFileDirectory("local-policy")
        try {
            assertFailsWith<IllegalArgumentException> { FileLocalStorage("   ") }
            FileSystem.SYSTEM.createDirectories(root)
            val occupied = root / "occupied"
            FileSystem.SYSTEM.write(occupied) { writeUtf8("not a directory") }
            assertFailsWith<IllegalArgumentException> { FileLocalStorage(occupied.toString()) }
            FileSystem.SYSTEM.delete(occupied)
            val small = FileLocalStorage(
                root.toString(),
                FilePolicy(
                    maxFileSizeBytes = 4,
                    allowedContentTypes = setOf("text/plain"),
                    allowedExtensions = setOf("txt"),
                    deniedContentTypes = emptySet(),
                    deniedExtensions = emptySet(),
                ),
            )
            val tooLarge = assertFailsWith<FilePolicyException> {
                small.save(
                    FileWriteRequest("large", "a.txt", "text/plain"),
                    ByteArrayFileSource(ByteArray(5)),
                )
            }
            assertEquals(FilePolicyReason.FileTooLarge, tooLarge.violation.reason)
            assertEquals(4L, tooLarge.violation.limitBytes)
            assertNull(small.stat("large"))
            assertTrue(FileSystem.SYSTEM.listOrNull(root).orEmpty().isEmpty())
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
            assertTrue(FileSystem.SYSTEM.listOrNull(root).orEmpty().isEmpty())

            val defaults = FileLocalStorage(root.toString())
            val denied = assertFailsWith<FilePolicyException> {
                defaults.save(
                    FileWriteRequest("page", "page.html", "text/html"),
                    ByteArrayFileSource(byteArrayOf(1)),
                )
            }
            assertEquals(FilePolicyReason.ContentTypeDenied, denied.violation.reason)
            assertNull(defaults.stat("page"))

            val original = "old content".encodeToByteArray()
            defaults.save(FileWriteRequest("keep", "keep.txt", "text/plain"), ByteArrayFileSource(original))
            val expected = FileChecksum.fnv1a64("different".encodeToByteArray())
            val mismatch = assertFailsWith<FileChecksumMismatchException> {
                defaults.save(
                    FileWriteRequest(
                        "keep",
                        "keep.txt",
                        "text/plain",
                        expectedChecksum = expected,
                        overwrite = true,
                    ),
                    ByteArrayFileSource("new content".encodeToByteArray()),
                )
            }
            assertEquals(expected, mismatch.expected)
            assertEquals(FileChecksum.fnv1a64("new content".encodeToByteArray()), mismatch.actual)
            assertContentEquals(original, readAllBytes(assertNotNull(defaults.open("keep"))))
            assertEquals(listOf("keep"), FileSystem.SYSTEM.list(root).map { it.name })

            assertFailsWith<IllegalArgumentException> { defaults.open("../escape") }
            assertFailsWith<IllegalArgumentException> { defaults.stat("a/b") }
            assertFailsWith<IllegalArgumentException> { defaults.delete("bad.name") }
            assertFailsWith<IllegalArgumentException> { FileWriteRequest("../escape", "a.txt", "text/plain") }
            assertEquals(listOf("keep"), FileSystem.SYSTEM.list(root).map { it.name })
        } finally {
            deleteTemporaryFileDirectory(root)
        }
    }

    @Test
    fun shortChunkStreamsConcurrentSavesAndCancellationLeaveNoTemporaryFiles() = runTest {
        val root = temporaryFileDirectory("local-concurrency")
        try {
            val storage = FileLocalStorage(root.toString())
            val payload = ByteArray(2500) { index -> ((index * 7) % 251).toByte() }
            val offsets = mutableListOf<Long>()
            var closed = false
            val source = object : FileSource {
                override val size: Long? = payload.size.toLong()

                override suspend fun read(offset: Long, limit: Int): ByteArray? {
                    offsets += offset
                    if (offset >= payload.size) return null
                    val count = minOf(1000L, payload.size - offset).toInt()
                    return payload.copyOfRange(offset.toInt(), offset.toInt() + count)
                }

                override suspend fun close() {
                    closed = true
                }
            }
            storage.save(
                FileWriteRequest("streamed", "streamed.txt", "text/plain", expectedSize = payload.size.toLong()),
                source,
            )
            assertFalse(closed)
            assertEquals(listOf(0L, 1000L, 2000L, 2500L), offsets)
            assertContentEquals(payload, readAllBytes(assertNotNull(storage.open("streamed"))))

            val distinct = coroutineScope {
                List(10) { index ->
                    async(Dispatchers.Default) {
                        val bytes = ("local-$index:" + "y".repeat(index * 5)).encodeToByteArray()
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

            val candidates = List(8) { index ->
                ByteArray(200 + index) { position -> ((position + index) % 251).toByte() }
            }
            val outcomes = coroutineScope {
                List(8) { index ->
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
            assertEquals(FileChecksum.fnv1a64(accepted), assertNotNull(storage.stat("shared")).checksum)

            val started = CompletableDeferred<Unit>()
            val overwrite = async {
                storage.save(
                    FileWriteRequest("shared", "shared.txt", "text/plain", expectedSize = 500, overwrite = true),
                    haltingFileSource(byteArrayOf(1, 2, 3), started),
                )
            }
            started.await()
            overwrite.cancel()
            assertTrue(runCatching { overwrite.await() }.exceptionOrNull() is CancellationException)
            assertContentEquals(accepted, readAllBytes(assertNotNull(storage.open("shared"))))
            assertTrue(FileSystem.SYSTEM.list(root).none { it.name.startsWith(".tmp-") })

            val secondStarted = CompletableDeferred<Unit>()
            val newFile = async {
                storage.save(
                    FileWriteRequest("newfile", "new.txt", "text/plain"),
                    haltingFileSource(byteArrayOf(4, 5), secondStarted),
                )
            }
            secondStarted.await()
            newFile.cancel()
            assertTrue(runCatching { newFile.await() }.exceptionOrNull() is CancellationException)
            assertNull(storage.stat("newfile"))
            assertTrue(FileSystem.SYSTEM.list(root).none { it.name.startsWith(".tmp-") })
            assertTrue(FileSystem.SYSTEM.list(root).count { it.name == "shared" } == 1)
        } finally {
            deleteTemporaryFileDirectory(root)
        }
    }

    @Test
    fun corruptedLocalFilesAreReportedInsteadOfReturnedAsEmpty() = runTest {
        val root = temporaryFileDirectory("local-corrupt")
        try {
            val storage = FileLocalStorage(root.toString())
            val payload = "valid local content".encodeToByteArray()
            storage.save(FileWriteRequest("valid", "valid.txt", "text/plain"), ByteArrayFileSource(payload))
            assertContentEquals(payload, readAllBytes(assertNotNull(storage.open("valid"))))

            val corruptPath = root / "corrupt"
            FileSystem.SYSTEM.write(corruptPath) { writeUtf8("this is not a kotandem file header") }
            val corrupted = assertFailsWith<FileStorageCorruptedException> { storage.stat("corrupt") }
            assertEquals("corrupt", corrupted.id)
            assertFailsWith<FileStorageCorruptedException> { storage.open("corrupt") }

            FileSystem.SYSTEM.write(root / "valid") { writeUtf8("short") }
            assertFailsWith<FileStorageCorruptedException> { storage.stat("valid") }
        } finally {
            deleteTemporaryFileDirectory(root)
        }
    }
}
