package io.kotandem.server.transport

import io.kotandem.file.model.FileChecksum
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/**
 * 单二进制安全静态资源托管配置（支持常规静态目录与 SPA 单页应用回退）。
 *
 * 自动隔离保留 API 前缀（`/rpc`、`/health`、`/ready`、`/metrics`、`/events`、`/sync`、`/files`、`/_dev`），
 * 通过规范路径校验严格阻断路径穿越与符号链接逃逸，并内置 `ETag` / `If-None-Match` 304 协商。
 */
data class StaticFilesConfig(
    /** 静态文件根目录路径（绝对或相对工作目录）。 */
    val rootDirectory: String,
    /** HTTP 挂载前缀，必须以 `/` 开头，例如 `"/"` 或 `"/assets"`。 */
    val mountPrefix: String = "/",
    /** 目录默认索引文件名。 */
    val indexFile: String = "index.html",
    /** 为 true 时，对不含扩展名且未命中真实文件的 GET/HEAD 路径回退返回 [indexFile]。 */
    val spaFallback: Boolean = false,
    /** 单文件允许读取的最大字节数，默认 16 MiB。 */
    val maxFileBytes: Long = 16L * 1024 * 1024,
    /** 普通静态资源的 `Cache-Control` 响应头。 */
    val cacheControl: String = "public, max-age=300",
    /** 索引页（含 SPA 回退）的 `Cache-Control` 响应头。 */
    val indexCacheControl: String = "no-cache",
    /** 可选 Okio 文件系统实现，默认使用当前平台本地文件系统。 */
    val fileSystem: FileSystem? = null,
) {
    init {
        require(rootDirectory.isNotBlank() && rootDirectory.none { it.isISOControl() }) {
            "Invalid static root directory"
        }
        require(mountPrefix.startsWith("/") && mountPrefix.none { it.isWhitespace() || it.isISOControl() }) {
            "Invalid static mount prefix"
        }
        require(indexFile.isNotBlank() && '/' !in indexFile && '\\' !in indexFile && ".." !in indexFile) {
            "Invalid static index file"
        }
        require(maxFileBytes > 0L) { "Invalid maxFileBytes" }
    }

    internal val normalizedPrefix: String
        get() = mountPrefix.trimEnd('/').ifEmpty { "/" }
}

/** 静态文件解析命中的只读结果，含内容类型、缓存头与稳定 ETag。 */
data class ResolvedStaticAsset(
    val bytes: ByteArray,
    val contentType: String,
    val etag: String,
    val cacheControl: String,
)

/**
 * 纯安全静态资源解析器：负责路径合法性检查、符号链接防逃逸校验、MIME 白名单、ETag 生成与 SPA 回退。
 */
class StaticFileResolver(private val config: StaticFilesConfig) {
    private val fs: FileSystem = config.fileSystem ?: localFileSystem()
    private val canonicalRoot: Path? = runCatching { fs.canonicalize(config.rootDirectory.toPath()) }.getOrNull()

    /**
     * 解析原始 HTTP 请求路径（不含查询串）。
     * 命中保留前缀、存在路径穿越特征、越界逃逸根目录或文件不存在时返回 null。
     */
    fun resolve(requestPath: String): ResolvedStaticAsset? {
        val root = canonicalRoot ?: return null
        if (!requestPath.startsWith("/") || isReservedPath(requestPath)) return null
        val relativePath = stripMountPrefix(requestPath) ?: return null
        val sanitized = sanitizeRelativePath(relativePath) ?: return null

        val directTarget = if (sanitized.isEmpty()) {
            root / config.indexFile
        } else {
            root / sanitized
        }
        val direct = readSafeRegularFile(root, directTarget, isIndex = sanitized.isEmpty() || sanitized == config.indexFile)
        if (direct != null) return direct

        // 目录访问尝试追加 indexFile
        if (sanitized.isNotEmpty()) {
            val dirIndex = readSafeRegularFile(root, directTarget / config.indexFile, isIndex = true)
            if (dirIndex != null) return dirIndex
        }

        // SPA 回退：仅针对无文件扩展名的路由路径回退到根目录 indexFile
        if (config.spaFallback && !hasFileExtension(sanitized)) {
            return readSafeRegularFile(root, root / config.indexFile, isIndex = true)
        }
        return null
    }

    private fun readSafeRegularFile(root: Path, candidate: Path, isIndex: Boolean): ResolvedStaticAsset? {
        val canonical = runCatching { fs.canonicalize(candidate) }.getOrNull() ?: return null
        if (!isInsideRoot(root, canonical)) return null
        val metadata = runCatching { fs.metadataOrNull(canonical) }.getOrNull() ?: return null
        if (!metadata.isRegularFile) return null
        val size = metadata.size ?: return null
        if (size < 0L || size > config.maxFileBytes) return null
        val bytes = runCatching {
            fs.read(canonical) { readByteArray() }
        }.getOrNull() ?: return null
        val checksum = FileChecksum.fnv1a64(bytes).value
        val etag = "\"${bytes.size}-$checksum\""
        val mime = mimeTypeFor(canonical.name)
        val cache = if (isIndex) config.indexCacheControl else config.cacheControl
        return ResolvedStaticAsset(bytes = bytes, contentType = mime, etag = etag, cacheControl = cache)
    }

