package io.kotandem.server.transport

import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.ErrorBody
import io.kotandem.contract.error.BusinessException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.response.RawResponseCodec
import io.kotandem.contract.response.ResponseCodec
import io.kotandem.contract.response.ResponseContext
import io.kotandem.core.context.Deadline
import io.kotandem.core.context.Principal
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.RequestIds
import io.kotandem.core.context.TenantId
import io.kotandem.core.context.runTimedOrNull
import io.kotandem.core.context.withRequestContext
import io.kotandem.core.health.HealthRegistry
import io.kotandem.core.lifecycle.Plugin
import io.kotandem.core.lifecycle.withPlugins
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.core.logging.ServerReady
import io.kotandem.file.model.FileInfo
import io.kotandem.file.store.FileStorage
import io.kotandem.rpc.call.Bindings
import io.kotandem.rpc.call.RpcInterceptor
import io.kotandem.rpc.call.RpcPayload
import io.kotandem.rpc.call.RpcResponse
import io.kotandem.rpc.call.RpcRouter
import io.kotandem.rpc.call.runInterceptors
import io.kotandem.rpc.protocol.CborJson
import io.kotandem.rpc.protocol.GzipLimitExceeded
import io.kotandem.rpc.protocol.HttpContentCoding
import io.kotandem.rpc.protocol.HttpContentFormat
import io.kotandem.rpc.protocol.HttpContentNegotiation
import io.kotandem.rpc.protocol.RpcBatchProtocol
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.rpc.protocol.Traceparent
import io.kotandem.rpc.protocol.gzipAvailable
import io.kotandem.rpc.protocol.gzipDecode
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.UnsafeIoApi
import kotlinx.io.readByteArray
import kotlinx.io.unsafe.UnsafeBufferOperations
import kotlin.text.CharacterCodingException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Clock
import kotlin.time.TimeSource

internal val NoTrace: (RpcTrace) -> Unit = {}

/**
 * 启动原生兼容的 JSON RPC 服务，直至引擎停止或调用协程取消。停止时撤销就绪状态并逆序关闭插件。
 * @param port 监听端口，0 由系统分配，实际端口交给 [onReady]。
 * @param authenticate 校验 Bearer 凭证，拒绝时返回 null。公开探针和显式公开的 RPC 可匿名访问，
 * 健康详情与指标出口须通过它确认身份。
 * @param changes 共享的补读信号，未注入时使用短轮询。注入后仍在心跳时补读。
 * @param events 运行时事件出口，不传递凭证、业务输入或原始异常。
 * @param idempotency 保存和复用写调用的成功响应，未配置时忽略幂等请求头。
 * @param idempotentProcedures 额外的已认证幂等过程。幂等写调用必须携带 `Idempotency-Key`，缺键不降级执行；
 * 读取和旧订阅帧保持原格式。同一键按身份和过程隔离。
 * @param interceptors 已认证请求的拦截器，按注册顺序执行，返回值决定最终响应体，不能绕过认证与路由检查。
 * @param limits 全局并发、排队、订阅额度和统一请求期限。
 * @param mapFailure 将数据层等内部异常分类为公开错误，返回 null 时使用通用内部错误。
 * @param defaultResponseCodec 没有在共享契约声明响应格式的过程使用的默认编解码器，默认保持原始 JSON。
 * @param health 探针注册表。liveness 只运行 LIVENESS 检查，readiness/startup 聚合各自声明的检查；
 * 空注册表保持原有健康响应。详情只允许通过认证和访问策略后读取。
 * @param healthDetailsAllowed 受保护详情端点的访问策略，默认允许任意有效 Bearer 身份。
 * @param prometheus 可选指标导出回调，非空时注册受保护的 `GET/HEAD /metrics`。
 * @param metricsAllowed 指标出口访问策略，默认只允许持有 `admin` 角色的身份。
 * @param onTrace 每次 RPC 完成后的轻量追踪回调，包含本地 spanId 与入站 parentSpanId，不得阻塞或抛出。
 * @param onCompleted 仅接收状态码和耗时，出口不得阻塞。
 * @param files 可选的文件存储；非空时注册受 Bearer 认证保护的 `/files` 流式上传、下载、Range 和续传路由。
 * @param fileAccess 认证后的资源访问策略，参数依次为身份、动作、文件标识和已存在的元数据。默认拒绝
 * 所有文件访问；需要公开存储时必须显式传入 [PublicFileAccess]，需要私有存储时按归属与租户授权。
 * @param fileResume 可续传上传会话的会话数、合计内存字节上限、空闲期限和分块上限。
 * @param fileResumeDirectory 可选的续传会话目录；设置后已确认前缀跨重启恢复，且必须同时提供 [files]。
 * @param compression JSON RPC 成功响应的 gzip 协商策略；关闭后同时拒绝 gzip 请求体。
 * @param tenantAccess 认证后校验主体是否属于入站租户；默认允许所有已认证主体，应用必须按成员关系实现。
 * 错误、健康、指标、SSE 和文件流响应从不会经过该压缩逻辑。
 */
