package io.kotandem.server.transport

import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.RequestIds
import io.kotandem.core.context.TenantId
import io.kotandem.core.context.currentRequestContext
import io.kotandem.core.context.withRequestContext
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileChecksumMismatchException
import io.kotandem.file.model.FileContentTypes
import io.kotandem.file.model.FileInfo
import io.kotandem.file.model.FileLimits
import io.kotandem.file.model.FileNames
import io.kotandem.file.model.FileRange
import io.kotandem.file.store.FileExistsException
import io.kotandem.file.store.FileSizeMismatchException
import io.kotandem.file.store.FileSource
import io.kotandem.file.store.FileStorage
import io.kotandem.file.store.FileStorageCorruptedException
import io.kotandem.file.store.FileStorageException
import io.kotandem.file.store.FileWriteRequest
import io.kotandem.file.transfer.FilePolicyException
import io.kotandem.file.transfer.FilePolicyReason
import io.kotandem.file.transfer.HttpRangeResolution
import io.kotandem.file.transfer.HttpRanges
import io.kotandem.file.transfer.ResumeState
import io.kotandem.file.transfer.UploadChunk
import io.kotandem.file.transfer.UploadChunkAssembler
import io.kotandem.file.transfer.UploadChunkRejection
import io.kotandem.file.transfer.UploadChunkResult
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.rpc.protocol.Traceparent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/** 文件端点的受控资源动作；应用据 [Principal] 和可选文件元数据决定是否允许。 */
enum class FileAction {
    Upload,
    Download,
    Info,
    Delete,
}

/** 明确声明文件为公开可读写时使用的访问策略；仅用于非敏感或已由外部强隔离的存储分区。 */
val PublicFileAccess: suspend (Principal, FileAction, String, FileInfo?) -> Boolean =
    { _, _, _, _ -> true }

/**
 * 可续传上传会话的内存约束：会话数、所有会话合计缓冲字节、分块上限和空闲过期时间。
 *
 * 默认最多 64 个会话、合计 64 MiB、单块最大 1 MiB、空闲 5 分钟。会话只在进程内保存，重启即丢失；
 * 超限或过期会在下一次会话操作时回收，不运行后台清理任务。
 */
class FileResumeLimits(
    val maxSessions: Int = 64,
    val maxBufferedBytes: Long = FileLimits.DEFAULT_MAX_FILE_SIZE_BYTES,
    val idleTimeout: Duration = 5.minutes,
    val maxChunkBytes: Int = FileLimits.MAX_CHUNK_SIZE_BYTES,
) {
    init {
        require(maxSessions > 0) { "Invalid upload session limit" }
        require(maxBufferedBytes in 1..Int.MAX_VALUE.toLong()) { "Invalid upload buffer limit" }
        require(idleTimeout.isPositive() && idleTimeout.isFinite()) { "Invalid upload idle timeout" }
        require(maxChunkBytes in 1..FileLimits.MAX_CHUNK_SIZE_BYTES) { "Invalid upload chunk size" }
    }
}

/** 单次文件路由调用共享的依赖；由 `kotandem` 在启用文件存储时构造。 */
internal class FileRouteEnv(
    val files: FileStorage,
    val sessions: FileUploadSessions,
    val fileResume: FileResumeLimits,
    val authenticate: suspend (String) -> Principal?,
    val fileAccess: suspend (Principal, FileAction, String, FileInfo?) -> Boolean,
    val admission: RequestAdmission,
    val requestTimeout: Duration,
    val accepting: () -> Boolean,
    val maxRequestBytes: Int,
    val compression: HttpCompression,
    val events: EventSink,
    val onCompleted: (Int, Long) -> Unit,
    val onTrace: (RpcTrace) -> Unit,
    val tenantAccess: suspend (Principal, TenantId) -> Boolean,
)

/** 同一主体与租户下可续传上传会话的稳定键；不同身份即使使用相同文件标识也互不可见。 */
internal data class UploadSessionKey(val tenantId: String?, val subject: String, val id: String)

/**
 * 一次已确认收完的续传上传快照；提交前从会话表移除，存储保存失败后客户端需重新初始化。
 */
internal class UploadCompletion(val request: FileWriteRequest, val bytes: ByteArray)

/** 初始化可续传上传的受控 JSON 请求体；字段在路由内再次校验后包装为 [FileWriteRequest]。 */
@Serializable
internal data class FileUploadInit(
    val name: String,
    val contentType: String,
    val totalSize: Long,
    val overwrite: Boolean = false,
    val checksum: FileChecksum? = null,
)

