package io.kotandem.file.transfer

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileInfo
import io.kotandem.file.model.FileLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Project Name: KoTandem
 * Class Name: FilePolicyTest
 * Description: 验证默认与自定义上传策略的类型、扩展名拒绝、大小边界、集合规范化和多语言名称。
 */
class FilePolicyTest {
    @Test
    fun defaultPolicyAllowsSafeDocumentsAndRejectsActiveOrExecutableFiles() {
        val policy = FilePolicy()
        assertNull(policy.check("photo.PNG", "IMAGE/PNG; charset=binary", 1024))
        assertNull(policy.check("report.pdf", "application/pdf", 100))
        assertNull(policy.check("notes.txt", "text/plain", 0))
        assertNull(policy.check("data.json", "application/json", 1024))
        assertNull(policy.check("archive.zip", "application/zip", 1024))
        assertNull(policy.check("table.csv", "text/csv", 1024))
        assertNull(policy.check("blob.png", "application/octet-stream", 1024))
        assertNull(policy.check("boundary.txt", "text/plain", FileLimits.DEFAULT_MAX_FILE_SIZE_BYTES))

        assertEquals(FilePolicyReason.ContentTypeDenied, policy.check("page.html", "text/html", 10)?.reason)
        assertEquals(FilePolicyReason.ContentTypeDenied, policy.check("photo.svg", "image/svg+xml", 10)?.reason)
        assertEquals(FilePolicyReason.ExtensionDenied, policy.check("script.sh", "text/plain", 10)?.reason)
        assertEquals(
            FilePolicyReason.ExtensionDenied,
            policy.check("binary.exe", "application/octet-stream", 10)?.reason,
        )
        assertEquals(
            FilePolicyReason.ExtensionNotAllowed,
            policy.check("binary.bin", "application/octet-stream", 10)?.reason,
        )
        assertEquals(FilePolicyReason.ExtensionNotAllowed, policy.check("README", "text/plain", 10)?.reason)
        assertEquals(
            FilePolicyReason.ContentTypeNotAllowed,
            policy.check("weird.xyz", "application/x-weird", 10)?.reason,
        )
        assertEquals(FilePolicyReason.ContentTypeNotAllowed, policy.check("a.txt", "not a type", 1)?.reason)
        assertEquals(
            FilePolicyReason.ExtensionNotAllowed,
            policy.check("photo.xyz", "image/png", 10)?.reason,
        )

        val tooLarge = policy.check("ledger.pdf", "application/pdf", FileLimits.DEFAULT_MAX_FILE_SIZE_BYTES + 1)
        assertEquals(FilePolicyReason.FileTooLarge, tooLarge?.reason)
        assertEquals(FileLimits.DEFAULT_MAX_FILE_SIZE_BYTES, tooLarge?.limitBytes)
        assertNull(policy.checkSize(FileLimits.DEFAULT_MAX_FILE_SIZE_BYTES))
        assertEquals(FilePolicyReason.FileTooLarge, policy.checkSize(FileLimits.DEFAULT_MAX_FILE_SIZE_BYTES + 1)?.reason)
        assertFailsWith<IllegalArgumentException> { policy.checkSize(-1) }
        assertFailsWith<IllegalArgumentException> { policy.check("a.txt", "text/plain", -1) }

        val info = FileInfo(
            id = "photo",
            name = "photo.PNG",
            contentType = "image/png",
            size = 10,
            checksum = FileChecksum.fnv1a64(byteArrayOf(1, 2)),
        )
        assertNull(policy.check(info))
        policy.requireAccepted("photo.PNG", "image/png", 10)
        val thrown = assertFailsWith<FilePolicyException> {
            policy.requireAccepted("page.html", "text/html", 10)
        }
        assertEquals(FilePolicyReason.ContentTypeDenied, thrown.violation.reason)
    }

    @Test
    fun customPolicyNormalizesSetsAndDeniedListsTakePriority() {
        val normalized = FilePolicy(
            maxFileSizeBytes = 10,
            allowedContentTypes = setOf("Text/HTML"),
            allowedExtensions = setOf(".HTML"),
            deniedContentTypes = emptySet(),
            deniedExtensions = emptySet(),
        )
        assertNull(normalized.checkMetadata("page.HTML", "TEXT/HTML; charset=utf-8"))
        assertNull(normalized.check("page.html", "text/html", 10))
        assertEquals(FilePolicyReason.FileTooLarge, normalized.check("page.html", "text/html", 11)?.reason)

        val contentDenied = FilePolicy(
            allowedContentTypes = setOf("text/html"),
            allowedExtensions = setOf("html"),
            deniedExtensions = emptySet(),
        )
        assertEquals(FilePolicyReason.ContentTypeDenied, contentDenied.check("page.html", "text/html", 1)?.reason)
        val extensionDenied = FilePolicy(
            allowedContentTypes = setOf("text/plain"),
            allowedExtensions = setOf("sh"),
        )
        assertEquals(FilePolicyReason.ExtensionDenied, extensionDenied.check("script.sh", "text/plain", 1)?.reason)

        val emptyAllow = FilePolicy(allowedContentTypes = emptySet(), allowedExtensions = emptySet())
        assertEquals(FilePolicyReason.ContentTypeNotAllowed, emptyAllow.check("a.txt", "text/plain", 1)?.reason)

        val zero = FilePolicy(maxFileSizeBytes = 0)
        assertNull(zero.check("a.txt", "text/plain", 0))
        val zeroViolation = zero.check("a.txt", "text/plain", 1)
        assertEquals(FilePolicyReason.FileTooLarge, zeroViolation?.reason)
        assertEquals(0L, zeroViolation?.limitBytes)

        assertFailsWith<IllegalArgumentException> { FilePolicy(maxFileSizeBytes = -1) }
        assertFailsWith<IllegalArgumentException> { FilePolicy(allowedContentTypes = setOf("bad type")) }
        assertFailsWith<IllegalArgumentException> { FilePolicy(allowedExtensions = setOf(".")) }
        assertFailsWith<IllegalArgumentException> { FilePolicy(allowedExtensions = setOf("two words")) }
    }

    @Test
    fun acceptsMultilingualNamesWhenExtensionIsAllowed() {
        val policy = FilePolicy()
        for ((name, contentType) in listOf(
            "报告 2026.PDF" to "application/pdf",
            "résumé.txt" to "text/plain",
            "ファイル.csv" to "text/csv",
            "файл.json" to "application/json",
            "文档😀.txt" to "text/plain",
        )) {
            assertNull(policy.check(name, contentType, 100), name)
        }
        assertEquals(FilePolicyReason.ExtensionNotAllowed, policy.check("文件.文档", "text/plain", 1)?.reason)
    }
}
