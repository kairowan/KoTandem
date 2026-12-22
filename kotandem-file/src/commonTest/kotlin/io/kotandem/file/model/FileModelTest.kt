package io.kotandem.file.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: FileModelTest
 * Description: 验证文件标识、名称、媒体类型、校验和、公开模型和字节范围的校验与序列化行为。
 */
class FileModelTest {
    @Test
    fun identifiersRejectTraversalControlsAndEmptyValues() {
        assertTrue(FileNames.isValidId("a"))
        assertTrue(FileNames.isValidId("abc-DEF_09"))
        assertTrue(FileNames.isValidId("a".repeat(FileLimits.MAX_ID_LENGTH)))
        for (invalid in listOf(
            "",
            " ",
            ".",
            "..",
            "../x",
            "a/b",
            "a\\b",
            "a.b",
            "-a",
            "_a",
            "hello world",
            "é",
            "a".repeat(FileLimits.MAX_ID_LENGTH + 1),
        )) {
            assertFalse(FileNames.isValidId(invalid), "id should be rejected: $invalid")
            assertEquals(
                "Invalid file identifier",
                assertFailsWith<IllegalArgumentException> { FileNames.requireId(invalid) }.message,
            )
        }
        for (name in listOf(
            "报告 2026.pdf",
            "résumé.txt",
            "ファイル.csv",
            "файл.json",
            "photo😀.png",
            "archive.tar.gz",
            "a b.txt",
        )) {
            assertTrue(FileNames.isValidName(name), "name should be accepted: $name")
            assertEquals(name, FileNames.requireName(name))
        }
        for (invalid in listOf(
            "",
            "   ",
            ".",
            "..",
            "a/b",
            "a\\b",
            "bad\u0000name",
            "line\nbreak",
            "tab\tname",
            "trap\u202Etxt",
            "a".repeat(FileLimits.MAX_FILE_NAME_LENGTH + 1),
        )) {
            assertFalse(FileNames.isValidName(invalid), "name should be rejected: $invalid")
            assertEquals(
                "Invalid file name",
                assertFailsWith<IllegalArgumentException> { FileNames.requireName(invalid) }.message,
            )
        }
    }

    @Test
    fun extractsLowercaseExtensionsWithoutHiddenFilePitfalls() {
        assertEquals("pdf", FileNames.extensionOf("报告 2026.PDF"))
        assertEquals("txt", FileNames.extensionOf("résumé.TXT"))
        assertEquals("gz", FileNames.extensionOf("archive.tar.gz"))
        assertEquals("", FileNames.extensionOf("README"))
        assertEquals("", FileNames.extensionOf(".bashrc"))
        assertEquals("", FileNames.extensionOf("name."))
        assertEquals("", FileNames.extensionOf("."))
    }

    @Test
    fun normalizesAndValidatesCanonicalContentTypes() {
        assertEquals("image/png", FileContentTypes.normalize("IMAGE/PNG; charset=binary"))
        assertEquals("application/pdf", FileContentTypes.normalize(" application/pdf "))
        assertEquals("application/vnd.kotandem+json", FileContentTypes.normalize("application/vnd.kotandem+json"))
        for (invalid in listOf(
            "",
            "image",
            "image/",
            "/png",
            "image/*",
            "image/png\r\nX: y",
            "image /png",
            "image/png extra",
        )) {
            assertNull(FileContentTypes.normalize(invalid), "content type should be invalid: $invalid")
        }
        assertTrue(FileContentTypes.isValid("image/png"))
        assertFalse(FileContentTypes.isValid("Image/PNG"))
        assertFalse(FileContentTypes.isValid("image/png; charset=binary"))
        assertEquals("text/plain", FileContentTypes.requireValid("text/plain"))
        assertFailsWith<IllegalArgumentException> { FileContentTypes.requireValid("Image/PNG") }
    }

    @Test
    fun fileInfoValidatesSafeFields() {
        val checksum = FileChecksum.fnv1a64("hello".encodeToByteArray())
        val info = FileInfo(
            id = "doc-1",
            name = "报告 2026.PDF",
            contentType = "application/pdf",
            size = 5,
            checksum = checksum,
            createdAtMillis = 123,
        )
        assertEquals("报告 2026.PDF", info.name)
        assertEquals(checksum, info.checksum)
        assertFailsWith<IllegalArgumentException> { info.copy(id = "../escape") }
        assertFailsWith<IllegalArgumentException> { info.copy(name = "line\nbreak.txt") }
        assertFailsWith<IllegalArgumentException> { info.copy(contentType = "Application/PDF") }
        assertFailsWith<IllegalArgumentException> { info.copy(size = -1) }
        assertFailsWith<IllegalArgumentException> { info.copy(createdAtMillis = -1) }
    }

    @Test
    fun checksumMatchesKnownFnvVectorsAndIncrementalUpdates() {
        assertEquals("cbf29ce484222325", FileChecksum.fnv1a64(ByteArray(0)).value)
        assertEquals("af63dc4c8601ec8c", FileChecksum.fnv1a64("a".encodeToByteArray()).value)
        assertEquals("85944171f73967e8", FileChecksum.fnv1a64("foobar".encodeToByteArray()).value)
        assertEquals("a430d84680aabd0b", FileChecksum.fnv1a64("hello".encodeToByteArray()).value)
        assertEquals("678e069e4cb18384", FileChecksum.fnv1a64("报告".encodeToByteArray()).value)

        val input = "hello, KoTandem 文件".encodeToByteArray()
        val accumulator = FileChecksumAccumulator()
        accumulator.update(input, 0, 3)
        val partial = accumulator.finish()
        accumulator.update(input, 3, input.size - 3)
        val complete = accumulator.finish()
        assertEquals(FileChecksum.fnv1a64(input), complete)
        assertNotEquals(partial, complete)
        assertEquals(FileChecksum.FNV1A64, complete.algorithm)
        assertEquals(16, complete.value.length)
        assertFailsWith<IllegalArgumentException> { accumulator.update(input, input.size + 1, 0) }
        assertFailsWith<IllegalArgumentException> { accumulator.update(input, 0, input.size + 1) }

        assertFailsWith<IllegalArgumentException> { FileChecksum("FNV1A64", "00") }
        assertFailsWith<IllegalArgumentException> { FileChecksum("fnv1a64", "abc") }
        assertFailsWith<IllegalArgumentException> { FileChecksum("fnv1a64", "gg") }
        val mismatch = FileChecksumMismatchException(
            FileChecksum("fnv1a64", "00"),
            FileChecksum("fnv1a64", "01"),
        )
        assertEquals("00", mismatch.expected.value)
        assertEquals("01", mismatch.actual.value)
    }

    @Test
    fun fileInfoRoundTripsJsonWithUnicodeNameAndChecksum() {
        val info = FileInfo(
            id = "json-1",
            name = "файл 报告 😀.json",
            contentType = "application/json",
            size = 42,
            checksum = FileChecksum.fnv1a64(ByteArray(42) { it.toByte() }),
            createdAtMillis = 987654321,
        )
        val encoded = Json.encodeToString(FileInfo.serializer(), info)
        assertEquals(info, Json.decodeFromString(FileInfo.serializer(), encoded))
    }

    @Test
    fun fileRangeValidatesBoundsAndComputesLength() {
        val range = FileRange(2, 7)
        assertEquals(6, range.length)
        assertFailsWith<IllegalArgumentException> { FileRange(-1, 4) }
        assertFailsWith<IllegalArgumentException> { FileRange(5, 4) }
        assertFailsWith<IllegalArgumentException> { FileRange(0, Long.MAX_VALUE) }
    }
}
