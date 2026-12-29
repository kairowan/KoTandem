package io.kotandem.file.transfer

import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString

/** AWS S3 / Cloudflare R2 / MinIO 静态或临时访问凭证；不得写入日志。 */
data class AwsCredentials(
    val accessKeyId: String,
    val secretAccessKey: String,
    val sessionToken: String? = null,
) {
    init {
        require(accessKeyId.isNotBlank() && accessKeyId.none { it.isWhitespace() || it.isISOControl() }) {
            "Invalid AWS access key ID"
        }
        require(secretAccessKey.isNotBlank() && secretAccessKey.none { it.isISOControl() }) {
            "Invalid AWS secret access key"
        }
        require(sessionToken == null || (sessionToken.isNotBlank() && sessionToken.none { it.isISOControl() })) {
            "Invalid AWS session token"
        }
    }

    override fun toString(): String = "AwsCredentials(accessKeyId=***, hasSessionToken=${sessionToken != null})"
}

/** AWS SigV4 签名结果：包含需要附加到请求的头与最终签名摘要。 */
data class SignedRequestHeaders(
    val headers: Map<String, String>,
    val signature: String,
    val canonicalRequest: String,
)

/**
 * 纯 Kotlin（无 JVM SDK）AWS Signature Version 4 签名器，兼容 AWS S3、Cloudflare R2 与 MinIO。
 *
 * 使用 Okio 跨平台 SHA-256 与 HMAC-SHA256 实现，可在 JVM、Linux/macOS/iOS Native 与 JS 上输出逐字节一致签名。
 */
object AwsSigV4 {
    private const val ALGORITHM = "AWS4-HMAC-SHA256"
    private const val UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD"

    /** 返回 [bytes] 的小写十六进制 SHA-256 摘要。 */
    fun sha256Hex(bytes: ByteArray): String = bytes.toByteString().sha256().hex()

    /** 返回 UTF-8 文本 [text] 的小写十六进制 SHA-256 摘要。 */
    fun sha256Hex(text: String): String = text.encodeUtf8().sha256().hex()

    /**
     * 对 S3 兼容 HTTP 请求执行 SigV4 请求头签名。
     *
     * @param method 大写 HTTP 方法（如 `GET`、`PUT`、`HEAD`、`POST`、`DELETE`）。
     * @param host 主机与可选端口（作为 `Host` 参与签名）。
     * @param canonicalUri 以 `/` 开头的未编码或已规范路径段（本函数按 SigV4 规则逐段编码）。
     * @param queryParams 查询参数键值对列表。
     * @param headers 附加请求头（键名大小写不敏感，值前后空白将被裁剪）。
     * @param payloadHashHex 载荷的十六进制 SHA-256 摘要或 `UNSIGNED-PAYLOAD`。
     * @param credentials 访问凭证。
     * @param region 区域标识（如 `us-east-1`、`auto`）。
     * @param amzDate ISO-8601 基本 UTC 时间戳（`yyyyMMdd'T'HHmmss'Z'`）。
     * @param service 服务名，默认为 `s3`。
     */
    fun signRequest(
        method: String,
        host: String,
        canonicalUri: String,
        queryParams: List<Pair<String, String>> = emptyList(),
        headers: Map<String, String> = emptyMap(),
        payloadHashHex: String = sha256Hex(ByteArray(0)),
        credentials: AwsCredentials,
        region: String,
        amzDate: String,
        service: String = "s3",
    ): SignedRequestHeaders {
        require(amzDate.length == 16 && amzDate[8] == 'T' && amzDate[15] == 'Z') { "Invalid X-Amz-Date format" }
        val dateStamp = amzDate.substring(0, 8)
        val normalizedHeaders = linkedMapOf<String, String>()
        for ((k, v) in headers) {
            normalizedHeaders[k.trim().lowercase()] = v.trim().replace(Regex("\\s+"), " ")
        }
        normalizedHeaders["host"] = host.trim()
        normalizedHeaders["x-amz-date"] = amzDate
        normalizedHeaders["x-amz-content-sha256"] = payloadHashHex
        credentials.sessionToken?.let { normalizedHeaders["x-amz-security-token"] = it }

        val sortedKeys = normalizedHeaders.keys.sorted()
        val canonicalHeaders = buildString {
            for (key in sortedKeys) {
                append(key).append(':').append(normalizedHeaders[key]).append('\n')
            }
        }
        val signedHeaders = sortedKeys.joinToString(";")
        val encodedUri = encodeUriPath(canonicalUri)
        val canonicalQuery = encodeQuery(queryParams)
        val canonicalRequest = buildString {
            append(method.uppercase()).append('\n')
            append(encodedUri).append('\n')
            append(canonicalQuery).append('\n')
            append(canonicalHeaders).append('\n')
            append(signedHeaders).append('\n')
            append(payloadHashHex)
        }
        val scope = "$dateStamp/$region/$service/aws4_request"
        val stringToSign = buildString {
            append(ALGORITHM).append('\n')
            append(amzDate).append('\n')
            append(scope).append('\n')
            append(sha256Hex(canonicalRequest))
        }
        val signingKey = deriveSigningKey(credentials.secretAccessKey, dateStamp, region, service)
        val signature = hmacSha256(signingKey, stringToSign.encodeUtf8()).hex()
        val authorization = "$ALGORITHM Credential=${credentials.accessKeyId}/$scope, SignedHeaders=$signedHeaders, Signature=$signature"

        val outHeaders = linkedMapOf<String, String>()
        for ((k, v) in headers) {
            outHeaders[k] = v
        }
        outHeaders["Host"] = host.trim()
        outHeaders["X-Amz-Date"] = amzDate
        outHeaders["X-Amz-Content-Sha256"] = payloadHashHex
        credentials.sessionToken?.let { outHeaders["X-Amz-Security-Token"] = it }
        outHeaders["Authorization"] = authorization
        return SignedRequestHeaders(outHeaders, signature, canonicalRequest)
    }