/**
 * 有界的可续传上传会话表：每个会话保存元数据和顺序分块，合计缓冲字节与数量都受限。
 *
 * 所有方法在互斥锁内检查空闲过期并回收额度；只在这个小表上持锁，不跨存储 I/O 或发送响应。完成时
 * 先移除会话再在锁外调用存储，因此存储失败不会留下悬挂会话。传入 [FileResumeStore] 时元数据和
 * 连续前缀会跨重启保存；恢复仍受当前会话数、总字节和空闲期限约束。会话字节保存在
 * [UploadChunkAssembler] 内，完成时组装会产生一份额外副本，内存峰值可能达到缓冲上限的两倍左右。
 */
internal class FileUploadSessions(
    private val limits: FileResumeLimits,
    private val store: FileResumeStore? = null,
) {
    private val mutex = Mutex()
    private val sessions = mutableMapOf<UploadSessionKey, UploadSession>()
    private var bufferedBytes = 0L

    /** 从持久化文件重建尚未过期的会话；只能在开始接收请求前调用一次。 */
    suspend fun restore() {
        val persistence = store ?: return
        val saved = persistence.load(limits.maxSessions, limits.maxBufferedBytes)
        mutex.withLock {
            if (sessions.isNotEmpty() || bufferedBytes != 0L) return@withLock
            val now = Clock.System.now().toEpochMilliseconds()
            for (entry in saved) {
                if (entry.key in sessions) continue
                val expired = now - entry.updatedAtMillis > limits.idleTimeout.inWholeMilliseconds
                if (expired) {
                    persistence.delete(entry.key)
                    continue
                }
                if (entry.totalSize > limits.maxBufferedBytes || entry.bytes.size > limits.maxBufferedBytes) continue
                if (sessions.size >= limits.maxSessions || bufferedBytes + entry.bytes.size > limits.maxBufferedBytes) continue
                val assembler = try {
                    UploadChunkAssembler(
                        maxSizeBytes = maxOf(1L, entry.totalSize),
                        expectedSize = entry.totalSize,
                        expectedChecksum = entry.checksum,
                    )
                } catch (_: IllegalArgumentException) {
                    continue
                }
                var offset = 0
                var valid = true
                while (offset < entry.bytes.size) {
                    val end = minOf(entry.bytes.size, offset + limits.maxChunkBytes)
                    val result = assembler.accept(UploadChunk(offset.toLong(), entry.bytes.copyOfRange(offset, end)))
                    if (result is UploadChunkResult.Rejected) {
                        valid = false
                        break
                    }
                    offset = end
                }
                if (!valid) continue
                if (assembler.isComplete) {
                    try {
                        assembler.assemble()
                    } catch (_: Exception) {
                        continue
                    }
                }
                sessions[entry.key] = UploadSession(
                    name = entry.name,
                    contentType = entry.contentType,
                    totalSize = entry.totalSize,
                    checksum = entry.checksum,
                    overwrite = entry.overwrite,
                    assembler = assembler,
                    chunkSize = minOf(entry.chunkSize, limits.maxChunkBytes),
                    updatedAtMillis = entry.updatedAtMillis,
                )
                bufferedBytes += assembler.receivedBytes
            }
        }
    }

    /** 会话是否仍存在，不消耗或修改已上传内容。 */
    suspend fun state(key: UploadSessionKey): ResumeState? = mutex.withLock {
        expireIdle()
        sessions[key]?.toState(key.id, limits)
    }

    /** 新建或复用相同元数据的会话；同键但元数据不同的请求按冲突拒绝。 */
    suspend fun create(key: UploadSessionKey, init: FileUploadInit): ResumeState = mutex.withLock {
        expireIdle()
        val current = sessions[key]
        if (current != null) {
            if (!current.matches(init)) throw RpcFailure(RpcError.CONFLICT)
            return@withLock current.toState(key.id, limits)
        }
        if (init.totalSize > limits.maxBufferedBytes) throw RpcFailure(RpcError.TOO_LARGE)
        if (sessions.size >= limits.maxSessions) throw RpcFailure(RpcError.OVERLOADED)
        val assembler = UploadChunkAssembler(
            maxSizeBytes = maxOf(1L, init.totalSize),
            expectedSize = init.totalSize,
            expectedChecksum = init.checksum,
        )
        val session = UploadSession(
            name = init.name,
            contentType = init.contentType,
            totalSize = init.totalSize,
            checksum = init.checksum,
            overwrite = init.overwrite,
            assembler = assembler,
            chunkSize = minOf(limits.maxChunkBytes, FileLimits.DEFAULT_CHUNK_SIZE_BYTES),
            updatedAtMillis = Clock.System.now().toEpochMilliseconds(),
        )
        store?.create(key, session.meta(key))
        sessions[key] = session
        session.toState(key.id, limits)
    }

    /** 接受一个必须紧接连续前缀的分块，返回最新续传元数据。 */
    suspend fun append(key: UploadSessionKey, offset: Long, bytes: ByteArray): ResumeState = mutex.withLock {
        expireIdle()
        val session = sessions[key] ?: throw RpcFailure(RpcError.NOT_FOUND)
        if (offset != session.assembler.contiguousBytes) throw RpcFailure(RpcError.CONFLICT)
        if (bytes.isEmpty()) throw RpcFailure(RpcError.INVALID_REQUEST)
        if (bytes.size > limits.maxChunkBytes) throw RpcFailure(RpcError.TOO_LARGE)
        if (bufferedBytes + bytes.size > limits.maxBufferedBytes) throw RpcFailure(RpcError.OVERLOADED)
        val result = session.assembler.accept(UploadChunk(offset, bytes))
        when (result) {
            is UploadChunkResult.Rejected -> throw when (result.reason) {
                UploadChunkRejection.ExceedsSizeLimit -> RpcFailure(RpcError.TOO_LARGE)
                UploadChunkRejection.OverlapConflict -> RpcFailure(RpcError.CONFLICT)
                UploadChunkRejection.ChecksumMismatch,
                UploadChunkRejection.UnsupportedChecksum,
                -> RpcFailure(RpcError.INVALID_REQUEST)
            }
            is UploadChunkResult.Accepted -> bufferedBytes += bytes.size
            is UploadChunkResult.Duplicate -> Unit
        }
        session.updatedAtMillis = Clock.System.now().toEpochMilliseconds()
        val accepted = result is UploadChunkResult.Accepted
        if (accepted) {
            try {
                store?.append(key, offset, bytes)
                store?.update(key, session.meta(key))
            } catch (error: Throwable) {
                sessions.remove(key)
                bufferedBytes -= session.assembler.receivedBytes
                try {
                    store?.delete(key)
                } catch (cleanup: Throwable) {
                    error.addSuppressed(cleanup)
                }
                throw error
            }
        }
        session.toState(key.id, limits)
    }

    /** 删除并释放一个会话；返回是否存在。 */
    suspend fun delete(key: UploadSessionKey): Boolean = mutex.withLock {
        expireIdle()
        val removed = sessions[key] ?: return@withLock false
        store?.delete(key)
        sessions.remove(key)
        bufferedBytes -= removed.assembler.receivedBytes
        true
    }

    /** 取出已收完的会话进行最终存储提交；缺少会话返回 null，未连续收完按冲突拒绝。 */
    suspend fun takeComplete(key: UploadSessionKey): UploadCompletion? = mutex.withLock {
        expireIdle()
        val session = sessions[key] ?: return@withLock null
        if (!session.assembler.isComplete) throw RpcFailure(RpcError.CONFLICT)
        val bytes = session.assembler.assemble()
        store?.delete(key)
        sessions.remove(key)
        bufferedBytes -= session.assembler.receivedBytes
        UploadCompletion(
            request = FileWriteRequest(
                id = key.id,
                name = session.name,
                contentType = session.contentType,
                expectedSize = session.totalSize,
                expectedChecksum = session.checksum,
                overwrite = session.overwrite,
            ),
            bytes = bytes,
        )
    }

    private suspend fun expireIdle() {
        val now = Clock.System.now().toEpochMilliseconds()
        val expired = sessions.filterValues {
            now - it.updatedAtMillis > limits.idleTimeout.inWholeMilliseconds
        }.keys.toList()
        for (key in expired) {
            store?.delete(key)
            val removed = sessions.remove(key) ?: continue
            bufferedBytes -= removed.assembler.receivedBytes
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: UploadSession
     * Description: 仅由持锁方法调用的上传会话记录，保存元数据与顺序分块组装器。
     */
    private class UploadSession(
        val name: String,
        val contentType: String,
        val totalSize: Long,
        val checksum: FileChecksum?,
        val overwrite: Boolean,
        val assembler: UploadChunkAssembler,
        val chunkSize: Int,
        var updatedAtMillis: Long,
    ) {
        fun meta(key: UploadSessionKey): StoredResumeMeta = StoredResumeMeta(
            tenantId = key.tenantId,
            subject = key.subject,
            id = key.id,
            name = name,
            contentType = contentType,
            totalSize = totalSize,
            checksum = checksum,
            overwrite = overwrite,
            chunkSize = chunkSize,
            updatedAtMillis = updatedAtMillis,
        )

        fun matches(init: FileUploadInit): Boolean =
            name == init.name && contentType == init.contentType && totalSize == init.totalSize &&
                checksum == init.checksum && overwrite == init.overwrite

        fun toState(id: String, limits: FileResumeLimits): ResumeState = ResumeState(
            uploadId = id,
            name = name,
            contentType = contentType,
            totalSize = totalSize,
            uploadedBytes = assembler.contiguousBytes,
            chunkSize = minOf(chunkSize, limits.maxChunkBytes),
            checksum = checksum,
            updatedAtMillis = updatedAtMillis,
        )
    }
}

/** 把收到的 Ktor 请求体通道适配为顺序读取的 [FileSource]，关闭时取消未读完的请求体。 */
internal class ChannelFileSource(
    private val channel: ByteReadChannel,
    override val size: Long?,
) : FileSource {
    private var position = 0L
    private var finished = false
    private var closed = false

    override suspend fun read(offset: Long, limit: Int): ByteArray? {
        require(offset >= 0) { "Invalid read offset" }
        require(limit in 1..FileLimits.MAX_CHUNK_SIZE_BYTES) { "Invalid read limit" }
        check(!closed) { "File source is closed" }
        check(offset == position) { "Channel file source only supports sequential reads" }
        currentCoroutineContext().ensureActive()
        val buffer = ByteArray(limit)
        var count = channel.readAvailable(buffer, 0, limit)
        while (count == 0) {
            currentCoroutineContext().ensureActive()
            count = channel.readAvailable(buffer, 0, limit)
        }
        if (count < 0) {
            finished = true
            return null
        }
        position += count
        return if (count == limit) buffer else buffer.copyOf(count)
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        if (!finished) channel.cancel()
    }
}

/** 拥有一个已分配字节数组的只读 [FileSource]，完成组装后直接交给存储避免再次复制。 */
internal class OwnedByteArrayFileSource(private val bytes: ByteArray) : FileSource {
    override val size: Long = bytes.size.toLong()

    override suspend fun read(offset: Long, limit: Int): ByteArray? {
        require(offset >= 0) { "Invalid read offset" }
        require(limit in 1..FileLimits.MAX_CHUNK_SIZE_BYTES) { "Invalid read limit" }
        currentCoroutineContext().ensureActive()
        if (offset >= size) return null
        val count = minOf(limit.toLong(), size - offset).toInt()
        val start = offset.toInt()
        return bytes.copyOfRange(start, start + count)
    }

    override suspend fun close() {}
}

/** 在已安装路由中注册全部 `/files` 端点；仅当 `kotandem` 提供文件存储时调用。 */
internal fun Route.fileRoutes(env: FileRouteEnv) {
    route("/files/{id}") {
        get { call.downloadFileRoute(env, FileAction.Download) }
        head { call.downloadFileRoute(env, FileAction.Info, headOnly = true) }
        put { call.uploadFileRoute(env, FileAction.Upload) }
        delete { call.deleteFileRoute(env) }
        get("/info") { call.fileInfoRoute(env) }
        post("/upload") { call.initUploadRoute(env) }
        get("/upload") { call.uploadStatusRoute(env) }
        patch("/upload") { call.uploadChunkRoute(env) }
        delete("/upload") { call.cancelUploadRoute(env) }
        post("/upload/complete") { call.completeUploadRoute(env) }
    }
}

private const val CHECKSUM_HEADER = "X-File-Checksum"
private val CONTENT_RANGE = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)")

private val FileAction.procedureName: String
    get() = when (this) {
        FileAction.Upload -> "files.upload"
        FileAction.Download -> "files.download"
        FileAction.Info -> "files.info"
        FileAction.Delete -> "files.delete"
    }

/**
 * 包装一次文件路由：校验关联头与租户、应用准入与期限、认证 Bearer、安装请求上下文，并统一映射错误。
 * 流式响应开始后发生异常会中止连接而不是伪造 JSON 错误；成功与失败都走同一完成回调与追踪出口。
 */
internal suspend fun ApplicationCall.handleFileCall(
    env: FileRouteEnv,
    action: FileAction,
    block: suspend (Principal) -> Unit,
) {
    val start = TimeSource.Monotonic.markNow()
    val procedure = action.procedureName
    var requestId = RequestIds.next()
    var traceId = RequestIds.nextTrace()
    var receivedTraceparent: Traceparent? = null
    var status = 200
    try {
        if (!env.accepting()) throw RpcFailure(RpcError.UNAVAILABLE)
        requestId = identifier(RpcHeaders.REQUEST_ID) ?: requestId
        val requestedTraceId = identifier(RpcHeaders.TRACE_ID)
        val incoming = inboundTraceparent()
        when {
            incoming == null -> if (requestedTraceId != null) traceId = requestedTraceId
            requestedTraceId != null && requestedTraceId != incoming.traceId ->
                throw RpcFailure(RpcError.INVALID_REQUEST)
            else -> {
                receivedTraceparent = incoming
                traceId = incoming.traceId
            }
        }
        val tenant = tenantIdentifier()
        val tenantId = tenant?.value
        val deadline = deadline(env.requestTimeout)
        val initial = RequestContext(requestId, traceId, null, procedure, deadline, tenantId)
        response.headers.append(HttpHeaders.CacheControl, "no-store")
        response.headers.append(RpcHeaders.REQUEST_ID, requestId)
        response.headers.append(RpcHeaders.TRACE_ID, traceId)
        withTimeoutOrNull(deadline.remaining.inWholeMilliseconds) {
            env.admission.execute(deadline, procedure) {
                withRequestContext(initial) {
                    if (!env.accepting()) throw RpcFailure(RpcError.UNAVAILABLE)
                    val actor = env.authenticate(bearer())
                    if (actor == null) {
                        response.headers.append(HttpHeaders.WWWAuthenticate, "Bearer")
                        throw RpcFailure(RpcError.UNAUTHENTICATED)
                    }
                    if (tenant != null && !env.tenantAccess(actor, tenant)) {
                        throw RpcFailure(RpcError.FORBIDDEN)
                    }
                    withRequestContext(initial.withPrincipal(actor)) {
                        block(actor)
                    }
                }
            }
        } ?: throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        val mapped = mapFileFailure(failure)
        status = mapped.first.value
        if (response.isCommitted) throw failure
        if (status == 401) response.headers.append(HttpHeaders.WWWAuthenticate, "Bearer")
        if (response.headers[HttpHeaders.CacheControl] == null) {
            response.headers.append(HttpHeaders.CacheControl, "no-store")
            response.headers.append(RpcHeaders.REQUEST_ID, requestId)
            response.headers.append(RpcHeaders.TRACE_ID, traceId)
        }
        respondErrorJson(HttpStatusCode.fromValue(status), mapped.second)
    }
    status = response.status()?.value ?: status
    val duration = start.elapsedNow().inWholeMilliseconds
    env.events.record(RpcCompleted(status, duration, requestId, traceId, procedure))
    env.onCompleted(status, duration)
    env.onTrace(
        RpcTrace(
            requestId = requestId,
            traceId = traceId,
            spanId = Traceparent.generate().parentId,
            parentSpanId = receivedTraceparent?.parentId,
            sampled = receivedTraceparent?.sampled ?: true,
            procedure = procedure,
            status = status,
            durationMillis = duration,
        ),
    )
}

private fun mapFileFailure(failure: Exception): Pair<HttpStatusCode, String> = when (failure) {
    is RpcFailure -> HttpStatusCode.fromValue(failure.error.status) to failure.error.code
    is FilePolicyException -> when (failure.violation.reason) {
        FilePolicyReason.FileTooLarge -> HttpStatusCode.PayloadTooLarge to RpcError.TOO_LARGE.code
        else -> HttpStatusCode.UnsupportedMediaType to RpcError.UNSUPPORTED_MEDIA.code
    }
    is FileExistsException -> HttpStatusCode.Conflict to RpcError.CONFLICT.code
    is FileSizeMismatchException, is FileChecksumMismatchException, is IllegalArgumentException ->
        HttpStatusCode.BadRequest to RpcError.INVALID_REQUEST.code
    is FileStorageCorruptedException, is FileStorageException ->
        HttpStatusCode.InternalServerError to RpcError.INTERNAL.code
    else -> HttpStatusCode.InternalServerError to RpcError.INTERNAL.code
}

private suspend fun ApplicationCall.uploadFileRoute(env: FileRouteEnv, action: FileAction) =
    handleFileCall(env, action) { actor ->
        val id = fileId()
        val name = singleQuery("name") ?: throw RpcFailure(RpcError.INVALID_REQUEST)
        val overwrite = parseOverwrite()
        val contentType = FileContentTypes.normalize(singleHeader(HttpHeaders.ContentType) ?: "")
            ?: throw RpcFailure(RpcError.UNSUPPORTED_MEDIA)
        val checksum = parseChecksumHeader()
        val expectedSize = parseContentLength()
        val existing = env.files.stat(id)
        requireFileAccess(env, actor, action, id, existing)
        if (existing != null && !overwrite) throw RpcFailure(RpcError.CONFLICT)
        val request = FileWriteRequest(
            id = id,
            name = name,
            contentType = contentType,
            expectedSize = expectedSize,
            expectedChecksum = checksum,
            overwrite = overwrite,
        )
        val source = ChannelFileSource(receiveChannel(), expectedSize)
        try {
            respondFileInfo(env.files.save(request, source))
        } finally {
            source.close()
        }
    }

private suspend fun ApplicationCall.fileInfoRoute(env: FileRouteEnv) =
    handleFileCall(env, FileAction.Info) { actor ->
        val id = fileId()
        val info = env.files.stat(id)
        requireFileAccess(env, actor, FileAction.Info, id, info)
        if (info == null) throw RpcFailure(RpcError.NOT_FOUND)
        respondFileInfo(info)
    }

private suspend fun ApplicationCall.deleteFileRoute(env: FileRouteEnv) =
    handleFileCall(env, FileAction.Delete) { actor ->
        val id = fileId()
        val info = env.files.stat(id)
        requireFileAccess(env, actor, FileAction.Delete, id, info)
        if (info == null) throw RpcFailure(RpcError.NOT_FOUND)
        if (!env.files.delete(id)) throw RpcFailure(RpcError.NOT_FOUND)
        respondFileInfo(info)
    }

private suspend fun ApplicationCall.downloadFileRoute(
    env: FileRouteEnv,
    action: FileAction,
    headOnly: Boolean = false,
) = handleFileCall(env, action) { actor ->
    val id = fileId()
    val info = env.files.stat(id)
    requireFileAccess(env, actor, action, id, info)
    if (info == null) throw RpcFailure(RpcError.NOT_FOUND)
    val etag = info.checksum?.let { "\"${it.algorithm}-${it.value}\"" }
    response.headers.append(HttpHeaders.AcceptRanges, "bytes")
    response.headers.append(HttpHeaders.ContentDisposition, contentDisposition(info.name))
    response.headers.append("X-Content-Type-Options", "nosniff")
    if (etag != null) response.headers.append(HttpHeaders.ETag, etag)
    if (headOnly) {
        response.headers.append(HttpHeaders.ContentLength, info.size.toString())
        respond(object : OutgoingContent.NoContent() {
            override val status: HttpStatusCode = HttpStatusCode.OK
            override val contentLength: Long = info.size
        })
        return@handleFileCall
    }
    val rangeHeader = resolveRangeHeader(etag)
    val resolution = HttpRanges.parse(rangeHeader, info.size)
    val range: FileRange?
    val status: HttpStatusCode
    val length: Long
    when (resolution) {
        is HttpRangeResolution.Full -> {
            range = null
            status = HttpStatusCode.OK
            length = info.size
        }
        is HttpRangeResolution.Partial -> {
            response.headers.append(HttpHeaders.ContentRange, resolution.contentRange)
            range = resolution.range
            status = HttpStatusCode.PartialContent
            length = resolution.contentLength
        }
        is HttpRangeResolution.Unsatisfiable -> {
            response.headers.append(HttpHeaders.ContentRange, resolution.contentRange)
            respondErrorJson(
                HttpStatusCode.RequestedRangeNotSatisfiable,
                RpcError.INVALID_REQUEST.code,
            )
            return@handleFileCall
        }
        is HttpRangeResolution.Rejected -> {
            respondErrorJson(HttpStatusCode.BadRequest, RpcError.INVALID_REQUEST.code)
            return@handleFileCall
        }
    }
    val source = env.files.open(id, range) ?: throw RpcFailure(RpcError.NOT_FOUND)
    try {
        respondBytesWriter(ContentType.parse(info.contentType), status, length) {
            var offset = 0L
            while (offset < length) {
                val limit = minOf(FileLimits.DEFAULT_CHUNK_SIZE_BYTES.toLong(), length - offset).toInt()
                val chunk = source.read(offset, limit)
                    ?: throw FileStorageException("Stored file ended early")
                writeFully(chunk)
                flush()
                offset += chunk.size
            }
        }
    } finally {
        source.close()
    }
}

private suspend fun ApplicationCall.initUploadRoute(env: FileRouteEnv) =
    handleFileCall(env, FileAction.Upload) { actor ->
        val id = fileId()
        val existing = env.files.stat(id)
        requireFileAccess(env, actor, FileAction.Upload, id, existing)
        val body = readRequest(env.maxRequestBytes, env.compression)
        val init = try {
            responseJson.decodeFromString(FileUploadInit.serializer(), body)
        } catch (_: SerializationException) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        } catch (_: IllegalArgumentException) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
        val name = try {
            FileNames.requireName(init.name)
        } catch (_: IllegalArgumentException) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
        val contentType = FileContentTypes.normalize(init.contentType)
            ?: throw RpcFailure(RpcError.UNSUPPORTED_MEDIA)
        val request = try {
            FileWriteRequest(id, name, contentType, init.totalSize, init.checksum, init.overwrite)
        } catch (_: IllegalArgumentException) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
        if (existing != null && !init.overwrite) throw RpcFailure(RpcError.CONFLICT)
        val state = env.sessions.create(
            uploadKey(actor, id),
            FileUploadInit(name, contentType, request.expectedSize ?: 0, init.overwrite, init.checksum),
        )
        respondResumeState(state)
    }

