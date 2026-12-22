package io.kotandem.file.transfer

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileChecksumMismatchException
import io.kotandem.file.model.FileLimits

/** 组装器拒绝一个上传分块的稳定原因。 */
enum class UploadChunkRejection {
    /** 分块结束位置超过总上限或声明的期望总大小。 */
    ExceedsSizeLimit,

    /** 与已接受的分块重叠但并非完全相同的重试。 */
    OverlapConflict,

    /** 分块声明的摘要与实际内容不符。 */
    ChecksumMismatch,

    /** 分块声明的摘要算法不是本模块可验证的 FNV-1a 64 位。 */
    UnsupportedChecksum,
}

/** 接受一个分块后的结果；[contiguousBytes] 是从 0 开始的连续前缀。 */
sealed interface UploadChunkResult {
    /** 从偏移 0 开始连续收到的字节数。 */
    val contiguousBytes: Long

    /** 已接收字节无空洞；声明了期望总大小时还包括已达到期望总大小。总大小未知时还需调用方决定何时收完。 */
    val complete: Boolean

    /**
     * Project Name: KoTandem
     * Class Name: Accepted
     * Description: 新分块被接受，计入了已接收字节数。
     */
    data class Accepted(override val contiguousBytes: Long, override val complete: Boolean) : UploadChunkResult

    /**
     * Project Name: KoTandem
     * Class Name: Duplicate
     * Description: 重试分块与已接受内容完全一致，未重复计入已接收字节数。
     */
    data class Duplicate(override val contiguousBytes: Long, override val complete: Boolean) : UploadChunkResult

    /**
     * Project Name: KoTandem
     * Class Name: Rejected
     * Description: 分块没有改变组装器状态，携带稳定拒绝原因。
     */
    data class Rejected(
        val reason: UploadChunkRejection,
        override val contiguousBytes: Long,
        override val complete: Boolean,
    ) : UploadChunkResult
}

/**
 * 在内存中按偏移合并分块上传，提供幂等重试、空洞检查、大小上限和最终摘要校验。
 *
 * 分块可以按任意顺序到达；相同偏移、相同长度且字节完全相同的重试返回
 * [UploadChunkResult.Duplicate] 而不重复计数，任何其他重叠都返回
 * [UploadChunkRejection.OverlapConflict]。分块结束位置不能超过 `maxSizeBytes`，声明了 `expectedSize`
 * 时也不能超过它。总大小未知时 [UploadChunkResult.complete] 可能在任何连续无空洞时变为 true；调用方应自行
 * 决定是否收完。字节只保存在本对象内，最多 `maxSizeBytes`，默认 64 MiB，且必须不大于 Int 最大值。
 *
 * 组装器的操作是同步纯内存计算，不阻塞 I/O，也不观察协程取消；调用方应控制分块大小与并发，把大文件
 * 上传的块落到临时存储而不是长期留在内存。它不解析 HTTP、不持久化上传元数据、不构造响应，也不发送
 * [ResumeState] 或进度回调；kotandem-server 的续传路由用其做会话内分块校验。expectedChecksum 只支持
 * FNV-1a 64 位算法。
 */
class UploadChunkAssembler(
    val maxSizeBytes: Long = FileLimits.DEFAULT_MAX_FILE_SIZE_BYTES,
    val expectedSize: Long? = null,
    val expectedChecksum: FileChecksum? = null,
) {
    private val chunks = mutableMapOf<Long, UploadChunk>()

    /** 已接受且去重后的总字节数；可能包含不连续区间。 */
    var receivedBytes: Long = 0L
        private set

    init {
        require(maxSizeBytes in 1..Int.MAX_VALUE.toLong()) { "Invalid upload size limit" }
        require(expectedSize == null || expectedSize in 0..maxSizeBytes) { "Invalid expected upload size" }
        require(expectedChecksum == null || expectedChecksum.algorithm == FileChecksum.FNV1A64) {
            "Unsupported upload checksum algorithm"
        }
    }

    /** 从偏移 0 开始没有任何空洞的连续前缀长度。 */
    val contiguousBytes: Long
        get() {
            var position = 0L
            for (chunk in chunks.values.sortedBy { it.offset }) {
                if (chunk.offset != position) break
                position = chunk.endExclusive
            }
            return position
        }

    /** 已接受的全部字节是否连续，没有尚未补齐的空洞。 */
    val isContiguous: Boolean get() = contiguousBytes == receivedBytes

    /** 是否可立即组装；声明了期望总大小时还要求连续前缀等于期望值。 */
    val isComplete: Boolean get() = isContiguous && (expectedSize == null || contiguousBytes == expectedSize)

    /** 尝试接受一个分块；重复和拒绝都不会改变已接受内容。 */
    fun accept(chunk: UploadChunk): UploadChunkResult {
        val limit = if (expectedSize == null) maxSizeBytes else minOf(maxSizeBytes, expectedSize)
        if (chunk.endExclusive > limit) return rejected(UploadChunkRejection.ExceedsSizeLimit)
        val checksum = chunk.checksum
        if (checksum != null) {
            if (checksum.algorithm != FileChecksum.FNV1A64) {
                return rejected(UploadChunkRejection.UnsupportedChecksum)
            }
            if (FileChecksum.fnv1a64(chunk.bytes) != checksum) {
                return rejected(UploadChunkRejection.ChecksumMismatch)
            }
        }
        val existing = chunks[chunk.offset]
        if (existing != null) {
            if (existing.length == chunk.length && existing.bytes.contentEquals(chunk.bytes)) {
                return UploadChunkResult.Duplicate(contiguousBytes, isComplete)
            }
            return rejected(UploadChunkRejection.OverlapConflict)
        }
        for (accepted in chunks.values) {
            if (chunk.offset < accepted.endExclusive && accepted.offset < chunk.endExclusive) {
                return rejected(UploadChunkRejection.OverlapConflict)
            }
        }
        chunks[chunk.offset] = chunk
        receivedBytes += chunk.length
        return UploadChunkResult.Accepted(contiguousBytes, isComplete)
    }

    /**
     * 返回完整内容副本。未连续或未满足期望总大小抛出 [IllegalStateException]，期望摘要不匹配抛出
     * [FileChecksumMismatchException]；成功时已完整性检查，不保留本次副本的引用。
     */
    fun assemble(): ByteArray {
        check(isComplete) { "Upload is incomplete" }
        val result = ByteArray(receivedBytes.toInt())
        var position = 0
        for (chunk in chunks.values.sortedBy { it.offset }) {
            check(chunk.offset == position.toLong()) { "Upload is incomplete" }
            chunk.bytes.copyInto(result, destinationOffset = position)
            position += chunk.length
        }
        check(position == result.size) { "Upload is incomplete" }
        val expected = expectedChecksum
        if (expected != null) {
            val actual = FileChecksum.fnv1a64(result)
            if (actual != expected) throw FileChecksumMismatchException(expected, actual)
        }
        return result
    }

    private fun rejected(reason: UploadChunkRejection): UploadChunkResult.Rejected =
        UploadChunkResult.Rejected(reason, contiguousBytes, isComplete)
}