suspend fun kotandem(
    port: Int,
    authenticate: suspend (String) -> Principal?,
    host: String = "127.0.0.1",
    maxRequestBytes: Int = 64 * 1024,
    plugins: List<Plugin> = emptyList(),
    onReady: (Int) -> Unit = {},
    onCompleted: (status: Int, durationMs: Long) -> Unit = { _, _ -> },
    changes: ChangeSignal? = null,
    events: EventSink = EventSink {},
    idempotency: IdempotencyStore? = null,
    idempotentProcedures: Set<String> = emptySet(),
    interceptors: List<RpcInterceptor> = emptyList(),
    limits: ServerLimits = ServerLimits(),
    mapFailure: (Throwable) -> RpcError? = { null },
    defaultResponseCodec: ResponseCodec = RawResponseCodec,
    health: HealthRegistry = HealthRegistry(),
    healthDetailsAllowed: (Principal) -> Boolean = { true },
    prometheus: (() -> String)? = null,
    metricsAllowed: (Principal) -> Boolean = { it.hasRole("admin") },
    onTrace: (RpcTrace) -> Unit = NoTrace,
    files: FileStorage? = null,
    fileAccess: suspend (Principal, FileAction, String, FileInfo?) -> Boolean = { _, _, _, _ -> false },
    fileResume: FileResumeLimits = FileResumeLimits(),
    fileResumeDirectory: String? = null,
    compression: HttpCompression = HttpCompression(),
    tenantAccess: suspend (Principal, TenantId) -> Boolean = { _, _ -> true },
    staticFiles: StaticFilesConfig? = null,
    devStudioUi: Pair<String, String>? = null,
    configure: Bindings.() -> Unit,
) {
    require(port in 0..65535 && host.isNotBlank())
    require(maxRequestBytes > 0)
    require(fileResumeDirectory == null || files != null) { "File resume storage requires file storage" }
    val router = RpcRouter(configure)
    val declaredIdempotent = router.idempotentProcedures
    val effectiveIdempotent = declaredIdempotent + idempotentProcedures
    require(effectiveIdempotent.isEmpty() || idempotency != null) { "Missing idempotency store" }
    require(effectiveIdempotent.none { it.isBlank() }) { "Invalid idempotent procedure" }
    require(effectiveIdempotent.none { router.isPublic(it) }) { "Idempotency requires authenticated procedures" }
    require(limits.requestConcurrency.keys.all(router::hasProcedure)) { "Unknown limited procedure" }
    require(router.httpRoutes.none {
        it.path == "/health" || it.path.startsWith("/health/") || it.path == "/ready" || it.path == "/metrics" ||
            it.path == "/rpc" || it.path.startsWith("/rpc/") ||
            it.path == "/events" || it.path.startsWith("/events/") ||
            it.path == "/sync" || it.path.startsWith("/sync/") ||
            (files != null && (it.path == "/files" || it.path.startsWith("/files/")))
    }) { "HTTP route conflicts with a reserved path" }
    withPlugins(plugins) {
        val resumeStore = fileResumeDirectory?.let(::DirectoryFileResumeStore)
        val uploadSessions = files?.let {
            FileUploadSessions(fileResume, resumeStore).also { sessions -> sessions.restore() }
        }
        val accepting = MutableStateFlow(false)
        val admission = RequestAdmission(limits)
        val subscriptionsAdmission = SubscriptionAdmission(limits)
        @OptIn(io.ktor.utils.io.InternalAPI::class)
        suspend fun handleProcedure(
            call: ApplicationCall?,
            name: String,
            direct: DirectReply? = null,
            authorization: String? = null,
            directKey: String? = null,
            input: suspend () -> RpcPayload,
        ) {
            // 直接入口只接收唯一的 Authorization 和可选幂等键。其余业务头由完整 HTTP 管线处理。
            val headers = call?.request?.headers
            val start = TimeSource.Monotonic.markNow()
            var requestId: String? = null
            var traceId: String? = null
            var receivedTraceparent: Traceparent? = null
            var status = 200
            var replayed = false
            var errorBody: ErrorBody? = null
            val codec = router.responseCodec(name) ?: defaultResponseCodec
            val raw = try {
                if (!accepting.value) throw RpcFailure(RpcError.UNAVAILABLE)
                requestId = headers?.identifier(RpcHeaders.REQUEST_ID) ?: RequestIds.next()
                val requestedTraceId = headers?.identifier(RpcHeaders.TRACE_ID)
                val incoming = headers?.inboundTraceparent()
                when {
                    incoming == null -> traceId = requestedTraceId ?: RequestIds.nextTrace()
                    requestedTraceId != null && requestedTraceId != incoming.traceId ->
                        throw RpcFailure(RpcError.INVALID_REQUEST)
                    else -> {
                        receivedTraceparent = incoming
                        traceId = incoming.traceId
                    }
                }
                val tenant = headers?.tenantIdentifier()
                val tenantId = tenant?.value
                val deadline = headers?.deadline(limits.requestTimeout) ?: Deadline.after(limits.requestTimeout)
                val initial = RequestContext(requestId, traceId, null, name, deadline, tenantId)
                val result = deadline.runTimedOrNull {
                    admission.execute(deadline, name) {
                        if (!accepting.value) throw RpcFailure(RpcError.UNAVAILABLE)
                        val actor = if (router.isPublic(name)) null else {
                            withRequestContext(initial) {
                                authenticate(if (headers == null) bearerToken(authorization) else headers.bearer())
                            } ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
                        }
                        val context = initial.withPrincipal(actor)
                        router.requireCallable(name, actor)
                        if (tenant != null && actor != null && !tenantAccess(actor, tenant)) {
                            throw RpcFailure(RpcError.FORBIDDEN)
                        }
                        router.enforceRateLimits(name)
                        withRequestContext(context) {
                            val key = if (headers == null) validatedKey(directKey) else headers.idempotencyKey()
                            val keyed = name in effectiveIdempotent
                            if (key != null && !keyed) throw RpcFailure(RpcError.INVALID_REQUEST)
                            if (key == null && keyed) throw RpcFailure(RpcError.INVALID_REQUEST)
                            // 幂等重放不进入生成绑定，先用本次重新认证的身份复核方法权限，再查询历史响应。
                            if (keyed) router.authorize(name, actor)
                            val body = input()
                            val group = router.groupInterceptors(name)
                            if (key == null && interceptors.isEmpty() && group.isEmpty()) {
                                return@withRequestContext router.dispatchPayload(name, actor, body, codec !== RawResponseCodec)
                            }
                            val response = router.dispatchText(context, body, key, idempotency, interceptors, group)
                            replayed = response.replayed
                            RpcPayload(response.body)
                        }
                    }
                } ?: throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
                result
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: RpcFailure) {
                status = failure.error.status
                errorBody = ErrorBody(failure.error.code, failure.fields)
                null
            } catch (failure: Exception) {
                if (failure is BusinessException) {
                    status = failure.businessError.status
                    errorBody = ErrorBody(failure.businessError.code, failure.fields)
                } else {
                    val public = mapFailure(failure)
                    val selected = public ?: RpcError.INTERNAL
                    status = public?.status ?: 500
                    errorBody = ErrorBody(selected.code)
                }
                null
            }
            // 入站头解析失败时也要为错误响应和完成事件提供安全标识。
            if (requestId == null) requestId = RequestIds.next()
            if (traceId == null) traceId = RequestIds.nextTrace()
            val encoded = if (codec === RawResponseCodec) {
                raw?.text() ?: responseJson.encodeToString(ErrorBody.serializer(), checkNotNull(errorBody))
            } else {
                val responseContext = ResponseContext(requestId, Clock.System.now().toEpochMilliseconds(), name)
                try {
                    if (status == 200) {
                        codec.encodeSuccess(checkNotNull(raw).element(), responseContext)
                    } else {
                        codec.encodeFailure(checkNotNull(errorBody), responseContext)
                    }
                } catch (_: Exception) {
                    status = 500
                    responseJson.encodeToString(ErrorBody.serializer(), ErrorBody(RpcError.INTERNAL.code))
                }
            }
            if (direct != null) {
                direct.send(HttpStatusCode.fromValue(status).toString(), requestId, traceId, replayed, compression.enabled, encoded)
            } else with(checkNotNull(call)) {
                if (status == 401) response.headers.append(HttpHeaders.WWWAuthenticate, "Bearer")
                response.headers.append(HttpHeaders.CacheControl, "no-store")
                response.headers.append(RpcHeaders.REQUEST_ID, requestId)
                response.headers.append(RpcHeaders.TRACE_ID, traceId)
                if (replayed) response.headers.append(IDEMPOTENT_REPLAYED_HEADER, "true")
                respondRpcJson(encoded, status, compression)
            }
            val duration = start.elapsedNow().inWholeMilliseconds
            events.record(RpcCompleted(status, duration, requestId, traceId, name))
            onCompleted(status, duration)
            if (onTrace !== NoTrace) onTrace(
                RpcTrace(
                    requestId = requestId,
                    traceId = traceId,
                    spanId = Traceparent.newSpanId(),
                    parentSpanId = receivedTraceparent?.parentId,
                    sampled = receivedTraceparent?.sampled ?: true,
                    procedure = name,
                    status = status,
                    durationMillis = duration,
                    apiVersion = router.apiVersion(name),
                    deprecatedSince = router.deprecatedSince(name),
                    deprecatedReplacement = router.deprecatedReplacement(name),
                ),
            )
        }
        @OptIn(io.ktor.utils.io.InternalAPI::class)
        val engine = currentCoroutineContext()[EngineOverride]?.let { selected ->
            selected.installRpc?.invoke(DirectRpc { name, authorization, key, input, size, reply ->
                if (!router.hasProcedure(name) || "/rpc/$name" == RpcBatchProtocol.PATH) return@DirectRpc false
                handleProcedure(null, name, reply, authorization, key) {
                    if (size > maxRequestBytes) throw RpcFailure(RpcError.TOO_LARGE)
                    RpcPayload(input() ?: throw RpcFailure(RpcError.INVALID_REQUEST))
                }
                true
            })
            selected.factory
        } ?: CIO
        @OptIn(io.ktor.utils.io.InternalAPI::class)
        val server = embeddedServer(engine, port = port, host = host) {
            if (router.hasStreams) install(WebSockets) { maxFrameSize = maxRequestBytes.toLong() }
            routing {
                if (router.hasStreams) {
                    subscriptions(
                        router, authenticate, changes, events, accepting, subscriptionsAdmission, limits, tenantAccess,
                    )
                    sseRoutes(
                        router, authenticate, changes, events, accepting, subscriptionsAdmission, maxRequestBytes,
                        tenantAccess,
                    )
                }
                get("/health") {
                    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
                    call.respondText("""{"status":"ok"}""", ContentType.Application.Json)
                }
                get("/ready") { call.respondReadiness(accepting.value, health) }
                get("/health/live") { call.respondLiveness(accepting.value, health) }
                get("/health/ready") { call.respondReadiness(accepting.value, health) }
                get("/health/startup") { call.respondStartup(accepting.value, health) }
                get("/health/details") {
                    call.respondHealthDetails(authenticate, healthDetailsAllowed, health)
                }
                val exportPrometheus = prometheus
                if (exportPrometheus != null) {
                    route("/metrics") {
                        handle { call.respondPrometheus(exportPrometheus, authenticate, metricsAllowed) }
                    }
                }
                val fileStorage = files
                if (fileStorage != null) {
                    val fileEnvironment = FileRouteEnv(
                        files = fileStorage,
                        sessions = checkNotNull(uploadSessions),
                        fileResume = fileResume,
                        authenticate = authenticate,
                        fileAccess = fileAccess,
                        admission = admission,
                        requestTimeout = limits.requestTimeout,
                        accepting = { accepting.value },
                        maxRequestBytes = maxRequestBytes,
                        compression = compression,
                        events = events,
                        onCompleted = onCompleted,
                        onTrace = onTrace,
                        tenantAccess = tenantAccess,
                    )
                    fileRoutes(fileEnvironment)
                }
                post(RpcBatchProtocol.PATH) {
                    call.handleBatch(
                        router = router,
                        authenticate = authenticate,
                        accepting = accepting,
                        admission = admission,
                        limits = limits,
                        maxRequestBytes = maxRequestBytes,
                        compression = compression,
                        idempotency = idempotency,
                        effectiveIdempotent = effectiveIdempotent,
                        interceptors = interceptors,
                        mapFailure = mapFailure,
                        defaultResponseCodec = defaultResponseCodec,
                        events = events,
                        onCompleted = onCompleted,
                        onTrace = onTrace,
                        tenantAccess = tenantAccess,
                    )
                }
                post("/rpc/{procedure}") {
                    val name = call.pathParameters["procedure"].orEmpty()
                    handleProcedure(
                        call,
                        name = name,
                        input = { call.readPayload(maxRequestBytes, compression, allowCbor = true) },
                    )
                }
                for (endpoint in router.httpRoutes) {
                    route(endpoint.path, HttpMethod.parse(endpoint.method.name)) {
                        handle {
                            val path = call.parameters.names().associateWith { call.parameters[it].orEmpty() }
                            val query = call.request.queryParameters.names().associateWith {
                                call.request.queryParameters.getAll(it).orEmpty()
                            }
                            val name = endpoint.name
                            handleProcedure(
                                call,
                                name = name,
                                input = {
                                    val body = if (endpoint.hasBody) {
                                        call.readPayload(maxRequestBytes, compression, allowCbor = true)
                                    } else {
                                        null
                                    }
                                    router.httpPayload(name, path, query, body)
                                },
                            )
                        }
                    }
                }
                if (devStudioUi != null) {
                    val (uiPath, snapshotPath) = devStudioUi
                    val html = io.kotandem.server.plugin.renderDevStudioHtml(snapshotPath)
                    get(uiPath) {
                        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
                        call.response.headers.append("X-Content-Type-Options", "nosniff")
                        call.respondText(html, ContentType.Text.Html)
                    }
                }
                if (staticFiles != null) {
                    staticFilesRoutes(staticFiles)
                }
            }
        }
        // 监听引擎自行停机，信号处理不能阻塞正在等待的协程。
        val stopped = CompletableDeferred<Unit>()
        var signals: ShutdownSignals? = null
        server.monitor.subscribe(ApplicationStopping) { accepting.value = false }
        server.monitor.subscribe(ApplicationStopped) { stopped.complete(Unit) }
        try {
            server.startSuspend()
            val boundPort = server.engine.resolvedConnectors().single().port
            signals = installShutdownSignals()
            accepting.value = true
            events.record(ServerReady(boundPort))
            onReady(boundPort)
            if (signals == null) stopped.await()
            else while (!stopped.isCompleted && !signals.requested()) delay(50)
        } finally {
            accepting.value = false
            try {
                withContext(NonCancellable) {
                    // Native 的 ApplicationStopped 早于 CIO 排空连接。等待同一个引擎任务结束后再释放业务资源。
                    if (stopped.isCompleted) server.engine.stopSuspend(500, 2_000)
                    else server.stopSuspend(500, 2_000)
                }
            } finally {
                if (signals != null) signals.restore()
            }
        }
    }
}