private suspend fun ApplicationCall.uploadStatusRoute(env: FileRouteEnv) =
    handleFileCall(env, FileAction.Upload) { actor ->
        val id = fileId()
        val existing = env.files.stat(id)
        requireFileAccess(env, actor, FileAction.Upload, id, existing)
        val state = env.sessions.state(uploadKey(actor, id)) ?: throw RpcFailure(RpcError.NOT_FOUND)
        respondResumeState(state)
    }

private suspend fun ApplicationCall.uploadChunkRoute(env: FileRouteEnv) =
    handleFileCall(env, FileAction.Upload) { actor ->
        val id = fileId()
        val existing = env.files.stat(id)
        requireFileAccess(env, actor, FileAction.Upload, id, existing)
        val key = uploadKey(actor, id)
        val state = env.sessions.state(key) ?: throw RpcFailure(RpcError.NOT_FOUND)
        val totalSize = state.totalSize ?: throw RpcFailure(RpcError.INVALID_REQUEST)
        val header = singleHeader(HttpHeaders.ContentRange) ?: throw RpcFailure(RpcError.INVALID_REQUEST)
        val match = CONTENT_RANGE.matchEntire(header.trim()) ?: throw RpcFailure(RpcError.INVALID_REQUEST)
        val start = match.groupValues[1].toLongOrNull() ?: throw RpcFailure(RpcError.INVALID_REQUEST)
        val end = match.groupValues[2].toLongOrNull() ?: throw RpcFailure(RpcError.INVALID_REQUEST)
        val total = match.groupValues[3]
        if (total != "*") {
            val declaredTotal = total.toLongOrNull() ?: throw RpcFailure(RpcError.INVALID_REQUEST)
            if (declaredTotal != totalSize) throw RpcFailure(RpcError.INVALID_REQUEST)
        }
        if (start > end) throw RpcFailure(RpcError.INVALID_REQUEST)
        val bytes = readBoundedBytes(env.fileResume.maxChunkBytes)
        if (end - start + 1 != bytes.size.toLong()) throw RpcFailure(RpcError.INVALID_REQUEST)
        if (start != state.uploadedBytes) throw RpcFailure(RpcError.CONFLICT)
        if (end >= totalSize) throw RpcFailure(RpcError.TOO_LARGE)
        respondResumeState(env.sessions.append(key, start, bytes))
    }

