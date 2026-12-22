package io.kotandem.file.transfer

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileChecksumMismatchException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: UploadChunkAssemblerTest
 * Description: 验证上传分块乱序合并、重复幂等、重叠拒绝、大小上限、摘要校验、不完整组装和参数边界。
 */
class UploadChunkAssemblerTest {
    @Test
    fun acceptsOutOfOrderChunksAndTreatsRetriesAsIdempotent() {
        val data = ByteArray(12) { index -> index.toByte() }
        val assembler = UploadChunkAssembler(
            maxSizeBytes = 16,
            expectedSize = 12,
            expectedChecksum = FileChecksum.fnv1a64(data),
        )
        val later = assertIs<UploadChunkResult.Accepted>(
            assembler.accept(UploadChunk(6, data.copyOfRange(6, 12))),
        )
        assertEquals(0L, later.contiguousBytes)
        assertFalse(later.complete)
        val first = assertIs<UploadChunkResult.Accepted>(
            assembler.accept(UploadChunk(0, data.copyOfRange(0, 6))),
        )
        assertEquals(12L, first.contiguousBytes)
        assertTrue(first.complete)
        assertEquals(12L, assembler.receivedBytes)

        val duplicate = assertIs<UploadChunkResult.Duplicate>(
            assembler.accept(UploadChunk(6, data.copyOfRange(6, 12))),
        )
        assertEquals(12L, duplicate.contiguousBytes)
        assertTrue(duplicate.complete)
        assertEquals(12L, assembler.receivedBytes)

        val conflict = assertIs<UploadChunkResult.Rejected>(
            assembler.accept(UploadChunk(6, ByteArray(6) { 9 })),
        )
        assertEquals(UploadChunkRejection.OverlapConflict, conflict.reason)
        val overlap = assertIs<UploadChunkResult.Rejected>(
            assembler.accept(UploadChunk(3, byteArrayOf(1, 2, 3))),
        )
        assertEquals(UploadChunkRejection.OverlapConflict, overlap.reason)
        assertEquals(12L, assembler.receivedBytes)
        assertContentEquals(data, assembler.assemble())
    }

    @Test
    fun rejectsOversizedChecksumMismatchAndUnsupportedChecksumWithoutStateChanges() {
        val assembler = UploadChunkAssembler(maxSizeBytes = 8)
        val later = assertIs<UploadChunkResult.Accepted>(assembler.accept(UploadChunk(4, byteArrayOf(4, 5, 6, 7))))
        assertEquals(0L, later.contiguousBytes)
        assertFalse(later.complete)
        val first = assertIs<UploadChunkResult.Accepted>(assembler.accept(UploadChunk(0, byteArrayOf(0, 1, 2, 3))))
        assertEquals(8L, first.contiguousBytes)
        assertTrue(first.complete)
        assertEquals(8L, assembler.receivedBytes)

        val oversized = assertIs<UploadChunkResult.Rejected>(assembler.accept(UploadChunk(8, byteArrayOf(8))))
        assertEquals(UploadChunkRejection.ExceedsSizeLimit, oversized.reason)
        val checksumMismatch = assertIs<UploadChunkResult.Rejected>(
            assembler.accept(
                UploadChunk(2, byteArrayOf(1, 2), FileChecksum.fnv1a64(byteArrayOf(9, 9))),
            ),
        )
        assertEquals(UploadChunkRejection.ChecksumMismatch, checksumMismatch.reason)
        val unsupported = assertIs<UploadChunkResult.Rejected>(
            assembler.accept(
                UploadChunk(2, byteArrayOf(1, 2), FileChecksum("sha256", "aabb")),
            ),
        )
        assertEquals(UploadChunkRejection.UnsupportedChecksum, unsupported.reason)
        assertEquals(8L, assembler.receivedBytes)
        assertContentEquals(ByteArray(8) { index -> index.toByte() }, assembler.assemble())
    }

    @Test
    fun enforcesExpectedSizeAndFinalChecksum() {
        val data = byteArrayOf(1, 2, 3, 4)
        val wrongChecksum = FileChecksum.fnv1a64(byteArrayOf(9, 9, 9, 9))
        val assembler = UploadChunkAssembler(expectedSize = 4, expectedChecksum = wrongChecksum)
        val accepted = assertIs<UploadChunkResult.Accepted>(assembler.accept(UploadChunk(0, data)))
        assertTrue(accepted.complete)
        val mismatch = assertFailsWith<FileChecksumMismatchException> { assembler.assemble() }
        assertEquals(wrongChecksum, mismatch.expected)
        assertEquals(FileChecksum.fnv1a64(data), mismatch.actual)
        val exceedsExpected = assertIs<UploadChunkResult.Rejected>(
            assembler.accept(UploadChunk(4, byteArrayOf(5))),
        )
        assertEquals(UploadChunkRejection.ExceedsSizeLimit, exceedsExpected.reason)

        val incomplete = UploadChunkAssembler(maxSizeBytes = 4, expectedSize = 4)
        assertIs<UploadChunkResult.Accepted>(incomplete.accept(UploadChunk(2, byteArrayOf(2, 3))))
        assertFalse(incomplete.isComplete)
        assertFailsWith<IllegalStateException> { incomplete.assemble() }

        val zero = UploadChunkAssembler(
            expectedSize = 0,
            expectedChecksum = FileChecksum.fnv1a64(ByteArray(0)),
        )
        assertTrue(zero.isComplete)
        assertContentEquals(ByteArray(0), zero.assemble())

        val unknown = UploadChunkAssembler()
        assertTrue(unknown.isComplete)
        assertContentEquals(ByteArray(0), unknown.assemble())
        assertIs<UploadChunkResult.Accepted>(unknown.accept(UploadChunk(2, byteArrayOf(2, 3))))
        assertFalse(unknown.isComplete)
        assertFailsWith<IllegalStateException> { unknown.assemble() }
    }

    @Test
    fun validatesChunkAndAssemblerArguments() {
        val mutable = byteArrayOf(1, 2, 3)
        val chunk = UploadChunk(0, mutable)
        mutable[0] = 9
        assertContentEquals(byteArrayOf(1, 2, 3), chunk.bytes)
        assertEquals(3, chunk.length)
        assertEquals(3L, chunk.endExclusive)
        assertEquals(0L, chunk.offset)

        assertFailsWith<IllegalArgumentException> { UploadChunk(-1, byteArrayOf(1)) }
        assertFailsWith<IllegalArgumentException> { UploadChunk(0, ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { UploadChunk(Long.MAX_VALUE, byteArrayOf(1)) }
        assertFailsWith<IllegalArgumentException> { UploadChunkAssembler(maxSizeBytes = 0) }
        assertFailsWith<IllegalArgumentException> { UploadChunkAssembler(maxSizeBytes = Int.MAX_VALUE.toLong() + 1) }
        assertFailsWith<IllegalArgumentException> { UploadChunkAssembler(maxSizeBytes = 4, expectedSize = 5) }
        assertFailsWith<IllegalArgumentException> { UploadChunkAssembler(expectedSize = -1) }
        assertFailsWith<IllegalArgumentException> {
            UploadChunkAssembler(expectedChecksum = FileChecksum("sha256", "aabb"))
        }
    }
}
