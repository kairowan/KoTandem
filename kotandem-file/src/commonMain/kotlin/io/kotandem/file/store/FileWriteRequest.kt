package io.kotandem.file.store

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileContentTypes
import io.kotandem.file.model.FileNames

/**
 * Project Name: KoTandem
 * Class Name: FileWriteRequest
 * Description: 保存一次流式写入所需的已验证元数据和覆盖选择。
 *
 * [id]、[name] 和 [contentType] 必须分别满足 [FileNames] 与 [FileContentTypes] 的规范形式。
 * [expectedSize] 为 null 表示由源 EOF 决定实际大小；非空时内容长度必须与之相等。 [expectedChecksum]
 * 非空时只支持 [FileChecksum.FNV1A64] 算法，保存过程会重新计算并校验；其他算法应在上层自行验证。
 * [overwrite] 为 false 时，同一标识已存在会在提交前抛出 [FileExistsException]；为 true 时旧文件仅在
 * 新内容完整提交后可见地被替换。大小上限由存储持有的 `FilePolicy` 在保存期间强制，而不只依赖此请求。
 */
data class FileWriteRequest(
    val id: String,
    val name: String,
    val contentType: String,
    val expectedSize: Long? = null,
    val expectedChecksum: FileChecksum? = null,
    val overwrite: Boolean = false,
) {
    init {
        FileNames.requireId(id)
        FileNames.requireName(name)
        FileContentTypes.requireValid(contentType)
        require(expectedSize == null || expectedSize >= 0) { "Invalid expected file size" }
        require(expectedChecksum == null || expectedChecksum.algorithm == FileChecksum.FNV1A64) {
            "Unsupported expected checksum algorithm"
        }
    }
}