private suspend fun ApplicationCall.cancelUploadRoute(env: FileRouteEnv) =
    handleFileCall(env, FileAction.Upload) { actor ->
        val id = fileId()
        val existing = env.files.stat(id)
        requireFileAccess(env, actor, FileAction.Upload, id, existing)
        if (!env.sessions.delete(uploadKey(actor, id))) throw RpcFailure(RpcError.NOT_FOUND)
        respond(HttpStatusCode.NoContent)
    }

private suspend fun ApplicationCall.completeUploadRoute(env: FileRouteEnv) =
    handleFileCall(env, FileAction.Upload) { actor ->
        val id = fileId()
        val existing = env.files.stat(id)
        requireFileAccess(env, actor, FileAction.Upload, id, existing)
        val completion = env.sessions.takeComplete(uploadKey(actor, id)) ?: throw RpcFailure(RpcError.NOT_FOUND)
        respondFileInfo(env.files.save(completion.request, OwnedByteArrayFileSource(completion.bytes)))
    }

private suspend fun ApplicationCall.requireFileAccess(
    env: FileRouteEnv,
    actor: Principal,
    action: FileAction,
    id: String,
    info: FileInfo?,
) {
    if (!env.fileAccess(actor, action, id, info)) throw RpcFailure(RpcError.FORBIDDEN)
}

