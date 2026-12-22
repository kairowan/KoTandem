package io.kotandem.file.transfer

import io.kotandem.file.model.FileContentTypes
import io.kotandem.file.model.FileInfo
import io.kotandem.file.model.FileLimits
import io.kotandem.file.model.FileNames

/** 策略拒绝的稳定原因；不携带输入文本，可直接用于 HTTP 状态映射。 */
enum class FilePolicyReason {
    /** 字节数超过 [FilePolicy.maxFileSizeBytes]。 */
    FileTooLarge,

    /** contentType 声明非法或不在白名单中。 */
    ContentTypeNotAllowed,

    /** contentType 命中了显式拒绝列表。 */
    ContentTypeDenied,

    /** 扩展名缺失、非法或不在白名单中。 */
    ExtensionNotAllowed,

    /** 扩展名命中了显式拒绝列表。 */
    ExtensionDenied,
}

/** 一次策略拒绝的结构化结果；仅大小拒绝时 [limitBytes] 携带上限。 */
data class FilePolicyViolation(val reason: FilePolicyReason, val limitBytes: Long? = null)

/** 文件违反安全策略时抛出，调用方通过 [violation] 决定响应，不解析异常消息。 */
class FilePolicyException(val violation: FilePolicyViolation) :
    Exception("File rejected by policy: ${violation.reason}")

/**
 * 上传准入策略：限制总大小，并要求 contentType 和扩展名同时通过拒绝列表和白名单。
 *
 * 默认值适合普通文档或图片上传：64 MiB 上限；允许常见图片、PDF、纯文本、CSV、JSON、ZIP 和
 * `application/octet-stream`；显式拒绝 HTML、SVG、JavaScript、可执行文件和脚本类扩展名。空的白名单
 * 表示拒绝全部；拒绝列表始终优先于白名单。构造时集合会规范化（媒体类型取基础类型并转小写，扩展名去除
 * 前导点并转小写），非法集合元素抛出 [IllegalArgumentException]。
 *
 * contentType 和扩展名都来自不可信声明，二者都通过也不能证明内容安全。入口应拒绝路径穿越的展示名、
 * 设置 `Content-Disposition: attachment` 与 `X-Content-Type-Options: nosniff`，需要更强保证时另行嗅探
 * 内容或转码。策略本身是无状态值对象，可在多个请求间共享；它不负责写入限流和配额。
 */
