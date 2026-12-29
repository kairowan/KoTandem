package io.kotandem.file.store

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileChecksumAccumulator
import io.kotandem.file.model.FileChecksumMismatchException
import io.kotandem.file.model.FileContentTypes
import io.kotandem.file.model.FileInfo
import io.kotandem.file.model.FileLimits
import io.kotandem.file.model.FileNames
import io.kotandem.file.model.FileRange
import io.kotandem.file.transfer.AwsCredentials
import io.kotandem.file.transfer.AwsSigV4
import io.kotandem.file.transfer.FilePolicy
import io.kotandem.file.transfer.FilePolicyException
import io.kotandem.file.transfer.FilePolicyReason
import io.kotandem.file.transfer.FilePolicyViolation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/** S3 / Cloudflare R2 / MinIO 兼容对象存储连接配置。 */
data class S3StorageConfig(
    /** 服务端点 URL，例如 `https://s3.us-east-1.amazonaws.com` 或 `http://127.0.0.1:9000`。 */
    val endpoint: String,
    /** 签名区域，AWS 如 `us-east-1`，Cloudflare R2 可用 `auto`。 */
    val region: String,
    /** 目标存储桶名。 */
    val bucket: String,
    /** 访问凭证（静态或临时 STS 令牌）。 */
    val credentials: AwsCredentials,
    /** 可选对象键前缀（如 `uploads/`），自动规范化。 */
    val keyPrefix: String = "",
    /** true 使用路径风格 `/bucket/key`（MinIO / R2 推荐），false 使用虚拟主机 `bucket.host/key`。 */
    val pathStyle: Boolean = true,
    /** 超过该阈值自动切换为 S3 Multipart 分片上传，默认 8 MiB。 */
    val multipartThresholdBytes: Long = 8L * 1024 * 1024,
    /** Multipart 单个分片大小，最小 5 MiB（测试环境允许传入更小正值以验证分片流程）。 */
    val multipartPartBytes: Int = 5 * 1024 * 1024,
    /** 上传文件类型、扩展名与大小准入策略。 */
    val policy: FilePolicy = FilePolicy(),
) {
    init {
        require(endpoint.startsWith("http://") || endpoint.startsWith("https://")) { "Invalid S3 endpoint URL" }
        require(region.isNotBlank() && region.none { it.isWhitespace() || it.isISOControl() }) { "Invalid S3 region" }
        require(bucket.matches(Regex("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]"))) { "Invalid S3 bucket name" }
        require(multipartThresholdBytes > 0L && multipartPartBytes > 0) { "Invalid S3 multipart thresholds" }
    }

    internal val scheme: String get() = endpoint.substringBefore("://")
    internal val endpointHost: String get() = endpoint.substringAfter("://").substringBefore('/').trimEnd('/')
    internal val normalizedPrefix: String get() = keyPrefix.trim('/')
}

/** [S3FileStorage] 发往底层 HTTP 传输层的标准请求。 */
data class S3HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: ByteArray? = null,
)