private suspend fun ApplicationCall.uploadKey(actor: Principal, id: String): UploadSessionKey {
    val context = currentRequestContext()
    return UploadSessionKey(context.tenantId, actor.subject, id)
}

private fun ApplicationCall.fileId(): String = try {
    FileNames.requireId((this as? RoutingCall)?.pathParameters?.get("id").orEmpty())
} catch (_: IllegalArgumentException) {
    throw RpcFailure(RpcError.INVALID_REQUEST)
}

private fun ApplicationCall.singleQuery(name: String): String? {
    val values = request.queryParameters.getAll(name) ?: return null
    return values.singleOrNull() ?: throw RpcFailure(RpcError.INVALID_REQUEST)
}

private fun ApplicationCall.parseOverwrite(): Boolean {
    val raw = singleQuery("overwrite") ?: return false
    return when (raw) {
        "true" -> true
        "false" -> false
        else -> throw RpcFailure(RpcError.INVALID_REQUEST)
    }
}

private fun ApplicationCall.singleHeader(name: String): String? {
    val values = request.headers.getAll(name) ?: return null
    return values.singleOrNull() ?: if (values.isEmpty()) null else throw RpcFailure(RpcError.INVALID_REQUEST)
}

private fun ApplicationCall.parseContentLength(): Long? {
    val raw = singleHeader(HttpHeaders.ContentLength) ?: return null
    val value = raw.toLongOrNull() ?: throw RpcFailure(RpcError.INVALID_REQUEST)
    if (value < 0) throw RpcFailure(RpcError.INVALID_REQUEST)
    return value
}