/** 普通与批量 RPC 共用文本拦截器和幂等执行路径。调用方已校验身份、方法权限和幂等键。 */
internal suspend fun RpcRouter.dispatchText(
    context: RequestContext,
    body: RpcPayload,
    key: String?,
    store: IdempotencyStore?,
    interceptors: List<RpcInterceptor>,
    group: List<RpcInterceptor>,
): IdempotentResponse {
    val actor = context.principal
    val name = context.procedure
    suspend fun invoke(): IdempotentResponse {
        if (key == null) return IdempotentResponse(dispatchPayload(name, actor, body).text(), false)
        val principal = actor ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        return checkNotNull(store).execute(
            IdempotencyRequest(name, principal.subject, key, context.tenantId), body.text(),
        ) { dispatchPayload(name, actor, body).text() }
    }

    if (interceptors.isEmpty() && group.isEmpty()) return invoke()
    var replayed = false
    val response = runInterceptors(interceptors + group, context) {
        val result = invoke()
        replayed = result.replayed
        RpcResponse(result.body)
    }
    return IdempotentResponse(response.body, replayed)
}

// CIO 在 getAll 中即使未命中也会构造序列和列表。命中后仍读取所有值，保留重复头校验。
internal fun Headers.optionalValues(name: String): List<String>? = if (this[name] == null) null else getAll(name)