/** 底层 HTTP 传输层返回给 [S3FileStorage] 的标准响应。 */
data class S3HttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray = ByteArray(0),
) {
    /** 大小写无关查找首个匹配的响应头值。 */
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

/** 轻量 HTTP 传输端口，使 `kotandem-file` 保持零 HTTP 引擎依赖，由 `kotandem-client` 或测试替身提供实现。 */
fun interface S3HttpTransport {
    /** 执行一次已签名的 S3 HTTP 请求并返回状态、响应头和字节正文。 */
    suspend fun execute(request: S3HttpRequest): S3HttpResponse
}

/**
 * 纯原生（无 JVM SDK）S3 / Cloudflare R2 / MinIO 兼容 [FileStorage] 适配器。
 *
 * - 支持小文件单次 `PUT` 与大文件自动 Multipart 分片上传（失败或取消自动 `AbortMultipartUpload`，不残留半成品）；
 * - 支持 HTTP `Range` 字节区间读取、`HEAD` 元数据查询、FNV-1a 校验和验证与覆盖保护；
 * - 额外提供 [presignDownloadUrl] 与 [presignUploadUrl]，支持客户端直连对象存储。
 */
class S3FileStorage(
    private val config: S3StorageConfig,
    private val transport: S3HttpTransport,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : FileStorage {
    override suspend fun save(request: FileWriteRequest, source: FileSource): FileInfo {
        config.policy.checkMetadata(request.name, request.contentType)?.let { throw FilePolicyException(it) }
        request.expectedSize?.let { expected ->
            config.policy.checkSize(expected)?.let { throw FilePolicyException(it) }
        }
        if (!request.overwrite && stat(request.id) != null) {
            throw FileExistsException(request.id)
        }
        val createdAt = clock()
        val metadataHeaders = mapOf(
            "Content-Type" to request.contentType,
            META_NAME to AwsSigV4.uriEncode(request.name),
            META_CREATED_AT to createdAt.toString(),
        )

        val (totalSize, checksum) = if (shouldUseMultipart(request, source)) {
            uploadMultipart(request, source, metadataHeaders)
        } else {
            uploadSinglePut(request, source, metadataHeaders)
        }
        return FileInfo(
            id = request.id,
            name = request.name,
            contentType = request.contentType,
            size = totalSize,
            checksum = checksum,
            createdAtMillis = createdAt,
        )
    }

    override suspend fun open(id: String, range: FileRange?): FileSource? {
        FileNames.requireId(id)
        val extraHeaders = if (range != null) {
            mapOf("Range" to "bytes=${range.start}-${range.endInclusive}")
        } else {
            emptyMap()
        }
        val response = signedCall(method = "GET", id = id, headers = extraHeaders)
        return when (response.status) {
            404 -> null
            200, 206 -> {
                if (range != null && response.body.size.toLong() != range.length) {
                    throw FileStorageException("Unexpected S3 range response size")
                }
                ByteArrayFileSource.takeOwnership(response.body)
            }
            416 -> throw IllegalArgumentException("Requested file range exceeds stored object bounds")
            else -> throw FileStorageException("S3 get object failed with status ${response.status}")
        }
    }

    override suspend fun stat(id: String): FileInfo? {
        FileNames.requireId(id)
        val response = signedCall(method = "HEAD", id = id)
        if (response.status == 404) return null
        if (response.status !in 200..299) {
            throw FileStorageException("S3 head object failed with status ${response.status}")
        }
        val size = response.header("Content-Length")?.toLongOrNull()
            ?: throw FileStorageCorruptedException(id)
        val rawContentType = response.header("Content-Type") ?: "application/octet-stream"
        val contentType = FileContentTypes.normalize(rawContentType) ?: "application/octet-stream"
        val encodedName = response.header(META_NAME)
        val name = encodedName?.let(::uriDecode) ?: "$id.bin"
        val checksumHex = response.header(META_CHECKSUM)
        val checksum = checksumHex?.takeIf { it.isNotBlank() }?.let { FileChecksum(FileChecksum.FNV1A64, it) }
        val createdAt = response.header(META_CREATED_AT)?.toLongOrNull()
        return FileInfo(
            id = id,
            name = name,
            contentType = contentType,
            size = size,
            checksum = checksum,
            createdAtMillis = createdAt,
        )
    }

    override suspend fun delete(id: String): Boolean {
        FileNames.requireId(id)
        if (stat(id) == null) return false
        val response = signedCall(method = "DELETE", id = id)
        if (response.status == 404) return false
        if (response.status !in 200..299) {
            throw FileStorageException("S3 delete object failed with status ${response.status}")
        }
        return true
    }

    /** 签发指定文件标识的 S3/R2/MinIO 预签名下载 URL。 */
    fun presignDownloadUrl(id: String, expiresSeconds: Long = 900L): String {
        FileNames.requireId(id)
        val (host, uri) = resolveHostAndUri(id)
        return AwsSigV4.presignUrl(
            scheme = config.scheme,
            host = host,
            canonicalUri = uri,
            method = "GET",
            credentials = config.credentials,
            region = config.region,
            amzDate = AwsSigV4.formatAmzDate(clock()),
            expiresSeconds = expiresSeconds,
        )
    }

    /** 签发指定文件标识的 S3/R2/MinIO 预签名直传 PUT URL。 */
    fun presignUploadUrl(id: String, contentType: String, expiresSeconds: Long = 900L): String {
        FileNames.requireId(id)
        FileContentTypes.requireValid(contentType)
        val (host, uri) = resolveHostAndUri(id)
        return AwsSigV4.presignUrl(
            scheme = config.scheme,
            host = host,
            canonicalUri = uri,
            method = "PUT",
            credentials = config.credentials,
            region = config.region,
            amzDate = AwsSigV4.formatAmzDate(clock()),
            expiresSeconds = expiresSeconds,
            additionalHeaders = mapOf("Content-Type" to contentType),
        )
    }

    private fun shouldUseMultipart(request: FileWriteRequest, source: FileSource): Boolean {
        val knownSize = request.expectedSize ?: source.size
        return knownSize != null && knownSize > config.multipartThresholdBytes
    }

    private suspend fun uploadSinglePut(
        request: FileWriteRequest,
        source: FileSource,
        baseHeaders: Map<String, String>,
    ): Pair<Long, FileChecksum> {
        val chunks = mutableListOf<ByteArray>()
        val accumulator = FileChecksumAccumulator()
        var offset = 0L
        while (true) {
            val chunk = source.read(offset, FileLimits.DEFAULT_CHUNK_SIZE_BYTES) ?: break
            if (chunk.isEmpty()) break
            offset += chunk.size
            if (offset > config.policy.maxFileSizeBytes) {
                throw FilePolicyException(FilePolicyViolation(FilePolicyReason.FileTooLarge, config.policy.maxFileSizeBytes))
            }
            accumulator.update(chunk)
            chunks.add(chunk)
        }
        verifySizeAndChecksum(request, offset, accumulator.finish())
        val checksum = accumulator.finish()
        val combined = ByteArray(offset.toInt())
        var cursor = 0
        for (chunk in chunks) {
            chunk.copyInto(combined, cursor)
            cursor += chunk.size
        }
        val headers = baseHeaders + (META_CHECKSUM to checksum.value)
        val response = signedCall(method = "PUT", id = request.id, headers = headers, body = combined)
        if (response.status !in 200..299) {
            throw FileStorageException("S3 put object failed with status ${response.status}")
        }
        return offset to checksum
    }

    private suspend fun uploadMultipart(
        request: FileWriteRequest,
        source: FileSource,
        baseHeaders: Map<String, String>,
    ): Pair<Long, FileChecksum> {
        val initResponse = signedCall(
            method = "POST",
            id = request.id,
            queryParams = listOf("uploads" to ""),
            headers = baseHeaders,
            body = ByteArray(0),
        )
        if (initResponse.status !in 200..299) {
            throw FileStorageException("S3 initiate multipart failed with status ${initResponse.status}")
        }
        val uploadId = extractXmlTag(initResponse.body.decodeToString(), "UploadId")
            ?: throw FileStorageException("Missing UploadId in S3 multipart response")

        val uploadedParts = mutableListOf<Pair<Int, String>>()
        val accumulator = FileChecksumAccumulator()
        var totalSize = 0L
        var partNumber = 1
        try {
            val buffer = ByteArray(config.multipartPartBytes)
            var buffered = 0
            while (true) {
                val room = buffer.size - buffered
                val readLimit = minOf(room, FileLimits.DEFAULT_CHUNK_SIZE_BYTES)
                val chunk = source.read(totalSize, readLimit)
                if (chunk == null || chunk.isEmpty()) {
                    if (buffered > 0 || uploadedParts.isEmpty()) {
                        val partBytes = buffer.copyOf(buffered)
                        val etag = uploadPart(request.id, uploadId, partNumber, partBytes)
                        uploadedParts.add(partNumber to etag)
                    }
                    break
                }
                totalSize += chunk.size
                if (totalSize > config.policy.maxFileSizeBytes) {
                    throw FilePolicyException(FilePolicyViolation(FilePolicyReason.FileTooLarge, config.policy.maxFileSizeBytes))
                }
                accumulator.update(chunk)
                chunk.copyInto(buffer, buffered)
                buffered += chunk.size
                if (buffered == buffer.size) {
                    val etag = uploadPart(request.id, uploadId, partNumber, buffer.copyOf())
                    uploadedParts.add(partNumber to etag)
                    partNumber++
                    buffered = 0
                }
            }
            val checksum = accumulator.finish()
            verifySizeAndChecksum(request, totalSize, checksum)
            val completeXml = buildString {
                append("<CompleteMultipartUpload>")
                for ((num, etag) in uploadedParts) {
                    append("<Part><PartNumber>").append(num).append("</PartNumber><ETag>")
                        .append(etag).append("</ETag></Part>")
                }
                append("</CompleteMultipartUpload>")
            }.encodeToByteArray()
            val completeResponse = signedCall(
                method = "POST",
                id = request.id,
                queryParams = listOf("uploadId" to uploadId),
                headers = mapOf("Content-Type" to "application/xml"),
                body = completeXml,
            )
            if (completeResponse.status !in 200..299) {
                throw FileStorageException("S3 complete multipart failed with status ${completeResponse.status}")
            }
            return totalSize to checksum
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                runCatching {
                    signedCall(
                        method = "DELETE",
                        id = request.id,
                        queryParams = listOf("uploadId" to uploadId),
                    )
                }
            }
            throw error
        }
    }

    private suspend fun uploadPart(id: String, uploadId: String, partNumber: Int, bytes: ByteArray): String {
        val response = signedCall(
            method = "PUT",
            id = id,
            queryParams = listOf("partNumber" to partNumber.toString(), "uploadId" to uploadId),
            body = bytes,
        )
        if (response.status !in 200..299) {
            throw FileStorageException("S3 upload part $partNumber failed with status ${response.status}")
        }
        return response.header("ETag") ?: throw FileStorageException("Missing ETag in S3 upload part response")
    }

    private fun verifySizeAndChecksum(request: FileWriteRequest, actualSize: Long, actualChecksum: FileChecksum) {
        request.expectedSize?.let { expected ->
            if (actualSize != expected) throw FileSizeMismatchException(expected, actualSize)
        }
        request.expectedChecksum?.let { expected ->
            if (actualChecksum != expected) throw FileChecksumMismatchException(expected, actualChecksum)
        }
    }

    private suspend fun signedCall(
        method: String,
        id: String,
        queryParams: List<Pair<String, String>> = emptyList(),
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
    ): S3HttpResponse {
        val (host, uri) = resolveHostAndUri(id)
        val payloadBytes = body ?: ByteArray(0)
        val signed = AwsSigV4.signRequest(
            method = method,
            host = host,
            canonicalUri = uri,
            queryParams = queryParams,
            headers = headers,
            payloadHashHex = AwsSigV4.sha256Hex(payloadBytes),
            credentials = config.credentials,
            region = config.region,
            amzDate = AwsSigV4.formatAmzDate(clock()),
        )
        val queryString = if (queryParams.isEmpty()) {
            ""
        } else {
            "?" + queryParams.joinToString("&") { (k, v) ->
                if (v.isEmpty()) AwsSigV4.uriEncode(k) else "${AwsSigV4.uriEncode(k)}=${AwsSigV4.uriEncode(v)}"
            }
        }
        val encodedUri = uri.split('/').joinToString("/") { AwsSigV4.uriEncode(it) }
        val url = "${config.scheme}://$host$encodedUri$queryString"
        return transport.execute(
            S3HttpRequest(
                method = method,
                url = url,
                headers = signed.headers,
                body = body,
            )
        )
    }

    private fun resolveHostAndUri(id: String): Pair<String, String> {
        val objectKey = if (config.normalizedPrefix.isEmpty()) id else "${config.normalizedPrefix}/$id"
        return if (config.pathStyle) {
            config.endpointHost to "/${config.bucket}/$objectKey"
        } else {
            "${config.bucket}.${config.endpointHost}" to "/$objectKey"
        }
    }

    private fun extractXmlTag(xml: String, tag: String): String? {
        val open = "<$tag>"
        val close = "</$tag>"
        val start = xml.indexOf(open)
        if (start < 0) return null
        val end = xml.indexOf(close, start + open.length)
        if (end < 0) return null
        return xml.substring(start + open.length, end).trim()
    }

    private fun uriDecode(encoded: String): String {
        val out = mutableListOf<Byte>()
        var i = 0
        while (i < encoded.length) {
            if (encoded[i] == '%' && i + 2 < encoded.length) {
                val hi = encoded[i + 1].digitToIntOrNull(16)
                val lo = encoded[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    out.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
            }
            for (b in encoded[i].toString().encodeToByteArray()) out.add(b)
            i++
        }
        return out.toByteArray().decodeToString()
    }

    private companion object {
        const val META_NAME = "x-amz-meta-kotandem-name"
        const val META_CHECKSUM = "x-amz-meta-kotandem-checksum"
        const val META_CREATED_AT = "x-amz-meta-kotandem-created-at"
    }
}
