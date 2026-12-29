package io.kotandem.file.store

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileChecksumMismatchException
import io.kotandem.file.model.FileRange
import io.kotandem.file.transfer.AwsCredentials
import io.kotandem.file.transfer.AwsSigV4
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: S3FileStorageTest
 * Description: 验证 AwsSigV4 签名与预签名 URL、单次上传、Multipart 分片与失败自动中止、Range 读取、校验和及覆盖保护。
 */
class S3FileStorageTest {
    private val testCredentials = AwsCredentials(
        accessKeyId = "AKIAIOSFODNN7EXAMPLE",
        secretAccessKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
    )

    @Test
    fun awsSigV4MatchesOfficialGetObjectVectorAndPresignsUrl() {
        // AWS S3 SigV4 官方文档标准测试向量（GET /test.txt）
        val signed = AwsSigV4.signRequest(
            method = "GET",
            host = "examplebucket.s3.amazonaws.com",
            canonicalUri = "/test.txt",
            headers = mapOf("Range" to "bytes=0-9"),
            payloadHashHex = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            credentials = testCredentials,
            region = "us-east-1",
            amzDate = "20130524T000000Z",
        )
        assertEquals(
            "f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
            signed.signature,
        )
        assertEquals("20130524T000000Z", AwsSigV4.formatAmzDate(1_369_353_600_000L))

        val presigned = AwsSigV4.presignUrl(
            scheme = "https",
            host = "examplebucket.s3.amazonaws.com",
            canonicalUri = "/test.txt",
            method = "GET",
            credentials = testCredentials,
            region = "us-east-1",
            amzDate = "20130524T000000Z",
            expiresSeconds = 86_400L,
        )
        assertTrue(presigned.endsWith("&X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404"))
    }

    @Test
    fun supportsSinglePutRangeStatDeleteOverwriteAndPresignedUrls() = runTest {
        val backend = FakeS3Server()
        val storage = S3FileStorage(
            config = S3StorageConfig(
                endpoint = "http://127.0.0.1:9000",
                region = "auto",
                bucket = "kotandem-assets",
                credentials = testCredentials,
                keyPrefix = "prod/files",
                pathStyle = true,
                multipartThresholdBytes = 1024L,
                multipartPartBytes = 256,
            ),
            transport = backend,
            clock = { 1_700_000_000_000L },
        )

        val payload = "hello kotandem s3 storage!".encodeToByteArray()
        val expectedChecksum = FileChecksum.fnv1a64(payload)
        val info = storage.save(
            FileWriteRequest(
                id = "doc-1",
                name = "hello report.txt",
                contentType = "text/plain",
                expectedSize = payload.size.toLong(),
                expectedChecksum = expectedChecksum,
            ),
            ByteArrayFileSource(payload),
        )
        assertEquals(payload.size.toLong(), info.size)
        assertEquals(expectedChecksum, info.checksum)

        // 不允许覆盖时拒绝重复保存
        assertFailsWith<FileExistsException> {
            storage.save(
                FileWriteRequest(id = "doc-1", name = "hello report.txt", contentType = "text/plain", overwrite = false),
                ByteArrayFileSource(payload),
            )
        }

        // stat 元数据完整恢复
        val stated = assertNotNull(storage.stat("doc-1"))
        assertEquals("hello report.txt", stated.name)
        assertEquals(expectedChecksum, stated.checksum)
        assertEquals(1_700_000_000_000L, stated.createdAtMillis)

        // 完整读取与 Range 区间读取
        val full = assertNotNull(storage.open("doc-1")).useAndReadAll()
        assertContentEquals(payload, full)
        val sliced = assertNotNull(storage.open("doc-1", FileRange(6, 13))).useAndReadAll()
        assertEquals("kotandem", sliced.decodeToString())

        // Presigned URL 包含正确前缀与签名参数
        val dlUrl = storage.presignDownloadUrl("doc-1", expiresSeconds = 300)
        assertTrue(dlUrl.contains("/kotandem-assets/prod/files/doc-1?"))
        assertTrue(dlUrl.contains("X-Amz-Signature="))

        // 删除后返回 true，再次删除返回 false 且 stat 返回 null
        assertTrue(storage.delete("doc-1"))
        assertFalse(storage.delete("doc-1"))
        assertNull(storage.stat("doc-1"))
    }

    @Test
    fun supportsMultipartUploadAndAbortsOnChecksumMismatch() = runTest {
        val backend = FakeS3Server()
        val storage = S3FileStorage(
            config = S3StorageConfig(
                endpoint = "https://r2.example.com",
                region = "auto",
                bucket = "media-bucket",
                credentials = testCredentials,
                multipartThresholdBytes = 100L,
                multipartPartBytes = 64,
            ),
            transport = backend,
            clock = { 1_700_000_000_000L },
        )

        val large = ByteArray(180) { (it % 97).toByte() }
        val saved = storage.save(
            FileWriteRequest(
                id = "video-thumb",
                name = "bundle.zip",
                contentType = "application/zip",
                expectedSize = large.size.toLong(),
                expectedChecksum = FileChecksum.fnv1a64(large),
            ),
            ByteArrayFileSource(large),
        )
        assertEquals(180L, saved.size)
        assertEquals(1, backend.completedMultiparts)
        assertContentEquals(large, assertNotNull(storage.open("video-thumb")).useAndReadAll())

        // 校验和不匹配时应自动中止 multipart 上传，不提交坏对象
        val wrongChecksum = FileChecksum(FileChecksum.FNV1A64, "0000000000000000")
        assertFailsWith<FileChecksumMismatchException> {
            storage.save(
                FileWriteRequest(
                    id = "corrupt-upload",
                    name = "bundle.zip",
                    contentType = "application/zip",
                    expectedSize = large.size.toLong(),
                    expectedChecksum = wrongChecksum,
                ),
                ByteArrayFileSource(large),
            )
        }
        assertEquals(1, backend.abortedMultiparts)
        assertNull(storage.stat("corrupt-upload"))
    }