    private fun stripMountPrefix(requestPath: String): String? {
        val prefix = config.normalizedPrefix
        if (prefix == "/") return requestPath.removePrefix("/")
        if (requestPath == prefix) return ""
        if (requestPath.startsWith("$prefix/")) return requestPath.removePrefix("$prefix/")
        return null
    }

    private fun sanitizeRelativePath(raw: String): String? {
        if (raw.isEmpty()) return ""
        if ('\u0000' in raw || '\\' in raw) return null
        val decoded = decodePercentPath(raw) ?: return null
        if ('\u0000' in decoded || '\\' in decoded) return null
        val segments = decoded.split('/').filter { it.isNotEmpty() }
        for (segment in segments) {
            if (segment == "." || segment == ".." || segment.any { it.isISOControl() }) return null
        }
        return segments.joinToString("/")
    }

    private fun decodePercentPath(raw: String): String? {
        val out = mutableListOf<Byte>()
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%') {
                if (i + 2 >= raw.length) return null
                val hi = raw[i + 1].digitToIntOrNull(16) ?: return null
                val lo = raw[i + 2].digitToIntOrNull(16) ?: return null
                out.add(((hi shl 4) or lo).toByte())
                i += 3
            } else {
                for (b in c.toString().encodeToByteArray()) out.add(b)
                i++
            }
        }
        return out.toByteArray().decodeToString()
    }

    private fun isInsideRoot(root: Path, target: Path): Boolean {
        val rootStr = root.toString().trimEnd('/')
        val targetStr = target.toString()
        return targetStr == rootStr || targetStr.startsWith("$rootStr/")
    }

    private fun hasFileExtension(sanitizedPath: String): Boolean {
        val lastSegment = sanitizedPath.substringAfterLast('/', sanitizedPath)
        val dot = lastSegment.lastIndexOf('.')
        return dot > 0 && dot < lastSegment.length - 1
    }

    private fun isReservedPath(path: String): Boolean =
        path == "/health" || path.startsWith("/health/") ||
            path == "/ready" || path == "/metrics" ||
            path == "/rpc" || path.startsWith("/rpc/") ||
            path == "/events" || path.startsWith("/events/") ||
            path == "/sync" || path.startsWith("/sync/") ||
            path == "/files" || path.startsWith("/files/") ||
            path == "/_dev" || path.startsWith("/_dev/")

    private fun mimeTypeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "js", "mjs" -> "text/javascript; charset=utf-8"
        "json" -> "application/json; charset=utf-8"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "ico" -> "image/x-icon"
        "woff2" -> "font/woff2"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        "txt" -> "text/plain; charset=utf-8"
        "wasm" -> "application/wasm"
        "xml" -> "application/xml; charset=utf-8"
        else -> "application/octet-stream"
    }
}

/** 在 Ktor 路由树末端挂载安全只读静态资源与可选 SPA 回退路由。 */
internal fun Route.staticFilesRoutes(config: StaticFilesConfig) {
    val resolver = StaticFileResolver(config)
    val basePattern = if (config.normalizedPrefix == "/") "/{...}" else "${config.normalizedPrefix}/{...}"
    route(basePattern) {
        handle {
            val method = call.request.local.method
            if (method != HttpMethod.Get && method != HttpMethod.Head) return@handle
            val requestPath = call.request.local.uri.substringBefore('?')
            val asset = resolver.resolve(requestPath) ?: return@handle
            call.response.headers.append("X-Content-Type-Options", "nosniff")
            call.response.headers.append(HttpHeaders.CacheControl, asset.cacheControl)
            call.response.headers.append(HttpHeaders.ETag, asset.etag)
            val ifNoneMatch = call.request.headers[HttpHeaders.IfNoneMatch]
            if (ifNoneMatch != null && matchesEtag(ifNoneMatch, asset.etag)) {
                call.respondText("", status = HttpStatusCode.NotModified)
                return@handle
            }
            val parsedType = ContentType.parse(asset.contentType)
            if (method == HttpMethod.Head) {
                call.response.headers.append(HttpHeaders.ContentLength, asset.bytes.size.toString())
                call.respondBytes(ByteArray(0), contentType = parsedType, status = HttpStatusCode.OK)
            } else {
                call.respondBytes(asset.bytes, contentType = parsedType, status = HttpStatusCode.OK)
            }
        }
    }
}

private fun matchesEtag(headerValue: String, currentEtag: String): Boolean {
    if (headerValue.trim() == "*") return true
    return headerValue.split(',').any { token ->
        val normalized = token.trim().removePrefix("W/").trim()
        normalized == currentEtag
    }
}