private fun ApplicationCall.parseChecksumHeader(): FileChecksum? {
    val raw = singleHeader(CHECKSUM_HEADER) ?: return null
    val separator = raw.indexOf(':')
    if (separator <= 0 || separator == raw.lastIndex) throw RpcFailure(RpcError.INVALID_REQUEST)
    val checksum = try {
        FileChecksum(raw.substring(0, separator), raw.substring(separator + 1))
    } catch (_: IllegalArgumentException) {
        throw RpcFailure(RpcError.INVALID_REQUEST)
    }
    if (checksum.algorithm != FileChecksum.FNV1A64) throw RpcFailure(RpcError.INVALID_REQUEST)
    return checksum
}

private fun ApplicationCall.resolveRangeHeader(etag: String?): String? {
    val ifRange = singleHeader(HttpHeaders.IfRange)
    if (ifRange != null && (etag == null || ifRange != etag)) return null
    return singleHeader(HttpHeaders.Range)
}

private suspend fun ApplicationCall.readBoundedBytes(limit: Int): ByteArray {
    val channel = receiveChannel()
    val buffer = channel.readBuffer(limit.toLong() + 1)
    if (buffer.size > limit) throw RpcFailure(RpcError.TOO_LARGE)
    channel.closedCause?.let { throw it }
    return buffer.readByteArray()
}

