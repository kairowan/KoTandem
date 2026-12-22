package io.kotandem.file.model

import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: FileInfo
 * Description: 描述可安全暴露给客户端的文件元数据，不包含存储路径、所有者、权限或内部审计信息。
 *
 * `id` 是经过校验的存储标识，`name` 是允许各语言的展示名；`contentType` 必须已经是小写、不带参数的
 * 基础媒体类型，上传入口先用 [FileContentTypes.normalize] 规范化原始声明。`size` 为字节数，非负；
 * `checksum` 可为空，本模块存储生成的值为 FNV-1a 64 位；`createdAtMillis` 为 Unix 纪元毫秒，未知时为空。
 * 构造时校验上述字段，反序列化损坏数据也会失败而不是生成非法对象。
 */
@Serializable
data class FileInfo(
    val id: String,
    val name: String,
    val contentType: String,
    val size: Long,
    val checksum: FileChecksum? = null,
    val createdAtMillis: Long? = null,
) {
    init {
        FileNames.requireId(id)
        FileNames.requireName(name)
        FileContentTypes.requireValid(contentType)
        require(size >= 0) { "Invalid file size" }
        require(createdAtMillis == null || createdAtMillis >= 0) { "Invalid creation time" }
    }
}