internal fun ApplicationCall.identifier(header: String): String? = request.headers.identifier(header)

private fun Headers.identifier(header: String): String? {
    val values = optionalValues(header) ?: return null
    val value = values.singleOrNull()
    if (value == null || !RequestIds.isValid(value)) throw RpcFailure(RpcError.INVALID_REQUEST)
    return value
}

/**
 * 读取唯一的入站租户标识；缺失保持无租户的旧调用，重复或非法值都按 invalid_request 拒绝，
 * 错误响应和完成事件不回显原始值。
 */
internal fun ApplicationCall.tenantIdentifier(): TenantId? = request.headers.tenantIdentifier()

private fun Headers.tenantIdentifier(): TenantId? {
    val values = optionalValues(RpcHeaders.TENANT_ID) ?: return null
    val value = values.singleOrNull() ?: throw RpcFailure(RpcError.INVALID_REQUEST)
    if (!TenantId.isValid(value)) throw RpcFailure(RpcError.INVALID_REQUEST)
    return TenantId.parse(value)
}

/** 读取并校验唯一的入站 traceparent；缺失返回 null，重复或非法格式都按 invalid_request 拒绝。 */
internal fun ApplicationCall.inboundTraceparent(): Traceparent? = request.headers.inboundTraceparent()

private fun Headers.inboundTraceparent(): Traceparent? {
    val values = optionalValues(RpcHeaders.TRACEPARENT) ?: return null
    val value = values.singleOrNull() ?: throw RpcFailure(RpcError.INVALID_REQUEST)
    return Traceparent.parse(value) ?: throw RpcFailure(RpcError.INVALID_REQUEST)
}

