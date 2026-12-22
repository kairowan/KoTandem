package io.kotandem.file.transfer

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileContentTypes
import io.kotandem.file.model.FileLimits
import io.kotandem.file.model.FileNames
import io.kotandem.file.model.FileRange
import kotlinx.serialization.Serializable

/**
 * 服务端保存的断点续传上传元数据：从偏移 0 起连续确认的字节数、已知总大小、分块大小和期望摘要。
 *
 * `uploadedBytes` 只表示连续前缀长度，不表示零散收到多少字节。总大小未知时只能继续顺序接收，完成后由
 * 服务端自行确定。所有字段在构造和反序列化时校验；上传标识和展示名满足 [FileNames] 规则，类型为规范
 * 基础媒体类型，分块大小在 [FileLimits] 允许范围内。与 [UploadChunkAssembler] 不同，本类型只描述持久化
 * 元数据，不保存内容，也不写 HTTP 响应。
 */
@Serializable
data class ResumeState(
    val uploadId: String,
    val name: String,
    val contentType: String,
    val totalSize: Long? = null,
    val uploadedBytes: Long = 0,
    val chunkSize: Int = FileLimits.DEFAULT_CHUNK_SIZE_BYTES,
    val checksum: FileChecksum? = null,
    val updatedAtMillis: Long? = null,
) {
    init {
        FileNames.requireId(uploadId)
        FileNames.requireName(name)
        FileContentTypes.requireValid(contentType)
        require(totalSize == null || totalSize >= 0) { "Invalid upload total size" }
        require(uploadedBytes >= 0) { "Invalid uploaded byte count" }
        require(totalSize == null || uploadedBytes <= totalSize) { "Uploaded bytes exceed total size" }
        require(chunkSize in 1..FileLimits.MAX_CHUNK_SIZE_BYTES) { "Invalid upload chunk size" }
        require(updatedAtMillis == null || updatedAtMillis >= 0) { "Invalid upload update time" }
    }

    /** 总大小已知且连续前缀已达到总大小时为 true。 */
    val isComplete: Boolean get() = totalSize != null && uploadedBytes == totalSize

    /** 总大小已知时的剩余字节数；总大小未知时为 null。 */
    val remainingBytes: Long? get() = totalSize?.let { it - uploadedBytes }

    /** 下一次应从何处读取/上传；已完成或总大小未知时返回 null。 */
    fun nextChunkRange(): FileRange? {
        val total = totalSize ?: return null
        if (uploadedBytes >= total) return null
        val length = minOf(chunkSize.toLong(), total - uploadedBytes)
        return FileRange(uploadedBytes, uploadedBytes + length - 1)
    }

    /**
     * 比较客户端声明或请求的下一个偏移与服务端连续前缀：相等为 [ResumeOffsetStatus.Matches]；小于已确认
     * 字节数为 [ResumeOffsetStatus.Behind]（客户端需重新获取元数据）；更大为 [ResumeOffsetStatus.Ahead]；
     * 负数或超过已知总大小为 [ResumeOffsetStatus.Invalid]。
     */
    fun offsetStatus(offset: Long): ResumeOffsetStatus = when {
        offset < 0 -> ResumeOffsetStatus.Invalid
        totalSize != null && offset > totalSize -> ResumeOffsetStatus.Invalid
        offset == uploadedBytes -> ResumeOffsetStatus.Matches
        offset < uploadedBytes -> ResumeOffsetStatus.Behind
        else -> ResumeOffsetStatus.Ahead
    }

    /** 要求客户端声明偏移等于服务端下一个偏移；否则抛出带状态和数值的 [ResumeOffsetMismatchException]。 */
    fun requireNextOffset(offset: Long) {
        val status = offsetStatus(offset)
        if (status != ResumeOffsetStatus.Matches) {
            throw ResumeOffsetMismatchException(uploadedBytes, offset, status)
        }
    }
}

/** 客户端声明偏移与服务端连续已上传前缀的关系。 */
enum class ResumeOffsetStatus {
    /** 与服务端下一个偏移一致，可以继续上传。 */
    Matches,

    /** 小于服务端已确认偏移；客户端应重新读取续传元数据，不可重复提交旧块。 */
    Behind,

    /** 超过服务端已确认偏移但未超过已知总大小；不能跳过尚未确认的字节。 */
    Ahead,

    /** 偏移为负或超过已知总大小。 */
    Invalid,
}

/** 续传偏移校验失败：携带期望偏移、实际偏移和稳定状态，不包含文件内容。 */
class ResumeOffsetMismatchException(
    val expectedOffset: Long,
    val actualOffset: Long,
    val status: ResumeOffsetStatus,
) : Exception("Resume offset does not match server state")
