package io.kotandem.client.transport

import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.ErrorBody
import io.kotandem.contract.error.KoTandemException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Deadline
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.RequestIds
import io.kotandem.core.context.requestContextOrNull
import io.kotandem.core.context.tenantContextOrNull
import io.kotandem.core.context.withRequestContext
import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileContentTypes
import io.kotandem.file.model.FileInfo
import io.kotandem.file.model.FileLimits
import io.kotandem.file.model.FileNames
import io.kotandem.file.model.FileRange
import io.kotandem.file.store.FileSource
import io.kotandem.file.transfer.HttpRanges
import io.kotandem.file.transfer.ResumeState
import io.kotandem.file.transfer.TransferDirection
import io.kotandem.file.transfer.TransferProgress
import io.kotandem.file.transfer.TransferProgressListener
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.rpc.protocol.Traceparent
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ChannelWriterContent
import io.ktor.http.contentType
import io.ktor.http.contentLength
import io.ktor.http.encodeURLPathPart
import io.ktor.http.encodeURLQueryComponent
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.milliseconds

private const val FILE_CHECKSUM_HEADER = "X-File-Checksum"
private const val UPLOAD_PROGRESS_PROCEDURE = "files.upload"
private const val DOWNLOAD_PROGRESS_PROCEDURE = "files.download"
private val CONTENT_RANGE_PATTERN = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")

/**
 * Project Name: KoTandem
 * Class Name: FileTransferClient
 * Description: 通过 [KoTandemClient] 的地址、身份、期限与插件配置执行流式上传、下载和文件管理。
 *
 * 每个逻辑调用复用调用方的租户与追踪标识，生成请求编号并套用与 RPC 相同的真实时间期限看门狗。
 * 网络传输遵守 `KoTandemClient` 的 HTTPS／本机回环限制；403、404、409、413、415 等响应映射为稳定的
 * [RpcFailure]。使用会话时遇到 401 会刷新并最多重放一次，重放只发生在文件字节已交付下游之前。
 * 下载的流式字节不经过会缓冲响应的插件钩子：插件仍可增加请求头并观察状态，但不能改写下载正文。
 */