private suspend fun ApplicationCall.respondFileInfo(info: FileInfo) {
    respondText(responseJson.encodeToString(FileInfo.serializer(), info), ContentType.Application.Json)
}

private suspend fun ApplicationCall.respondResumeState(state: ResumeState) {
    respondText(responseJson.encodeToString(ResumeState.serializer(), state), ContentType.Application.Json)
}

private fun contentDisposition(name: String): String {
    val fallback = buildString {
        for (character in name) {
            val code = character.code
            if (code in 0x20..0x7E && character != '"' && character != '\\') append(character) else append('_')
        }
    }.ifEmpty { "download" }
    val encoded = buildString {
        for (byte in name.encodeToByteArray()) {
            val value = byte.toInt() and 0xFF
            if (isAttributeCharacter(value)) {
                append(value.toChar())
            } else {
                append('%')
                append(HEX_DIGITS[value ushr 4])
                append(HEX_DIGITS[value and 0x0F])
            }
        }
    }
    return "attachment; filename=\"$fallback\"; filename*=UTF-8''$encoded"
}

private fun isAttributeCharacter(value: Int): Boolean {
    val character = value.toChar()
    return character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' ||
        character in "!#$&+-.^_`|~"
}

private const val HEX_DIGITS = "0123456789ABCDEF"