    /**
     * 签发 S3 / R2 / MinIO 查询参数预签名直传/直下 URL（SigV4 Presigned URL）。
     *
     * @param scheme `http` 或 `https`。
     * @param expiresSeconds 有效期秒数，遵循 AWS SigV4 限制 `1..604800`（最长 7 天）。
     */
    fun presignUrl(
        scheme: String,
        host: String,
        canonicalUri: String,
        method: String,
        credentials: AwsCredentials,
        region: String,
        amzDate: String,
        expiresSeconds: Long,
        additionalHeaders: Map<String, String> = emptyMap(),
        additionalQuery: List<Pair<String, String>> = emptyList(),
        service: String = "s3",
    ): String {
        require(scheme == "http" || scheme == "https") { "Invalid URL scheme" }
        require(expiresSeconds in 1L..604_800L) { "Presigned URL expiry must be between 1 and 604800 seconds" }
        require(amzDate.length == 16 && amzDate[8] == 'T' && amzDate[15] == 'Z') { "Invalid X-Amz-Date format" }
        val dateStamp = amzDate.substring(0, 8)
        val scope = "$dateStamp/$region/$service/aws4_request"

        val normalizedHeaders = linkedMapOf<String, String>()
        for ((k, v) in additionalHeaders) {
            normalizedHeaders[k.trim().lowercase()] = v.trim().replace(Regex("\\s+"), " ")
        }
        normalizedHeaders["host"] = host.trim()
        val sortedHeaderKeys = normalizedHeaders.keys.sorted()
        val signedHeaders = sortedHeaderKeys.joinToString(";")
        val canonicalHeaders = buildString {
            for (key in sortedHeaderKeys) {
                append(key).append(':').append(normalizedHeaders[key]).append('\n')
            }
        }

        val query = mutableListOf<Pair<String, String>>()
        query.addAll(additionalQuery)
        query.add("X-Amz-Algorithm" to ALGORITHM)
        query.add("X-Amz-Credential" to "${credentials.accessKeyId}/$scope")
        query.add("X-Amz-Date" to amzDate)
        query.add("X-Amz-Expires" to expiresSeconds.toString())
        query.add("X-Amz-SignedHeaders" to signedHeaders)
        credentials.sessionToken?.let { query.add("X-Amz-Security-Token" to it) }

        val encodedUri = encodeUriPath(canonicalUri)
        val canonicalQuery = encodeQuery(query)
        val canonicalRequest = buildString {
            append(method.uppercase()).append('\n')
            append(encodedUri).append('\n')
            append(canonicalQuery).append('\n')
            append(canonicalHeaders).append('\n')
            append(signedHeaders).append('\n')
            append(UNSIGNED_PAYLOAD)
        }
        val stringToSign = buildString {
            append(ALGORITHM).append('\n')
            append(amzDate).append('\n')
            append(scope).append('\n')
            append(sha256Hex(canonicalRequest))
        }
        val signingKey = deriveSigningKey(credentials.secretAccessKey, dateStamp, region, service)
        val signature = hmacSha256(signingKey, stringToSign.encodeUtf8()).hex()
        return "$scheme://$host$encodedUri?$canonicalQuery&X-Amz-Signature=$signature"
    }

