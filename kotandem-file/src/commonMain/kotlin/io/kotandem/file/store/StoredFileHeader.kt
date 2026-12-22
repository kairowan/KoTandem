package io.kotandem.file.store

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileInfo
import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: StoredFileHeader
 * Description: 本地单文件存储头的版本化 JSON 形状，与内容位于同一个原子替换的文件中。
 *
 * 头部不记录存储目录或绝对路径，只保存公开元数据；读取时重新校验格式版本、标识和完整文件长度。
 * 类型为 internal，外部调用方只看到 [FileInfo]。
 */
@Serializable
internal data class StoredFileHeader(
    val format: Int,
    val id: String,
    val name: String,
    val contentType: String,
    val size: Long,
    val checksum: FileChecksum,
    val createdAtMillis: Long? = null,
) {
    /** 转换为经过构造校验的公开元数据。 */
    fun toFileInfo(): FileInfo = FileInfo(id, name, contentType, size, checksum, createdAtMillis)
}
