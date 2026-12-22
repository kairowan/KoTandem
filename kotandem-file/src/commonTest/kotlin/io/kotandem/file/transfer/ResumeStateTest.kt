package io.kotandem.file.transfer

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileLimits
import io.kotandem.file.model.FileRange
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ResumeStateTest
 * Description: 验证断点续传元数据的下一分块、完成判断、偏移校验、非法字段拒绝和 JSON 往返。
 */
class ResumeStateTest {
    @Test
    fun tracksProgressAndNextChunkRange() {
        val checksum = FileChecksum.fnv1a64("resume".encodeToByteArray())
        val state = ResumeState(
            uploadId = "upload-1",
            name = "报告.pdf",
            contentType = "application/pdf",
            totalSize = 10,
            uploadedBytes = 4,
            chunkSize = 3,
            checksum = checksum,
            updatedAtMillis = 5,
        )
        assertFalse(state.isComplete)
        assertEquals(6L, state.remainingBytes)
        assertEquals(FileRange(4, 6), state.nextChunkRange())
        assertEquals(FileRange(7, 9), state.copy(uploadedBytes = 7).nextChunkRange())
        val complete = state.copy(uploadedBytes = 10)
        assertTrue(complete.isComplete)
        assertEquals(0L, complete.remainingBytes)
        assertNull(complete.nextChunkRange())

        val unknown = state.copy(totalSize = null, uploadedBytes = 5)
        assertFalse(unknown.isComplete)
        assertNull(unknown.remainingBytes)
        assertNull(unknown.nextChunkRange())

        val empty = ResumeState("upload-2", "empty.txt", "text/plain", totalSize = 0)
        assertTrue(empty.isComplete)
        assertEquals(0L, empty.remainingBytes)
        assertNull(empty.nextChunkRange())
    }

    @Test
    fun validatesClientClaimedOffsetsAgainstServerPrefix() {
        val state = ResumeState(
            uploadId = "upload-1",
            name = "a.txt",
            contentType = "text/plain",
            totalSize = 10,
            uploadedBytes = 4,
            chunkSize = 2,
        )
        assertEquals(ResumeOffsetStatus.Matches, state.offsetStatus(4))
        assertEquals(ResumeOffsetStatus.Behind, state.offsetStatus(0))
        assertEquals(ResumeOffsetStatus.Behind, state.offsetStatus(3))
        assertEquals(ResumeOffsetStatus.Ahead, state.offsetStatus(5))
        assertEquals(ResumeOffsetStatus.Ahead, state.offsetStatus(10))
        assertEquals(ResumeOffsetStatus.Invalid, state.offsetStatus(-1))
        assertEquals(ResumeOffsetStatus.Invalid, state.offsetStatus(11))

        val unknownTotal = state.copy(totalSize = null)
        assertEquals(ResumeOffsetStatus.Ahead, unknownTotal.offsetStatus(100))
        assertEquals(ResumeOffsetStatus.Matches, unknownTotal.offsetStatus(4))

        state.requireNextOffset(4)
        val behind = assertFailsWith<ResumeOffsetMismatchException> { state.requireNextOffset(3) }
        assertEquals(4L, behind.expectedOffset)
        assertEquals(3L, behind.actualOffset)
        assertEquals(ResumeOffsetStatus.Behind, behind.status)
        val ahead = assertFailsWith<ResumeOffsetMismatchException> { state.requireNextOffset(5) }
        assertEquals(ResumeOffsetStatus.Ahead, ahead.status)
        val invalid = assertFailsWith<ResumeOffsetMismatchException> { state.requireNextOffset(-1) }
        assertEquals(ResumeOffsetStatus.Invalid, invalid.status)
    }

    @Test
    fun rejectsInvalidStateAndRoundTripsJson() {
        val defaults = ResumeState("upload-1", "a.txt", "text/plain")
        assertEquals(FileLimits.DEFAULT_CHUNK_SIZE_BYTES, defaults.chunkSize)
        assertEquals(0L, defaults.uploadedBytes)
        assertNull(defaults.totalSize)

        assertFailsWith<IllegalArgumentException> { ResumeState("../bad", "a.txt", "text/plain") }
        assertFailsWith<IllegalArgumentException> { ResumeState("upload-1", " ", "text/plain") }
        assertFailsWith<IllegalArgumentException> { ResumeState("upload-1", "a.txt", "Text/Plain") }
        assertFailsWith<IllegalArgumentException> {
            ResumeState("upload-1", "a.txt", "text/plain", totalSize = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            ResumeState("upload-1", "a.txt", "text/plain", totalSize = 4, uploadedBytes = 5)
        }
        assertFailsWith<IllegalArgumentException> {
            ResumeState("upload-1", "a.txt", "text/plain", uploadedBytes = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            ResumeState("upload-1", "a.txt", "text/plain", chunkSize = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            ResumeState("upload-1", "a.txt", "text/plain", chunkSize = FileLimits.MAX_CHUNK_SIZE_BYTES + 1)
        }
        assertFailsWith<IllegalArgumentException> {
            ResumeState("upload-1", "a.txt", "text/plain", updatedAtMillis = -1)
        }

        val state = ResumeState(
            uploadId = "upload-json",
            name = "файл 报告.PDF",
            contentType = "application/pdf",
            totalSize = 42,
            uploadedBytes = 17,
            chunkSize = 1024,
            checksum = FileChecksum.fnv1a64("checksum".encodeToByteArray()),
            updatedAtMillis = 99,
        )
        val encoded = Json.encodeToString(ResumeState.serializer(), state)
        assertEquals(state, Json.decodeFromString(ResumeState.serializer(), encoded))
    }
}