internal fun ApplicationCall.deadline(default: kotlin.time.Duration): Deadline = request.headers.deadline(default)

private fun Headers.deadline(default: kotlin.time.Duration): Deadline {
    val values = optionalValues(RpcHeaders.TIMEOUT_MILLIS) ?: return Deadline.after(default)
    val raw = values.singleOrNull()?.toLongOrNull()
    if (raw == null || raw !in 1..86_400_000L) throw RpcFailure(RpcError.INVALID_REQUEST)
    return Deadline.after(minOf(default, raw.milliseconds))
}

private fun Headers.idempotencyKey(): String? {
    val values = optionalValues(IDEMPOTENCY_KEY_HEADER) ?: return null
    val key = values.singleOrNull() ?: throw RpcFailure(RpcError.INVALID_REQUEST)
    return validatedKey(key)
}

private fun validatedKey(key: String?): String? {
    if (key != null && !isValidIdempotencyKey(key)) throw RpcFailure(RpcError.INVALID_REQUEST)
    return key
}

internal fun ApplicationCall.bearer(): String = request.headers.bearer()

private fun Headers.bearer(): String = bearerToken(getAll(HttpHeaders.Authorization)?.singleOrNull())

private fun bearerToken(header: String?): String {
    if (header == null || !header.startsWith("Bearer ", ignoreCase = true)) {
        throw RpcFailure(RpcError.UNAUTHENTICATED)
    }
    return header.substring(7).takeIf { it.isNotEmpty() && it.none(Char::isWhitespace) }
        ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
}