    /** 将 Unix 纪元毫秒格式化为 AWS SigV4 要求的 UTC 时间戳 `yyyyMMdd'T'HHmmss'Z'`。 */
    fun formatAmzDate(epochMillis: Long): String {
        val totalSeconds = floorDiv(epochMillis, 1000L)
        val days = floorDiv(totalSeconds, 86_400L)
        val secondsOfDay = (totalSeconds - days * 86_400L).toInt()
        val hour = secondsOfDay / 3600
        val minute = (secondsOfDay % 3600) / 60
        val second = secondsOfDay % 60
        // Howard Hinnant civil_from_days 算法（公历 UTC）
        val z = days + 719_468L
        val era = (if (z >= 0) z else z - 146_096L) / 146_097L
        val doe = (z - era * 146_097L).toInt()
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        var year = yoe + era * 400L
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val day = doy - (153 * mp + 2) / 5 + 1
        val month = mp + if (mp < 10) 3 else -9
        if (month <= 2) year += 1L
        return buildString(16) {
            append(year.toString().padStart(4, '0'))
            append(month.toString().padStart(2, '0'))
            append(day.toString().padStart(2, '0'))
            append('T')
            append(hour.toString().padStart(2, '0'))
            append(minute.toString().padStart(2, '0'))
            append(second.toString().padStart(2, '0'))
            append('Z')
        }
    }

    private fun floorDiv(a: Long, b: Long): Long {
        val q = a / b
        return if ((a xor b) < 0L && q * b != a) q - 1L else q
    }

    private fun deriveSigningKey(secretAccessKey: String, dateStamp: String, region: String, service: String): ByteString {
        val kDate = hmacSha256("AWS4$secretAccessKey".encodeUtf8(), dateStamp.encodeUtf8())
        val kRegion = hmacSha256(kDate, region.encodeUtf8())
        val kService = hmacSha256(kRegion, service.encodeUtf8())
        return hmacSha256(kService, "aws4_request".encodeUtf8())
    }

    private fun hmacSha256(key: ByteString, data: ByteString): ByteString = data.hmacSha256(key)

    private fun encodeUriPath(path: String): String {
        val normalized = if (path.startsWith("/")) path else "/$path"
        return normalized.split('/').joinToString("/") { segment -> uriEncode(segment) }
    }

    private fun encodeQuery(params: List<Pair<String, String>>): String =
        params.map { (k, v) -> uriEncode(k) to uriEncode(v) }
            .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
            .joinToString("&") { (k, v) -> "$k=$v" }

    internal fun uriEncode(input: String): String {
        val bytes = input.encodeToByteArray()
        val hex = "0123456789ABCDEF"
        return buildString(bytes.size) {
            for (byte in bytes) {
                val c = byte.toInt() and 0xFF
                val unreserved = (c in 'A'.code..'Z'.code) ||
                    (c in 'a'.code..'z'.code) ||
                    (c in '0'.code..'9'.code) ||
                    c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
                if (unreserved) {
                    append(c.toChar())
                } else {
                    append('%')
                    append(hex[c ushr 4])
                    append(hex[c and 0x0F])
                }
            }
        }
    }
}