class FileTransferClient(private val client: KoTandemClient) {
    /**
     * 顺序流式上传一个文件并返回服务端元数据。
     *
     * [source] 由本方法在成功、失败或取消时关闭；`resume = false` 时通过单个 PUT 以分块写入发送，
     * 不使用请求体全量缓冲。`resume = true` 时要求 `source.size` 已知，先创建或复用同标识的续传会话，
     * 再用 `Content-Range` 分块确认，网络中断或响应丢失后会探测已确认偏移并继续。`chunkSize` 不得
     * 超过单块 1 MiB。`onProgress` 按递增的已发送或已确认字节数回调，重放不会让进度回退。
     */
    suspend fun uploadFile(
        id: String,
        name: String,
        contentType: String,
        source: FileSource,
        overwrite: Boolean = false,
        resume: Boolean = false,
        chunkSize: Int = FileLimits.DEFAULT_CHUNK_SIZE_BYTES,
        checksum: FileChecksum? = null,
        onProgress: TransferProgressListener? = null,
    ): FileInfo {
        try {
            val normalizedType = FileContentTypes.normalize(contentType)
                ?: throw IllegalArgumentException("Invalid content type")
            FileNames.requireId(id)
            FileNames.requireName(name)
            require(chunkSize in 1..FileLimits.MAX_CHUNK_SIZE_BYTES) { "Invalid upload chunk size" }
            require(checksum == null || checksum.algorithm == FileChecksum.FNV1A64) {
                "Unsupported checksum algorithm"
            }
            if (resume) require(source.size != null) { "Resumable upload requires a known source size" }
            var lastReported = -1L
            val report: (Long, Long?) -> Unit = { transferred, total ->
                if (transferred > lastReported) {
                    lastReported = transferred
                    onProgress?.onProgress(TransferProgress(TransferDirection.Upload, transferred, total))
                }
            }
            return runOperation(UPLOAD_PROGRESS_PROCEDURE) { context ->
                withAuthRetry { credential, attempt ->
                    if (resume) {
                        uploadResumable(
                            context, credential, attempt, id, name, normalizedType, source, overwrite,
                            chunkSize, checksum, report,
                        )
                    } else {
                        uploadDirect(
                            context, credential, attempt, id, name, normalizedType, source, overwrite,
                            checksum, report,
                        )
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { source.close() }
        }
    }

    /** 读取公开文件元数据；不存在映射为 `NOT_FOUND`。 */
    suspend fun fileInfo(id: String): FileInfo {
        FileNames.requireId(id)
        return runOperation("files.info") { context ->
            withAuthRetry { credential, attempt -> fetchFileInfo(context, credential, attempt, id) }
        }
    }

    /** 删除文件并返回删除前的元数据；不存在映射为 `NOT_FOUND`。 */
    suspend fun deleteFile(id: String): FileInfo {
        FileNames.requireId(id)
        return runOperation("files.delete") { context ->
            withAuthRetry { credential, attempt ->
                val response = sendBuffered(
                    context, "files.delete", attempt, credential, fileUrl(id),
                ) { method = HttpMethod.Delete }
                if (response.status != HttpStatusCode.OK.value) throw fileFailure(response.status, response.body)
                decodeFileInfo(response.body)
            }
        }
    }

    /**
     * 下载文件流并交给 [sink] 按块处理，返回读取到的文件元数据。
     *
     * [range] 以闭区间请求单段内容，服务端返回 206 并校验 `Content-Range`；[resumeFrom] 从已接收的
     * 字节偏移继续（与 [range] 互斥），使用 `Range` 与 `If-Range` 校验。两者都会先读取一次元数据，
     * 所以不会在文件版本变化后拼接出混合内容：服务端返回 200 而不是 206 时以 `FILE_TRANSFER` 失败。
     * 进度按本次响应区间计数，`totalBytes` 为该区间的字节数。取消或异常会关闭响应通道，已交付给
     * [sink] 的字节不会撤回；调用方可用已接收字节数作为下一次的 `resumeFrom`。
     */
    suspend fun downloadFile(
        id: String,
        range: FileRange? = null,
        resumeFrom: Long = 0,
        onProgress: TransferProgressListener? = null,
        sink: suspend (ByteArray) -> Unit,
    ): FileInfo {
        FileNames.requireId(id)
        require(resumeFrom >= 0) { "Invalid resume offset" }
        require(range == null || resumeFrom == 0L) { "Range and resume offset are mutually exclusive" }
        var lastReported = -1L
        val report: (Long, Long?) -> Unit = { transferred, total ->
            if (transferred > lastReported) {
                lastReported = transferred
                onProgress?.onProgress(TransferProgress(TransferDirection.Download, transferred, total))
            }
        }
        return runOperation(DOWNLOAD_PROGRESS_PROCEDURE) { context ->
            withAuthRetry { credential, attempt ->
                val info = fetchFileInfo(context, credential, attempt, id)
                if (resumeFrom > info.size) throw RpcFailure(RpcError.INVALID_REQUEST)
                if (range != null && range.endInclusive >= info.size) throw RpcFailure(RpcError.INVALID_REQUEST)
                if (range == null && resumeFrom == info.size) {
                    report(0L, 0L)
                    return@withAuthRetry info
                }
                val expectedLength = range?.length ?: (info.size - resumeFrom)
                val start = range?.start ?: resumeFrom
                val ranged = range != null || resumeFrom > 0
                report(0L, expectedLength)
                sendStreaming(context, DOWNLOAD_PROGRESS_PROCEDURE, attempt, credential, fileUrl(id), {
                    method = HttpMethod.Get
                    if (range != null) header(HttpHeaders.Range, HttpRanges.request(range))
                    else if (resumeFrom > 0) header(HttpHeaders.Range, "bytes=$resumeFrom-")
                    if (ranged) {
                        info.checksum?.let { header(HttpHeaders.IfRange, "\"${it.algorithm}-${it.value}\"") }
                    }
                }) { response ->
                    val status = response.status.value
                    val expectedStatus = if (ranged) HttpStatusCode.PartialContent.value else HttpStatusCode.OK.value
                    if (status != expectedStatus) {
                        if (ranged && status == HttpStatusCode.OK.value) {
                            throw ClientFailure(ClientError.FILE_TRANSFER)
                        }
                        throw fileFailure(status, response.readBufferedBody())
                    }
                    val contentLength = response.contentLength()
                    if (contentLength != null && contentLength != expectedLength) {
                        throw ClientFailure(ClientError.FILE_TRANSFER)
                    }
                    if (ranged) verifyContentRange(response, start, expectedLength, info.size)
                    val channel = response.bodyAsChannel()
                    val buffer = ByteArray(FileLimits.DEFAULT_CHUNK_SIZE_BYTES)
                    var received = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = channel.readAvailable(buffer, 0, buffer.size)
                        if (count == -1) break
                        if (count == 0) continue
                        if (received + count > expectedLength) throw ClientFailure(ClientError.FILE_TRANSFER)
                        sink(buffer.copyOf(count))
                        received += count
                        report(received, expectedLength)
                    }
                    channel.closedCause?.let { throw it }
                    if (received != expectedLength) throw ClientFailure(ClientError.FILE_TRANSFER)
                    info
                }
            }
        }
    }

    /** 冷流形式下载：每次收集独立发起请求并把块交给下游背压，不保留上一次收集的响应。 */
    fun downloadFileFlow(
        id: String,
        range: FileRange? = null,
        resumeFrom: Long = 0,
        onProgress: TransferProgressListener? = null,
    ): Flow<ByteArray> = channelFlow {
        downloadFile(id, range, resumeFrom, onProgress) { bytes -> send(bytes) }
    }

    /** 探测同一文件标识的可续传上传状态；不存在会话返回 null。 */
    suspend fun uploadStatus(id: String): ResumeState? {
        FileNames.requireId(id)
        return runOperation(UPLOAD_PROGRESS_PROCEDURE) { context ->
            withAuthRetry { credential, attempt ->
                val response = sendBuffered(
                    context, UPLOAD_PROGRESS_PROCEDURE, attempt, credential, uploadUrl(id),
                ) { method = HttpMethod.Get }
                when (response.status) {
                    HttpStatusCode.OK.value -> decodeResumeState(response.body)
                    HttpStatusCode.NotFound.value -> null
                    else -> throw fileFailure(response.status, response.body)
                }
            }
        }
    }

    /** 删除当前身份的可续传上传会话并释放其内存；不存在返回 false。 */
    suspend fun cancelUpload(id: String): Boolean {
        FileNames.requireId(id)
        return runOperation(UPLOAD_PROGRESS_PROCEDURE) { context ->
            withAuthRetry { credential, attempt ->
                val response = sendBuffered(
                    context, UPLOAD_PROGRESS_PROCEDURE, attempt, credential, uploadUrl(id),
                ) { method = HttpMethod.Delete }
                when (response.status) {
                    HttpStatusCode.NoContent.value, HttpStatusCode.NotFound.value -> response.status == 204
                    else -> throw fileFailure(response.status, response.body)
                }
            }
        }
    }

    private suspend fun uploadDirect(
        context: RequestContext,
        credential: String?,
        attempt: Int,
        id: String,
        name: String,
        contentType: String,
        source: FileSource,
        overwrite: Boolean,
        checksum: FileChecksum?,
        report: (Long, Long?) -> Unit,
    ): FileInfo {
        val total = source.size
        report(0L, total)
        val url = fileUrl(id) + "?name=" + name.encodeURLQueryComponent() + "&overwrite=" + overwrite
        val response = sendBuffered(context, UPLOAD_PROGRESS_PROCEDURE, attempt, credential, url) {
            method = HttpMethod.Put
            checksum?.let { header(FILE_CHECKSUM_HEADER, "${it.algorithm}:${it.value}") }
            setBody(
                ChannelWriterContent(
                    body = {
                        var sent = 0L
                        pumpSource(source) { chunk ->
                            writeFully(chunk)
                            sent += chunk.size
                            report(sent, total)
                        }
                    },
                    contentType = ContentType.parse(contentType),
                    contentLength = total,
                ),
            )
        }
        if (response.status != HttpStatusCode.OK.value) throw fileFailure(response.status, response.body)
        return decodeFileInfo(response.body)
    }

    private suspend fun uploadResumable(
        context: RequestContext,
        credential: String?,
        attempt: Int,
        id: String,
        name: String,
        contentType: String,
        source: FileSource,
        overwrite: Boolean,
        chunkSize: Int,
        checksum: FileChecksum?,
        report: (Long, Long?) -> Unit,
    ): FileInfo {
        val totalSize = source.size ?: throw IllegalArgumentException("Resumable upload requires a known source size")
        var state = initUpload(context, credential, attempt, id, name, contentType, totalSize, overwrite, checksum)
        if (state.totalSize != null && state.totalSize != totalSize) throw ClientFailure(ClientError.FILE_TRANSFER)
        report(state.uploadedBytes, totalSize)
        var failures = 0
        while (state.uploadedBytes < totalSize) {
            currentCoroutineContext().ensureActive()
            val offset = state.uploadedBytes
            if (offset < 0 || offset > totalSize) throw ClientFailure(ClientError.FILE_TRANSFER)
            val length = minOf(chunkSize.toLong(), totalSize - offset).toInt()
            val chunk = readExact(source, offset, length)
            try {
                state = sendChunk(context, credential, attempt, id, offset, chunk, totalSize)
                failures = 0
                report(state.uploadedBytes, totalSize)
            } catch (failure: KoTandemException) {
                val recoverable = failure.isTransient() ||
                    (failure is RpcFailure && failure.error == RpcError.CONFLICT)
                if (!recoverable || failures >= client.fileMaxAttempts - 1) throw failure
                failures++
                val probe = sendBuffered(
                    context, UPLOAD_PROGRESS_PROCEDURE, attempt, credential, uploadUrl(id),
                ) { method = HttpMethod.Get }
                state = when (probe.status) {
                    HttpStatusCode.OK.value -> decodeResumeState(probe.body)
                    HttpStatusCode.NotFound.value -> initUpload(
                        context, credential, attempt, id, name, contentType, totalSize, overwrite, checksum,
                    )
                    else -> throw fileFailure(probe.status, probe.body)
                }
                report(state.uploadedBytes, totalSize)
            }
        }
        val info = completeUpload(context, credential, attempt, id)
        report(totalSize, totalSize)
        return info
    }

    private suspend fun initUpload(
        context: RequestContext,
        credential: String?,
        attempt: Int,
        id: String,
        name: String,
        contentType: String,
        totalSize: Long,
        overwrite: Boolean,
        checksum: FileChecksum?,
    ): ResumeState {
        val payload = buildJsonObject {
            put("name", name)
            put("contentType", contentType)
            put("totalSize", totalSize)
            put("overwrite", overwrite)
            if (checksum != null) {
                put("checksum", buildJsonObject {
                    put("algorithm", checksum.algorithm)
                    put("value", checksum.value)
                })
            }
        }.toString()
        val response = sendBuffered(context, UPLOAD_PROGRESS_PROCEDURE, attempt, credential, uploadUrl(id)) {
            method = HttpMethod.Post
            contentType(ContentType.Application.Json)
            setBody(payload)
        }
        if (response.status != HttpStatusCode.OK.value) throw fileFailure(response.status, response.body)
        return decodeResumeState(response.body)
    }

    private suspend fun sendChunk(
        context: RequestContext,
        credential: String?,
        attempt: Int,
        id: String,
        offset: Long,
        chunk: ByteArray,
        totalSize: Long,
    ): ResumeState {
        val response = sendBuffered(context, UPLOAD_PROGRESS_PROCEDURE, attempt, credential, uploadUrl(id)) {
            method = HttpMethod.Patch
            header(HttpHeaders.ContentRange, "bytes $offset-${offset + chunk.size - 1}/$totalSize")
            contentType(ContentType.Application.OctetStream)
            setBody(chunk)
        }
        if (response.status != HttpStatusCode.OK.value) throw fileFailure(response.status, response.body)
        return decodeResumeState(response.body)
    }

    private suspend fun completeUpload(
        context: RequestContext,
        credential: String?,
        attempt: Int,
        id: String,
    ): FileInfo {
        val response = sendBuffered(
            context, UPLOAD_PROGRESS_PROCEDURE, attempt, credential, uploadUrl(id) + "/complete",
        ) { method = HttpMethod.Post }
        if (response.status != HttpStatusCode.OK.value) throw fileFailure(response.status, response.body)
        return decodeFileInfo(response.body)
    }

    private suspend fun fetchFileInfo(
        context: RequestContext,
        credential: String?,
        attempt: Int,
        id: String,
    ): FileInfo {
        val response = sendBuffered(context, "files.info", attempt, credential, fileUrl(id) + "/info") {
            method = HttpMethod.Get
        }
        if (response.status != HttpStatusCode.OK.value) throw fileFailure(response.status, response.body)
        return decodeFileInfo(response.body)
    }

    private suspend fun <T> withAuthRetry(
        block: suspend (credential: String?, attempt: Int) -> T,
    ): T {
        var credential = client.fileCredential()
        var attempt = 1
        while (true) {
            try {
                return block(credential, attempt)
            } catch (failure: RpcFailure) {
                val session = client.fileSession
                if (failure.error == RpcError.UNAUTHENTICATED && session != null && attempt == 1) {
                    credential = session.accessToken(credential)
                    attempt = 2
                    continue
                }
                throw failure
            }
        }
    }

    private suspend fun <T> runOperation(procedure: String, block: suspend (RequestContext) -> T): T {
        val parent = requestContextOrNull()
        val tenantId = tenantContextOrNull()?.tenantId?.value
        val timeout = client.fileRequestTimeoutMillis.milliseconds
        val deadline = parent?.deadline?.cappedBy(timeout) ?: Deadline.after(timeout)
        val context = RequestContext(
            requestId = RequestIds.next(),
            traceId = parent?.traceId ?: RequestIds.nextTrace(),
            procedure = procedure,
            deadline = deadline,
            tenantId = tenantId,
        )
        return try {
            client.enforceDeadline(deadline) {
                withRequestContext(context) { block(context) }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            throw failure.asClientFailure()
        }
    }

    private suspend fun sendBuffered(
        context: RequestContext,
        procedure: String,
        attempt: Int,
        credential: String?,
        url: String,
        configure: HttpRequestBuilder.() -> Unit,
    ): ClientResponse {
        val request = ClientRequest(context, procedure, attempt)
        var next: suspend () -> ClientResponse = {
            try {
                client.fileHttpClient.prepareRequest(url) {
                    configure()
                    applyCommonHeaders(this, context, credential, request.extraHeaders)
                }.execute { response ->
                    ClientResponse(response.status.value, response.readBufferedBody())
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                throw failure.asClientFailure()
            }
        }
        for (plugin in client.filePlugins.asReversed()) {
            val inner = next
            next = { plugin.intercept(request, inner) }
        }
        return next()
    }

    private suspend fun <T> sendStreaming(
        context: RequestContext,
        procedure: String,
        attempt: Int,
        credential: String?,
        url: String,
        configure: HttpRequestBuilder.() -> Unit,
        handle: suspend (HttpResponse) -> T,
    ): T {
        val request = ClientRequest(context, procedure, attempt)
        var sent: HttpResponse? = null
        var next: suspend () -> ClientResponse = {
            val response = try {
                client.fileHttpClient.request(url) {
                    configure()
                    applyCommonHeaders(this, context, credential, request.extraHeaders)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                throw failure.asClientFailure()
            }
            sent = response
            ClientResponse(response.status.value, "")
        }
        for (plugin in client.filePlugins.asReversed()) {
            val inner = next
            next = { plugin.intercept(request, inner) }
        }
        val pluginResponse = next()
        val response = sent ?: throw fileFailure(pluginResponse.status, pluginResponse.body)
        if (pluginResponse.status != response.status.value) {
            response.bodyAsChannel().cancel()
            if (pluginResponse.status !in 200..299) {
                throw fileFailure(pluginResponse.status, pluginResponse.body)
            }
            throw ClientFailure(ClientError.FILE_TRANSFER)
        }
        try {
            return handle(response)
        } finally {
            response.bodyAsChannel().cancel()
        }
    }

    private fun applyCommonHeaders(
        builder: HttpRequestBuilder,
        context: RequestContext,
        credential: String?,
        extraHeaders: Map<String, String>,
    ) {
        if (credential != null) builder.bearerAuth(credential)
        builder.header(RpcHeaders.REQUEST_ID, context.requestId)
        builder.header(RpcHeaders.TRACE_ID, context.traceId)
        Traceparent.fromTraceId(context.traceId)?.let { builder.header(RpcHeaders.TRACEPARENT, it.format()) }
        context.tenantId?.let { builder.header(RpcHeaders.TENANT_ID, it) }
        val remaining = context.deadline?.remainingMillis() ?: client.fileRequestTimeoutMillis
        builder.header(RpcHeaders.TIMEOUT_MILLIS, minOf(remaining, 86_400_000L).toString())
        for ((name, value) in extraHeaders) builder.header(name, value)
        builder.timeout {
            requestTimeoutMillis = remaining
            client.fileConnectTimeoutMillis?.let { connectTimeoutMillis = it }
            client.fileSocketTimeoutMillis?.let { socketTimeoutMillis = it }
        }
    }

    private suspend fun HttpResponse.readBufferedBody(): String {
        val limit = client.fileMaxResponseBytes
        if ((contentLength() ?: 0L) > limit) throw ClientFailure(ClientError.RESPONSE_TOO_LARGE)
        val channel = bodyAsChannel()
        val bytes = channel.readBuffer(limit.toLong() + 1)
        if (bytes.size > limit) throw ClientFailure(ClientError.RESPONSE_TOO_LARGE)
        channel.closedCause?.let { throw it }
        return bytes.readByteArray().decodeToString(throwOnInvalidSequence = true)
    }

    private fun verifyContentRange(response: HttpResponse, start: Long, length: Long, total: Long) {
        val header = response.headers[HttpHeaders.ContentRange] ?: throw ClientFailure(ClientError.FILE_TRANSFER)
        val match = CONTENT_RANGE_PATTERN.matchEntire(header.trim())
            ?: throw ClientFailure(ClientError.FILE_TRANSFER)
        val parsedStart = match.groupValues[1].toLongOrNull() ?: throw ClientFailure(ClientError.FILE_TRANSFER)
        val parsedEnd = match.groupValues[2].toLongOrNull() ?: throw ClientFailure(ClientError.FILE_TRANSFER)
        val parsedTotal = match.groupValues[3].toLongOrNull() ?: throw ClientFailure(ClientError.FILE_TRANSFER)
        if (parsedStart != start || parsedEnd != start + length - 1 || parsedTotal != total) {
            throw ClientFailure(ClientError.FILE_TRANSFER)
        }
    }

    private suspend fun pumpSource(source: FileSource, onChunk: suspend (ByteArray) -> Unit) {
        val total = source.size
        var offset = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val remaining = total?.let { it - offset }
            if (remaining != null && remaining <= 0) break
            val limit = if (remaining != null) {
                minOf(FileLimits.DEFAULT_CHUNK_SIZE_BYTES.toLong(), remaining).toInt()
            } else {
                FileLimits.DEFAULT_CHUNK_SIZE_BYTES
            }
            val chunk = source.read(offset, limit) ?: break
            if (chunk.isEmpty() || chunk.size > limit) throw ClientFailure(ClientError.FILE_TRANSFER)
            onChunk(chunk)
            offset += chunk.size
        }
        if (total != null && offset != total) throw ClientFailure(ClientError.FILE_TRANSFER)
    }

    private suspend fun readExact(source: FileSource, offset: Long, length: Int): ByteArray {
        val result = ByteArray(length)
        var filled = 0
        while (filled < length) {
            currentCoroutineContext().ensureActive()
            val chunk = source.read(offset + filled, length - filled)
                ?: throw ClientFailure(ClientError.FILE_TRANSFER)
            if (chunk.isEmpty() || chunk.size > length - filled) {
                throw ClientFailure(ClientError.FILE_TRANSFER)
            }
            chunk.copyInto(result, filled)
            filled += chunk.size
        }
        return result
    }

    private fun fileUrl(id: String): String =
        client.fileBaseUrl + "/files/" + id.encodeURLPathPart()

    private fun uploadUrl(id: String): String = fileUrl(id) + "/upload"

    private fun decodeFileInfo(body: String): FileInfo = try {
        responseJson.decodeFromString(FileInfo.serializer(), body)
    } catch (_: SerializationException) {
        throw ClientFailure(ClientError.SERIALIZATION)
    } catch (_: IllegalArgumentException) {
        throw ClientFailure(ClientError.SERIALIZATION)
    }

    private fun decodeResumeState(body: String): ResumeState = try {
        responseJson.decodeFromString(ResumeState.serializer(), body)
    } catch (_: SerializationException) {
        throw ClientFailure(ClientError.SERIALIZATION)
    } catch (_: IllegalArgumentException) {
        throw ClientFailure(ClientError.SERIALIZATION)
    }

    private fun fileFailure(status: Int, body: String): KoTandemException {
        val decoded = try {
            responseJson.decodeFromString(ErrorBody.serializer(), body)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        if (decoded != null) {
            val mapped = serverFailure(decoded.code, status, decoded.fields)
            if (mapped !is RpcFailure || mapped.error != RpcError.UNKNOWN) return mapped
        }
        val error = RpcError.entries.firstOrNull { it.code == decoded?.code && it.status == status }
            ?: RpcError.entries.firstOrNull { it.status == status }
            ?: RpcError.entries.firstOrNull { it.code == decoded?.code }
            ?: RpcError.UNKNOWN
        val fields = if (error == RpcError.INVALID_REQUEST) decoded?.fields.orEmpty() else emptyList()
        return RpcFailure(error, fields)
    }
}