internal suspend fun ApplicationCall.readRequest(
    limit: Int,
    compression: HttpCompression = HttpCompression(),
    allowCbor: Boolean = false,
): String = readPayload(limit, compression, allowCbor).text()

private suspend fun ApplicationCall.readPayload(
    limit: Int,
    compression: HttpCompression,
    allowCbor: Boolean,
): RpcPayload {
    val type = request.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
    val format = when {
        type.equals(HttpContentFormat.JSON.mediaType, ignoreCase = true) -> HttpContentFormat.JSON
        allowCbor && type.equals(HttpContentFormat.CBOR.mediaType, ignoreCase = true) -> HttpContentFormat.CBOR
        else -> throw RpcFailure(RpcError.UNSUPPORTED_MEDIA)
    }
    if ((request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L) > limit) {
        throw RpcFailure(RpcError.TOO_LARGE)
    }
    val encoding = when (val values = request.headers.optionalValues(HttpHeaders.ContentEncoding)) {
        null -> HttpContentCoding.IDENTITY
        else -> {
            val single = values.singleOrNull() ?: throw RpcFailure(RpcError.UNSUPPORTED_MEDIA)
            HttpContentNegotiation.parseContentEncoding(single) ?: throw RpcFailure(RpcError.UNSUPPORTED_MEDIA)
        }
    }
    val compressed = encoding == HttpContentCoding.GZIP
    if (compressed && (!compression.enabled || !gzipAvailable)) throw RpcFailure(RpcError.UNSUPPORTED_MEDIA)
    // 多读一个字节也能识别没有 Content-Length 的分块请求。
    val channel = receiveChannel()
    val bytes = channel.readBuffer(limit.toLong() + 1)
    if (bytes.size > limit) throw RpcFailure(RpcError.TOO_LARGE)
    channel.closedCause?.let { throw it }
    val inflated = if (!compressed) null else {
        try {
            gzipDecode(bytes.readByteArray(), limit)
        } catch (_: GzipLimitExceeded) {
            throw RpcFailure(RpcError.TOO_LARGE)
        } catch (_: IllegalArgumentException) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
    }
    return when (format) {
        HttpContentFormat.JSON -> try {
            RpcPayload(inflated?.decodeToString(throwOnInvalidSequence = true) ?: bytes.readRpcJson())
        } catch (_: CharacterCodingException) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
        HttpContentFormat.CBOR -> try {
            RpcPayload(CborJson.decode(inflated ?: bytes.readByteArray()))
        } catch (_: IllegalArgumentException) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
    }
}

/** 单段正文只在回调内读取有效范围。跨段 UTF-8 字符需要合并后统一校验。 */
@OptIn(UnsafeIoApi::class)
internal fun Buffer.readRpcJson(): String {
    if (size == 0L) return ""
    val length = size
    var text: String? = null
    UnsafeBufferOperations.readFromHead(this) { bytes, start, end ->
        if ((end - start).toLong() != length) return@readFromHead 0
        text = bytes.decodeToString(start, end, throwOnInvalidSequence = true)
        end - start
    }
    return text ?: readByteArray().decodeToString(throwOnInvalidSequence = true)
}