    private suspend fun FileSource.useAndReadAll(): ByteArray {
        val out = mutableListOf<Byte>()
        var offset = 0L
        try {
            while (true) {
                val chunk = read(offset, 64) ?: break
                if (chunk.isEmpty()) break
                for (b in chunk) out.add(b)
                offset += chunk.size
            }
        } finally {
            close()
        }
        return out.toByteArray()
    }
}

/** 轻量内存 S3 兼容服务端模拟，支持单 PUT、Multipart、Range、HEAD 与 DELETE。 */
private class FakeS3Server : S3HttpTransport {
    /**
     * Project Name: KoTandem
     * Class Name: StoredObject
     * Description: 保存模拟 S3 对象字节内容及响应元数据头。
     */
    private data class StoredObject(val bytes: ByteArray, val headers: Map<String, String>)

    private val objects = mutableMapOf<String, StoredObject>()
    private val activeUploads = mutableMapOf<String, MutableMap<Int, ByteArray>>()
    private val uploadMeta = mutableMapOf<String, Map<String, String>>()
    private var uploadSeq = 0
    var completedMultiparts = 0
    var abortedMultiparts = 0

    override suspend fun execute(request: S3HttpRequest): S3HttpResponse {
        val pathAndQuery = request.url.substringAfter("://").substringAfter('/')
        val key = pathAndQuery.substringBefore('?')
        val query = pathAndQuery.substringAfter('?', "")
        val params = if (query.isEmpty()) {
            emptyMap()
        } else {
            query.split('&').associate { part ->
                val idx = part.indexOf('=')
                if (idx < 0) part to "" else part.substring(0, idx) to part.substring(idx + 1)
            }
        }

        if (request.method == "POST" && "uploads" in params) {
            val id = "up-${++uploadSeq}"
            activeUploads[id] = linkedMapOf()
            uploadMeta[id] = request.headers.filterKeys {
                it.equals("Content-Type", ignoreCase = true) || it.startsWith("x-amz-meta-", ignoreCase = true)
            }
            return S3HttpResponse(200, emptyMap(), "<InitiateMultipartUploadResult><UploadId>$id</UploadId></InitiateMultipartUploadResult>".encodeToByteArray())
        }
        if (request.method == "PUT" && "uploadId" in params) {
            val uploadId = params.getValue("uploadId")
            val partNum = params.getValue("partNumber").toInt()
            activeUploads.getValue(uploadId)[partNum] = request.body ?: ByteArray(0)
            return S3HttpResponse(200, mapOf("ETag" to "\"etag-$partNum\""))
        }
        if (request.method == "POST" && "uploadId" in params) {
            val uploadId = params.getValue("uploadId")
            val parts = activeUploads.remove(uploadId) ?: return S3HttpResponse(404, emptyMap())
            val meta = uploadMeta.remove(uploadId).orEmpty()
            val merged = parts.entries.sortedBy { it.key }.flatMap { it.value.asList() }.toByteArray()
            objects[key] = StoredObject(merged, meta + ("Content-Length" to merged.size.toString()))
            completedMultiparts++
            return S3HttpResponse(200, emptyMap(), "<CompleteMultipartUploadResult/>".encodeToByteArray())
        }
        if (request.method == "DELETE" && "uploadId" in params) {
            val uploadId = params.getValue("uploadId")
            activeUploads.remove(uploadId)
            uploadMeta.remove(uploadId)
            abortedMultiparts++
            return S3HttpResponse(204, emptyMap())
        }

        return when (request.method) {
            "PUT" -> {
                val body = request.body ?: ByteArray(0)
                val meta = request.headers.filterKeys {
                    it.equals("Content-Type", ignoreCase = true) || it.startsWith("x-amz-meta-", ignoreCase = true)
                }
                objects[key] = StoredObject(body, meta + ("Content-Length" to body.size.toString()))
                S3HttpResponse(200, mapOf("ETag" to "\"single\""))
            }
            "HEAD" -> {
                val obj = objects[key] ?: return S3HttpResponse(404, emptyMap())
                S3HttpResponse(200, obj.headers)
            }
            "GET" -> {
                val obj = objects[key] ?: return S3HttpResponse(404, emptyMap())
                val rangeHeader = request.headers.entries.firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    val (s, e) = rangeHeader.removePrefix("bytes=").split('-').map { it.toInt() }
                    if (s < 0 || e >= obj.bytes.size || s > e) return S3HttpResponse(416, emptyMap())
                    val slice = obj.bytes.copyOfRange(s, e + 1)
                    S3HttpResponse(206, obj.headers + ("Content-Length" to slice.size.toString()), slice)
                } else {
                    S3HttpResponse(200, obj.headers, obj.bytes)
                }
            }
            "DELETE" -> {
                if (objects.remove(key) != null) S3HttpResponse(204, emptyMap()) else S3HttpResponse(404, emptyMap())
            }
            else -> S3HttpResponse(405, emptyMap())
        }
    }
}