class FilePolicy(
    val maxFileSizeBytes: Long = FileLimits.DEFAULT_MAX_FILE_SIZE_BYTES,
    allowedContentTypes: Set<String> = DEFAULT_ALLOWED_CONTENT_TYPES,
    allowedExtensions: Set<String> = DEFAULT_ALLOWED_EXTENSIONS,
    deniedContentTypes: Set<String> = DEFAULT_DENIED_CONTENT_TYPES,
    deniedExtensions: Set<String> = DEFAULT_DENIED_EXTENSIONS,
) {
    private val allowedContentTypeSet = normalizeContentTypes(allowedContentTypes)
    private val allowedExtensionSet = normalizeExtensions(allowedExtensions)
    private val deniedContentTypeSet = normalizeContentTypes(deniedContentTypes)
    private val deniedExtensionSet = normalizeExtensions(deniedExtensions)

    init {
        require(maxFileSizeBytes >= 0) { "Invalid file size limit" }
    }

    /** 只检查 contentType 与扩展名，不看大小；通过返回 null，否则返回第一个拒绝原因。 */
    fun checkMetadata(name: String, contentType: String): FilePolicyViolation? {
        val normalizedType = FileContentTypes.normalize(contentType)
            ?: return FilePolicyViolation(FilePolicyReason.ContentTypeNotAllowed)
        if (normalizedType in deniedContentTypeSet) {
            return FilePolicyViolation(FilePolicyReason.ContentTypeDenied)
        }
        if (normalizedType !in allowedContentTypeSet) {
            return FilePolicyViolation(FilePolicyReason.ContentTypeNotAllowed)
        }
        val extension = FileNames.extensionOf(name)
        if (extension in deniedExtensionSet) {
            return FilePolicyViolation(FilePolicyReason.ExtensionDenied)
        }
        if (extension !in allowedExtensionSet) {
            return FilePolicyViolation(FilePolicyReason.ExtensionNotAllowed)
        }
        return null
    }

    /** 检查非负字节数是否不超过上限；通过返回 null，超限时返回带 [FilePolicyViolation.limitBytes] 的拒绝。 */
    fun checkSize(sizeBytes: Long): FilePolicyViolation? {
        require(sizeBytes >= 0) { "Invalid file size" }
        if (sizeBytes > maxFileSizeBytes) {
            return FilePolicyViolation(FilePolicyReason.FileTooLarge, maxFileSizeBytes)
        }
        return null
    }

    /** 依次检查扩展名/类型和大小；通过返回 null。 */
    fun check(name: String, contentType: String, sizeBytes: Long): FilePolicyViolation? =
        checkMetadata(name, contentType) ?: checkSize(sizeBytes)

    /** 对已有公开元数据执行完整检查；未知大小不适用此重载。 */
    fun check(info: FileInfo): FilePolicyViolation? = check(info.name, info.contentType, info.size)

    /** 完整检查并在拒绝时抛出携带结构化原因的 [FilePolicyException]。 */
    fun requireAccepted(name: String, contentType: String, sizeBytes: Long) {
        check(name, contentType, sizeBytes)?.let { throw FilePolicyException(it) }
    }

    companion object {
        /** 默认允许的基础媒体类型白名单；大文件场景应重新评估内存与磁盘配额。 */
        val DEFAULT_ALLOWED_CONTENT_TYPES: Set<String> = setOf(
            "image/png",
            "image/jpeg",
            "image/gif",
            "image/webp",
            "application/pdf",
            "text/plain",
            "text/csv",
            "application/json",
            "application/zip",
            "application/octet-stream",
        )

        /** 默认允许的小写扩展名白名单。 */
        val DEFAULT_ALLOWED_EXTENSIONS: Set<String> = setOf(
            "png",
            "jpg",
            "jpeg",
            "gif",
            "webp",
            "pdf",
            "txt",
            "csv",
            "json",
            "zip",
        )

        /** 默认显式拒绝的高风险基础媒体类型；即使自定义白名单包含它们也会先被拒绝。 */
        val DEFAULT_DENIED_CONTENT_TYPES: Set<String> = setOf(
            "text/html",
            "application/xhtml+xml",
            "image/svg+xml",
            "application/javascript",
            "text/javascript",
            "application/x-sh",
            "application/x-msdownload",
            "application/x-executable",
            "application/x-dosexec",
            "application/x-msi",
        )

        /** 默认显式拒绝的脚本和可执行扩展名。 */
        val DEFAULT_DENIED_EXTENSIONS: Set<String> = setOf(
            "html",
            "htm",
            "xhtml",
            "svg",
            "js",
            "mjs",
            "cjs",
            "sh",
            "bash",
            "bat",
            "cmd",
            "ps1",
            "exe",
            "dll",
            "msi",
            "com",
            "scr",
            "php",
            "jar",
        )

        private val EXTENSION_PATTERN = Regex("[a-z0-9][a-z0-9+_-]{0,15}")

        private fun normalizeContentTypes(values: Set<String>): Set<String> = values.map { value ->
            FileContentTypes.normalize(value) ?: throw IllegalArgumentException("Invalid content type in policy")
        }.toSet()

        private fun normalizeExtensions(values: Set<String>): Set<String> = values.map { value ->
            val normalized = value.lowercase().removePrefix(".")
            require(EXTENSION_PATTERN.matches(normalized)) { "Invalid extension in policy" }
            normalized
        }.toSet()
    }
}
