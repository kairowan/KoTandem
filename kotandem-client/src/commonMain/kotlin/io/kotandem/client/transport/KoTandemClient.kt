package io.kotandem.client.transport

import io.kotandem.client.session.ClientSession
import io.kotandem.client.session.isValidAccessToken
import io.kotandem.contract.codec.Procedure
import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.ErrorBody
import io.kotandem.contract.error.KoTandemException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.route.ParameterLocation
import io.kotandem.contract.route.ProcedureRoute
import io.kotandem.contract.route.RouteKind
import io.kotandem.contract.route.joinRoutePath
import io.kotandem.contract.validation.validateRequest
import io.kotandem.core.context.Deadline
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.RequestIds
import io.kotandem.core.context.requestContextOrNull
import io.kotandem.core.context.tenantContextOrNull
import io.kotandem.core.context.withRequestContext
import io.kotandem.rpc.call.RpcClient
import io.kotandem.rpc.protocol.CborJson
import io.kotandem.rpc.protocol.GzipLimitExceeded
import io.kotandem.rpc.protocol.HttpContentCoding
import io.kotandem.rpc.protocol.HttpContentFormat
import io.kotandem.rpc.protocol.HttpContentNegotiation
import io.kotandem.rpc.protocol.RpcBatchItem
import io.kotandem.rpc.protocol.RpcBatchProtocol
import io.kotandem.rpc.protocol.RpcBatchResponse
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.rpc.protocol.SseCodec
import io.kotandem.rpc.protocol.Traceparent
import io.kotandem.rpc.protocol.gzipAvailable
import io.kotandem.rpc.protocol.gzipDecode
import io.kotandem.rpc.protocol.gzipEncode
import io.kotandem.sync.delivery.resumeVersionedChanges
import io.kotandem.sync.delivery.resumeWithHeartbeat
import io.kotandem.sync.subscription.Ack
import io.kotandem.sync.subscription.Change
import io.kotandem.sync.subscription.Delivery
import io.kotandem.sync.subscription.Subscribe
import io.kotandem.sync.subscription.SubscriptionClient
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.prepareGet
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.encodeURLQueryComponent
import io.ktor.util.PlatformUtils
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.charsets.TooLongLineException
import io.ktor.websocket.Frame
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random
import kotlin.text.CharacterCodingException
import kotlin.time.TimeSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal const val MAX_MESSAGE_BYTES = 64 * 1024
private const val IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"
private const val LAST_EVENT_ID_HEADER = "Last-Event-ID"
private const val BATCH_PROCEDURE = "rpc.batch"

internal expect fun platformHttpClient(configure: HttpClientConfig<*>.() -> Unit): HttpClient

/**
 * Project Name: KoTandem
 * Class Name: KoTandemClient
 * Description: 复用 HTTP 连接并为每次调用获取凭证，由创建者在最后一次调用后关闭。
 *
 * 仅允许 HTTPS 或本机回环 HTTP，拒绝重定向，避免向其他目标转发凭证。
 * 每次逻辑调用共享一个真实时间期限，覆盖凭证获取、会话刷新、编码、插件、网络、退避和解码；
 * 超时返回 [ClientFailure] 的 `REQUEST_TIMEOUT`，外部取消保持取消语义。
 */
class KoTandemClient private constructor(
    baseUrl: String,
    shared: HttpClient?,
    config: ClientConfig,
    timeoutMillis: Long = config.timeouts.request.timeoutMillis(),
) : RpcClient, SubscriptionClient, AutoCloseable {
    companion object {
        /** 配置请求限额、超时与身份来源。可选的 [httpClient] 由调用方持有和关闭。 */
        fun create(
            baseUrl: String,
            httpClient: HttpClient? = null,
            configure: ClientConfig.() -> Unit,
        ): KoTandemClient = KoTandemClient(baseUrl, httpClient, ClientConfig().apply(configure).applyFeaturePlugins())
    }

    /** 使用当前平台的默认引擎，关闭时释放客户端及引擎。 */
    constructor(
        baseUrl: String,
        timeoutMillis: Long = 10_000,
        token: suspend () -> String? = { null },
    ) : this(baseUrl, null, ClientConfig().apply { token(token) }, timeoutMillis)

    /**
     * 复用 [httpClient] 的引擎与插件配置，关闭时只释放派生客户端。
     * 调用方负责最后关闭原客户端。仅传入受信任、不会重定向或重放写请求的配置。
     */
    constructor(
        baseUrl: String,
        httpClient: HttpClient,
        timeoutMillis: Long = 10_000,
        token: suspend () -> String? = { null },
    ) : this(baseUrl, httpClient, ClientConfig().apply { token(token) }, timeoutMillis)

    /**
     * 使用可轮换的会话。声明只读策略、列入 [retryableReads] 的只读调用，以及声明幂等策略并携带幂等键的调用，
     * 在明确的身份拒绝后可以刷新并重放；重放计入尝试上限。
     */
    constructor(
        baseUrl: String,
        session: ClientSession,
        retryableReads: Set<String> = emptySet(),
        timeoutMillis: Long = 10_000,
        httpClient: HttpClient? = null,
    ) : this(baseUrl, httpClient, ClientConfig().apply { session(session, retryableReads) }, timeoutMillis)

    private val calls = MutableStateFlow(ClientMetrics())
    private val subscriptions = MutableStateFlow(SubscriptionStatus())
    private val requestTimeoutMillis = timeoutMillis
    private val connectTimeoutMillis = config.timeouts.connect?.timeoutMillis()
    private val socketTimeoutMillis = config.timeouts.socket?.timeoutMillis()
    private val plugins = config.plugins.toList()

    /** 当前实例的累计调用指标，只包含计数与耗时。 */
    val metrics: StateFlow<ClientMetrics> = calls.asStateFlow()

    /** 各阶段的订阅数量和累计重连次数。读取状态不会主动建立连接。 */
    val connectionState: StateFlow<SubscriptionStatus> = subscriptions.asStateFlow()

    /** 文件传输入口：复用本实例的地址、身份、期限、请求关联与插件配置，不拥有额外资源。 */
    val fileTransfer: FileTransferClient by lazy { FileTransferClient(this) }

    private val idempotentMethods = config.idempotentMethods
    private val keyedMethods = config.keyedMethods
    private val maxAttempts = config.retries.maxAttempts.also { require(it in 1..10) }
    private val initialDelayMillis = config.retries.initialDelay.timeoutMillis().also { require(it <= 30_000) }
    private val session = config.session
    private val token: suspend () -> String? = config.provider ?: { session?.accessToken() }
    private val retryableReads = config.retryableReads
    private val maxResponseBytes = config.maxResponseBytes
    private val routePrefix = config.routePrefix
    private val defaultResponseCodec = config.defaultResponseCodec
    private val compression = config.compression
    private val contentFormat = config.contentFormat
    private val maxBatchItems = config.maxBatchItems
    private val validateRequests = config.validateRequests
    private val base = Url(baseUrl).also {
        require(it.protocol == URLProtocol.HTTPS ||
            (it.protocol == URLProtocol.HTTP && it.host == "127.0.0.1"))
        require(it.user == null && it.password == null && it.parameters.isEmpty() && it.fragment.isEmpty())
        require(timeoutMillis > 0)
        require(maxResponseBytes > 0) { "maxResponseBytes must be positive" }
    }.toString().trimEnd('/')
    private val http: HttpClient

    init {
        require(keyedMethods.none { it in retryableReads }) { "Keyed methods cannot be replayed as reads" }
        val connectMillis = connectTimeoutMillis
        val socketMillis = socketTimeoutMillis
        val configure: HttpClientConfig<*>.() -> Unit = {
            followRedirects = false
            expectSuccess = false
            install(WebSockets) {
                // OkHttp 和浏览器不支持设置帧上限，所有平台在解码前再检查完整消息。
                if (PlatformUtils.IS_NATIVE) maxFrameSize = minOf(maxFrameSize, MAX_MESSAGE_BYTES.toLong())
            }
            install(HttpTimeout) {
                requestTimeoutMillis = timeoutMillis
                if (connectMillis != null) connectTimeoutMillis = connectMillis
                if (socketMillis != null) socketTimeoutMillis = socketMillis
            }
        }
        http = shared?.config(configure) ?: platformHttpClient(configure)
    }

    private val multiplexed = MultiplexedSubscriptions(http, base.replaceFirst("http", "ws"))

    private suspend fun readCredential(): String? {
        val value = token() ?: return null
        if (!value.isValidAccessToken()) throw RpcFailure(RpcError.UNAUTHENTICATED)
        return value
    }

    override suspend fun <I, O> call(method: Procedure<I, O>, request: I): O =
        executeCall(method, request, idempotencyKey = null)

    /**
     * 使用固定幂等键调用。同一逻辑调用的网络重试和手工重试须复用该键与请求体；
     * 只有服务端已为该方法启用幂等时才发送请求头，否则服务端会拒绝。
     */
    suspend fun <I, O> call(method: Procedure<I, O>, request: I, idempotencyKey: String): O {
        require(isValidIdempotencyKey(idempotencyKey)) { "Invalid idempotency key" }
        return executeCall(method, request, idempotencyKey)
    }

    private suspend fun <I, O> executeCall(method: Procedure<I, O>, request: I, idempotencyKey: String?): O {
        val start = TimeSource.Monotonic.markNow()
        var failed = true
        var cancelled = false
        try {
            if (validateRequests) {
                val violations = validateRequest(method.policy.validator, request)
                if (violations.isNotEmpty()) throw RpcFailure(RpcError.INVALID_REQUEST, violations)
            }
            val parent = requestContextOrNull()
            val tenantId = tenantContextOrNull()?.tenantId?.value
            val timeout = requestTimeoutMillis.milliseconds
            val deadline = parent?.deadline?.cappedBy(timeout) ?: Deadline.after(timeout)
            val context = RequestContext(
                requestId = RequestIds.next(),
                traceId = parent?.traceId ?: RequestIds.nextTrace(),
                procedure = method.name,
                deadline = deadline,
                tenantId = tenantId,
            )
            val key = idempotencyKey ?: if (method.policy.idempotent) RequestIds.next() else null
            val result = enforceDeadline(deadline) {
                withRequestContext(context) { sendWithRetry(method, request, key) }
            }
            failed = false
            return result
        } catch (error: CancellationException) {
            cancelled = true
            throw error
        } finally {
            val duration = start.elapsedNow()
            calls.update {
                if (cancelled) it.copy(cancelled = it.cancelled + 1)
                else it.copy(
                    completed = it.completed + 1,
                    failed = it.failed + if (failed) 1 else 0,
                    lastDuration = duration,
                    totalDuration = it.totalDuration + duration,
                )
            }
        }
    }

    // 看门狗在真实调度器计时，避免虚拟时间测试提前触发期限；内部调用继承调用方上下文以保留虚拟退避。
    internal suspend fun <T> enforceDeadline(deadline: Deadline, block: suspend () -> T): T {
        if (deadline.expired) throw ClientFailure(ClientError.REQUEST_TIMEOUT)
        return coroutineScope {
            val timedOut = CompletableDeferred<Unit>()
            val work = async { block() }
            val watchdog = launch(Dispatchers.Default) {
                delay(deadline.remaining)
                timedOut.complete(Unit)
                work.cancel()
            }
            try {
                val result = work.await()
                if (timedOut.isCompleted || deadline.expired) throw ClientFailure(ClientError.REQUEST_TIMEOUT)
                result
            } catch (error: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (timedOut.isCompleted) throw ClientFailure(ClientError.REQUEST_TIMEOUT)
                throw error
            } finally {
                watchdog.cancel()
            }
        }
    }

    private suspend fun ensureBudget() {
        currentCoroutineContext().ensureActive()
        if (requestContextOrNull()?.deadline?.expired == true) throw ClientFailure(ClientError.REQUEST_TIMEOUT)
    }

    private suspend fun <I, O> sendWithRetry(method: Procedure<I, O>, request: I, idempotencyKey: String?): O {
        val retryNetwork = method.policy.readOnly || method.name in idempotentMethods ||
            (idempotencyKey != null && (method.policy.idempotent || method.name in keyedMethods))
        var canRefresh = session != null &&
            (method.policy.readOnly || method.policy.idempotent || method.name in retryableReads) &&
            (idempotencyKey == null || method.policy.idempotent)
        val limit = if (retryNetwork) maxAttempts else if (canRefresh) 2 else 1
        var credential = readCredential()
        ensureBudget()
        // 固定请求内容，避免退避期间调用方修改可变输入后重放不同的请求。
        val body = try {
            requestJson.encodeToString(method.input, request)
        } catch (error: SerializationException) {
            throw error.asClientFailure()
        }
        var backoff = initialDelayMillis
        var attempt = 1
        while (true) {
            ensureBudget()
            if (attempt > 1) calls.update { it.copy(retries = it.retries + 1) }
            try {
                return sendRequest(method, body, credential, idempotencyKey, attempt)
            } catch (failure: KoTandemException) {
                ensureBudget()
                if (attempt >= limit) throw failure
                if (canRefresh && session != null && failure is RpcFailure && failure.error == RpcError.UNAUTHENTICATED) {
                    canRefresh = false
                    credential = session.accessToken(credential)
                } else {
                    if (!retryNetwork || !failure.isTransient()) throw failure
                    delay(Random.nextLong(maxOf(1, backoff * 3 / 4), backoff + 1))
                    backoff = minOf(30_000, backoff * 2)
                    val next = readCredential()
                    // 令牌提供函数可能已切换账号，只有 ClientSession 能保证轮换前后主体一致。
                    if (session == null && next != credential) throw failure
                    credential = next
                }
                attempt++
            }
        }
    }

    private suspend fun <I, O> sendRequest(
        method: Procedure<I, O>,
        body: String,
        credential: String?,
        idempotencyKey: String?,
        attempt: Int,
    ): O = try {
        val httpCall = if (method.route.kind == RouteKind.HTTP) httpRequest(method.route, body) else null
        val verb = httpCall?.method ?: HttpMethod.Post
        val path = httpCall?.path ?: "/rpc/${method.name}"
        val urlPath = if (routePrefix.isEmpty() || httpCall == null) path else joinRoutePath(routePrefix, path)
        val payload: String? = if (httpCall == null) body else httpCall.body
        val response = performRequest(method.name, verb, urlPath, payload, credential, idempotencyKey, attempt)
        ensureBudget()
        val codec = method.policy.responseCodec ?: defaultResponseCodec
        if (response.status != 200) {
            val decoded = try {
                codec.decodeFailure(response.body, response.status)
            } catch (_: SerializationException) {
                null
            }
            ensureBudget()
            if (decoded != null) throw serverFailure(decoded.code, response.status, decoded.fields)
            throw RpcFailure(RpcError.UNKNOWN)
        }
        val result = responseJson.decodeFromJsonElement(method.output, codec.decodeSuccess(response.body))
        ensureBudget()
        result
    } catch (error: Exception) {
        throw error.asClientFailure()
    }

    /**
     * 发出一次经过插件链的 HTTP 请求，并读取有界正文。
     * 插件只看到稳定的方法名与请求上下文，不能改写身份或协议保留头；正文压缩和 CBOR 转换在此统一完成。
     */
    private suspend fun performRequest(
        procedure: String,
        verb: HttpMethod,
        path: String,
        payload: String?,
        credential: String?,
        idempotencyKey: String?,
        attempt: Int,
        extraHeaders: Map<String, String> = emptyMap(),
    ): ClientResponse {
        val context = checkNotNull(requestContextOrNull()) { "Missing request context" }
        val request = ClientRequest(context, procedure, attempt)
        extraHeaders.forEach { (name, value) -> request.extraHeaders[name] = value }
        val connect = connectTimeoutMillis
        val socket = socketTimeoutMillis
        var send: suspend () -> ClientResponse = {
            ensureBudget()
            // Ktor 的请求超时计时器继承请求协程的调度器，放到真实调度器避免虚拟时间提前触发。
            withContext(Dispatchers.Default) {
                ensureBudget()
                val remaining = context.deadline?.remainingMillis() ?: requestTimeoutMillis
                val traceparent = Traceparent.fromTraceId(context.traceId)
                http.prepareRequest(base + path) {
                    this.method = verb
                    if (credential != null) bearerAuth(credential)
                    if (idempotencyKey != null) header(IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                    header(RpcHeaders.REQUEST_ID, context.requestId)
                    header(RpcHeaders.TRACE_ID, context.traceId)
                    if (traceparent != null) header(RpcHeaders.TRACEPARENT, traceparent.format())
                    context.tenantId?.let { header(RpcHeaders.TENANT_ID, it) }
                    header(RpcHeaders.TIMEOUT_MILLIS, minOf(remaining, 86_400_000L).toString())
                    for ((name, value) in request.extraHeaders) header(name, value)
                    if (compression.acceptGzip && gzipAvailable) {
                        header(HttpHeaders.AcceptEncoding, HttpContentCoding.GZIP.headerValue)
                    }
                    if (contentFormat == HttpContentFormat.CBOR) {
                        header(HttpHeaders.Accept, HttpContentFormat.CBOR.mediaType)
                    }
                    if (payload != null) {
                        val json = payload.encodeToByteArray()
                        val wire = if (contentFormat == HttpContentFormat.CBOR) {
                            try {
                                CborJson.encode(responseJson.parseToJsonElement(payload))
                            } catch (error: IllegalArgumentException) {
                                throw ClientFailure(ClientError.SERIALIZATION, error)
                            }
                        } else {
                            json
                        }
                        val threshold = compression.requestGzipThreshold
                        val compressed = threshold != null && wire.size >= threshold && gzipAvailable
                        val bodyBytes = if (compressed) gzipEncode(wire) else null
                        if (bodyBytes != null) {
                            header(HttpHeaders.ContentEncoding, HttpContentCoding.GZIP.headerValue)
                        }
                        contentType(if (contentFormat == HttpContentFormat.CBOR) {
                            ContentType.parse(HttpContentFormat.CBOR.mediaType)
                        } else {
                            ContentType.Application.Json
                        })
                        setBody(bodyBytes ?: wire)
                    }
                    timeout {
                        requestTimeoutMillis = remaining
                        if (connect != null) connectTimeoutMillis = connect
                        if (socket != null) socketTimeoutMillis = socket
                    }
                }.execute { response ->
                    ClientResponse(response.status.value, response.readBoundedBody())
                }
            }
        }
        for (plugin in plugins.asReversed()) {
            val next = send
            send = { plugin.intercept(request, next) }
        }
        return send()
    }

    private suspend fun HttpResponse.readBoundedBody(): String {
        if ((contentLength() ?: 0) > maxResponseBytes) throw ClientFailure(ClientError.RESPONSE_TOO_LARGE)
        // 分块传输或缺少长度头时，多读一个字节区分恰好达到上限与超限。
        val channel = bodyAsChannel()
        val bytes = channel.readBuffer(maxResponseBytes.toLong() + 1)
        if (bytes.size > maxResponseBytes) throw ClientFailure(ClientError.RESPONSE_TOO_LARGE)
        channel.closedCause?.let { throw it }
        val raw = bytes.readByteArray()
        val decoded = when (val encodings = headers.getAll(HttpHeaders.ContentEncoding)) {
            null -> raw
            else -> {
                val single = encodings.singleOrNull() ?: throw ClientFailure(ClientError.UNSUPPORTED_ENCODING)
                when (HttpContentNegotiation.parseContentEncoding(single)) {
                    HttpContentCoding.IDENTITY -> raw
                    HttpContentCoding.GZIP -> try {
                        gzipDecode(raw, maxResponseBytes)
                    } catch (_: GzipLimitExceeded) {
                        throw ClientFailure(ClientError.RESPONSE_TOO_LARGE)
                    } catch (error: IllegalArgumentException) {
                        throw ClientFailure(ClientError.SERIALIZATION, error)
                    }
                    null -> throw ClientFailure(ClientError.UNSUPPORTED_ENCODING)
                }
            }
        }
        val contentType = headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
        if (contentType.equals(HttpContentFormat.CBOR.mediaType, ignoreCase = true)) {
            return try {
                CborJson.decode(decoded).toString()
            } catch (error: IllegalArgumentException) {
                throw ClientFailure(ClientError.SERIALIZATION, error)
            }
        }
        return try {
            decoded.decodeToString(throwOnInvalidSequence = true)
        } catch (error: CharacterCodingException) {
            throw ClientFailure(ClientError.SERIALIZATION, error)
        }
    }

    override fun <I, O> observe(method: Procedure<I, O>, request: I): Flow<O> =
        observeChanges(method, request).map { it.value }

    /**
     * 单订阅 WebSocket 从 [initialCursor] 后继续，保留每条变更的版本与快照标记。
     * 需要持久化进度时，在直接收集回调内保存数据和游标，返回后才会向服务端确认。
     */
    fun <I, O> observeChanges(
        method: Procedure<I, O>,
        request: I,
        initialCursor: Long? = null,
    ): Flow<Change<O>> = flow {
        val tenantId = tenantContextOrNull()?.tenantId
        var refreshed = false
        var reconnect: RpcFailure? = null
        val tracker = SubscriptionTracker(subscriptions)
        val updates = resumeVersionedChanges<O>(
            initialCursor = initialCursor,
            recoverable = { (it !is CharacterCodingException && it is IOException) || it === reconnect },
            onRetry = { tracker.moveTo(ConnectionState.RECONNECTING) },
        ) { after, heartbeatConfirmed ->
            flow {
                tracker.beginAttempt()
                val credential = readCredential() ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
                val start = Subscribe(credential, requestJson.encodeToJsonElement(method.input, request), after)
                val endpoint = base.replaceFirst("http", "ws")
                // Darwin 的 webSocket 回调在 IO 调度器执行，必须回到收集协程再交付数据并确认。
                val socket = http.webSocketSession("$endpoint/sync/${method.name}") {
                    if (tenantId != null) header(RpcHeaders.TENANT_ID, tenantId.value)
                }
                try {
                    socket.send(requestJson.encodeToString(start))
                    while (true) {
                        val message = withTimeoutOrNull(15_000) { socket.incoming.receiveSubscriptionFrame() }
                            ?: throw SocketTimeoutException("Subscription receive timeout")
                        if (message !is Frame.Text) throw RpcFailure(RpcError.UNKNOWN)
                        if (message.data.size > MAX_MESSAGE_BYTES) throw RpcFailure(RpcError.TOO_LARGE)
                        val frame = responseJson.decodeFromString<Delivery>(
                            message.data.decodeToString(throwOnInvalidSequence = true),
                        )
                        frame.error?.let { code ->
                            val failure = serverFailure(code)
                            if (failure is RpcFailure && session != null &&
                                failure.error == RpcError.UNAUTHENTICATED && !refreshed
                            ) {
                                socket.cancel()
                                session.accessToken(credential)
                                refreshed = true
                                reconnect = failure
                            }
                            throw failure
                        }
                        val revision = frame.revision
                        if (revision != null) {
                            val item = responseJson.decodeFromJsonElement(method.output, frame.value ?: JsonNull)
                            tracker.moveTo(ConnectionState.CONNECTED)
                            emit(Change(revision, item, frame.snapshot))
                        } else if (frame.value != null || frame.snapshot) {
                            throw RpcFailure(RpcError.UNKNOWN)
                        }
                        socket.send(requestJson.encodeToString(Ack(revision)))
                        refreshed = false
                        if (revision == null) {
                            tracker.moveTo(ConnectionState.CONNECTED)
                            heartbeatConfirmed()
                        }
                    }
                } finally {
                    socket.cancel()
                }
            }
        }

        try {
            emitAll(updates.catch { throw it.asClientFailure() })
        } finally {
            tracker.moveTo(ConnectionState.DISCONNECTED)
        }
    }

    /**
     * 显式选择共享 WebSocket：同一客户端上并行收集的多个 Flow 各用独立 id、游标和确认，
     * 单条订阅的错误或取消不会结束其他订阅。冷流语义与 [observe] 相同，每条 Flow 独立注册。
     * 连接断开时由每条 Flow 按最后交付给下游的游标重订阅，并沿用现有去重规则。
     * 这是新增入口，默认 [observe] 仍走单订阅端点。
     */
    fun <I, O> observeMultiplexed(method: Procedure<I, O>, request: I): Flow<O> = flow {
        val id = "m" + RequestIds.next()
        val tenantId = tenantContextOrNull()?.tenantId?.value
        val input = try {
            requestJson.encodeToJsonElement(method.input, request)
        } catch (error: SerializationException) {
            throw error.asClientFailure()
        }
        var refreshed = false
        var reconnect: RpcFailure? = null
        val tracker = SubscriptionTracker(subscriptions)
        val updates = resumeWithHeartbeat<O>(
            recoverable = { (it !is CharacterCodingException && it is IOException) || it === reconnect },
            onRetry = { tracker.moveTo(ConnectionState.RECONNECTING) },
        ) { after, heartbeatConfirmed ->
            flow {
                tracker.beginAttempt()
                val credential = readCredential() ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
                val attempt = multiplexed.subscribe(
                    id, method.name, input, after, credential, currentCoroutineContext(), tenantId,
                )
                try {
                    for (frame in attempt.deliveries) {
                        frame.error?.let { code ->
                            val failure = serverFailure(code)
                            if (failure is RpcFailure && session != null &&
                                failure.error == RpcError.UNAUTHENTICATED && !refreshed
                            ) {
                                session.accessToken(credential)
                                refreshed = true
                                reconnect = failure
                            }
                            throw failure
                        }
                        val revision = frame.revision
                        if (revision != null) {
                            val item = responseJson.decodeFromJsonElement(method.output, frame.value ?: JsonNull)
                            tracker.moveTo(ConnectionState.CONNECTED)
                            emit(Change(revision, item, frame.snapshot))
                        } else if (frame.value != null || frame.snapshot) {
                            throw RpcFailure(RpcError.UNKNOWN)
                        }
                        multiplexed.acknowledge(attempt, revision)
                        refreshed = false
                        if (revision == null) {
                            tracker.moveTo(ConnectionState.CONNECTED)
                            heartbeatConfirmed()
                        }
                    }
                    throw IOException("Subscription disconnected")
                } finally {
                    withContext(NonCancellable) { multiplexed.unsubscribe(attempt) }
                }
            }
        }

        try {
            emitAll(updates.catch { throw it.asClientFailure() })
        } finally {
            tracker.moveTo(ConnectionState.DISCONNECTED)
        }
    }

    /**
     * 发送已按过程名编码的批量调用，保持服务端结果顺序并返回原始 JSON 结果。
     * 整批共享一个期限、追踪上下文和凭证；写请求不自动重试，超出配置或客户端上限返回稳定错误。
     */
    suspend fun callBatch(items: List<RpcBatchItem>): RpcBatchResponse {
        if (items.size > maxBatchItems) throw ClientFailure(ClientError.BATCH_TOO_LARGE)
        val body = try {
            responseJson.encodeToString(ListSerializer(RpcBatchItem.serializer()), items)
        } catch (error: SerializationException) {
            throw error.asClientFailure()
        }
        val start = TimeSource.Monotonic.markNow()
        var failed = true
        var cancelled = false
        try {
            val parent = requestContextOrNull()
            val tenantId = tenantContextOrNull()?.tenantId?.value
            val timeout = requestTimeoutMillis.milliseconds
            val deadline = parent?.deadline?.cappedBy(timeout) ?: Deadline.after(timeout)
            val context = RequestContext(
                requestId = RequestIds.next(),
                traceId = parent?.traceId ?: RequestIds.nextTrace(),
                procedure = BATCH_PROCEDURE,
                deadline = deadline,
                tenantId = tenantId,
            )
            val result = enforceDeadline(deadline) {
                withRequestContext(context) {
                    val credential = readCredential()
                    val response = try {
                        performRequest(
                            BATCH_PROCEDURE, HttpMethod.Post, RpcBatchProtocol.PATH, body, credential, null, 1,
                        )
                    } catch (error: Exception) {
                        throw error.asClientFailure()
                    }
                    ensureBudget()
                    if (response.status != 200) {
                        val decoded = try {
                            responseJson.decodeFromString<ErrorBody>(response.body)
                        } catch (_: SerializationException) {
                            null
                        } catch (_: IllegalArgumentException) {
                            null
                        }
                        ensureBudget()
                        if (decoded != null) throw serverFailure(decoded.code, response.status, decoded.fields)
                        throw RpcFailure(RpcError.UNKNOWN)
                    }
                    val batch = try {
                        responseJson.decodeFromString<RpcBatchResponse>(response.body)
                    } catch (error: SerializationException) {
                        throw ClientFailure(ClientError.SERIALIZATION, error)
                    } catch (error: IllegalArgumentException) {
                        throw ClientFailure(ClientError.SERIALIZATION, error)
                    }
                    if (batch.results.size != items.size) throw ClientFailure(ClientError.SERIALIZATION)
                    batch
                }
            }
            failed = false
            return result
        } catch (error: CancellationException) {
            cancelled = true
            throw error
        } finally {
            val duration = start.elapsedNow()
            calls.update {
                if (cancelled) it.copy(cancelled = it.cancelled + 1)
                else it.copy(
                    completed = it.completed + 1,
                    failed = it.failed + if (failed) 1 else 0,
                    lastDuration = duration,
                    totalDuration = it.totalDuration + duration,
                )
            }
        }
    }

    /**
     * 对同一过程批量调用多个输入并按输出类型解析每项结果；单项业务或协议失败出现在对应
     * [BatchCallResult.failure] 中而不中断其他项。幂等键列表省略时全部为空。
     */
    suspend fun <I, O> callBatch(
        method: Procedure<I, O>,
        requests: List<I>,
        idempotencyKeys: List<String?>? = null,
    ): List<BatchCallResult<O>> {
        require(idempotencyKeys == null || idempotencyKeys.size == requests.size) {
            "Idempotency keys must match batch size"
        }
        val items = requests.mapIndexed { index, input ->
            val key = idempotencyKeys?.get(index)
            if (key != null) require(isValidIdempotencyKey(key)) { "Invalid idempotency key" }
            val body = try {
                requestJson.encodeToJsonElement(method.input, input)
            } catch (error: SerializationException) {
                throw error.asClientFailure()
            }
            RpcBatchItem(procedure = method.name, body = body, idempotencyKey = key)
        }
        val response = callBatch(items)
        return response.results.mapIndexed { index, result ->
            val id = items[index].id
            val error = result.error
            if (error != null || result.status != 200) {
                val failure = if (error != null) {
                    serverFailure(error.code, result.status, error.fields)
                } else {
                    RpcFailure(RpcError.UNKNOWN)
                }
                BatchCallResult<O>(
                    id = id,
                    status = result.status,
                    value = null,
                    failure = failure,
                    replayed = result.replayed,
                )
            } else {
                val element = result.body
                if (element == null) {
                    BatchCallResult<O>(
                        id = id,
                        status = result.status,
                        value = null,
                        failure = RpcFailure(RpcError.UNKNOWN),
                        replayed = result.replayed,
                    )
                } else {
                    try {
                        BatchCallResult(
                            id = id,
                            status = result.status,
                            value = responseJson.decodeFromJsonElement(method.output, element),
                            failure = null,
                            replayed = result.replayed,
                        )
                    } catch (decode: SerializationException) {
                        BatchCallResult<O>(
                            id = id,
                            status = result.status,
                            value = null,
                            failure = ClientFailure(ClientError.SERIALIZATION, decode),
                            replayed = result.replayed,
                        )
                    } catch (decode: IllegalArgumentException) {
                        BatchCallResult<O>(
                            id = id,
                            status = result.status,
                            value = null,
                            failure = ClientFailure(ClientError.SERIALIZATION, decode),
                            replayed = result.replayed,
                        )
                    }
                }
            }
        }
    }

    /**
     * 通过 `GET /events/{procedure}` 读取 Server-Sent Events 订阅，冷流每次收集独立连接。
     * 断线后以最后交付版本重连并携带 `Last-Event-ID`，服务端 retry 指令与 [SseOptions] 控制退避；
     * 外层 RequestContext 的期限存在时作为总预算，否则由 [SseOptions.readTimeout] 检查读空闲。
     */
    fun <I, O> observeEvents(
        method: Procedure<I, O>,
        request: I,
        options: SseOptions = SseOptions(),
    ): Flow<O> = channelFlow {
        require(options.readTimeout.isPositive() && options.readTimeout.isFinite()) { "Invalid SSE read timeout" }
        require(options.maxReconnects in 0..10) { "Invalid SSE reconnect limit" }
        require(
            options.initialReconnectDelay >= Duration.ZERO && options.initialReconnectDelay.isFinite(),
        ) { "Invalid SSE reconnect delay" }
        val parent = requestContextOrNull()
        val tenantId = tenantContextOrNull()?.tenantId?.value
        val encodedInput = try {
            requestJson.encodeToString(method.input, request)
        } catch (error: SerializationException) {
            throw error.asClientFailure()
        }
        var cursor: Long? = null
        var serverRetryMillis: Long? = null
        var failures = 0
        var credential: String = readCredential() ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        var refreshed = false
        while (true) {
            val deadline = parent?.deadline
            if (deadline?.expired == true) throw ClientFailure(ClientError.REQUEST_TIMEOUT)
            val requestContext = RequestContext(
                requestId = RequestIds.next(),
                traceId = parent?.traceId ?: RequestIds.nextTrace(),
                procedure = method.name,
                deadline = deadline,
                tenantId = tenantId,
            )
            try {
                withRequestContext(requestContext) {
                    val path = buildString {
                        append("/events/").append(method.name).append("?input=")
                        append(encodedInput.encodeURLQueryComponent())
                        cursor?.let { append("&after=").append(it) }
                    }
                    val connectTimeout = connectTimeoutMillis
                    http.prepareGet(base + path) {
                        bearerAuth(credential)
                        header(HttpHeaders.Accept, "text/event-stream")
                        header(RpcHeaders.REQUEST_ID, requestContext.requestId)
                        header(RpcHeaders.TRACE_ID, requestContext.traceId)
                        Traceparent.fromTraceId(requestContext.traceId)?.let {
                            header(RpcHeaders.TRACEPARENT, it.format())
                        }
                        tenantId?.let { header(RpcHeaders.TENANT_ID, it) }
                        cursor?.let { header(LAST_EVENT_ID_HEADER, it.toString()) }
                        timeout {
                            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                            if (connectTimeout != null) connectTimeoutMillis = connectTimeout
                            socketTimeoutMillis = options.readTimeout.inWholeMilliseconds
                        }
                    }.execute { response ->
                        if (response.status.value != 200) {
                            val text = response.readBoundedBody()
                            val decoded = try {
                                responseJson.decodeFromString<ErrorBody>(text)
                            } catch (_: SerializationException) {
                                null
                            } catch (_: IllegalArgumentException) {
                                null
                            }
                            if (decoded != null) throw serverFailure(decoded.code, response.status.value, decoded.fields)
                            throw RpcFailure(RpcError.UNKNOWN)
                        }
                        val contentType = response.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
                        if (!contentType.equals("text/event-stream", ignoreCase = true)) {
                            throw ClientFailure(ClientError.SERIALIZATION)
                        }
                        val channel = response.bodyAsChannel()
                        val parser = SseCodec.parser()
                        while (true) {
                            if (deadline?.expired == true) throw ClientFailure(ClientError.REQUEST_TIMEOUT)
                            val line = withTimeoutOrNull(options.readTimeout.inWholeMilliseconds) {
                                try {
                                    channel.readLineStrict(limit = (SseCodec.MAX_LINE_LENGTH + 1).toLong())
                                } catch (_: TooLongLineException) {
                                    throw ClientFailure(ClientError.SERIALIZATION)
                                }
                            } ?: throw SocketTimeoutException("SSE read timeout")
                            val event = try {
                                parser.feed(line)
                            } catch (_: IllegalArgumentException) {
                                throw ClientFailure(ClientError.SERIALIZATION)
                            } ?: continue
                            event.retryMillis?.let { serverRetryMillis = it }
                            when (event.event) {
                                "delivery" -> {
                                    val data = event.data ?: throw ClientFailure(ClientError.SERIALIZATION)
                                    val delivery = try {
                                        responseJson.decodeFromString<Delivery>(data)
                                    } catch (error: SerializationException) {
                                        throw ClientFailure(ClientError.SERIALIZATION, error)
                                    } catch (error: IllegalArgumentException) {
                                        throw ClientFailure(ClientError.SERIALIZATION, error)
                                    }
                                    delivery.error?.let { code ->
                                        throw serverFailure(code)
                                    }
                                    val revision = delivery.revision
                                    if (revision == null) {
                                        if (delivery.value != null || delivery.snapshot) {
                                            throw RpcFailure(RpcError.UNKNOWN)
                                        }
                                        failures = 0
                                        refreshed = false
                                        continue
                                    }
                                    val value = try {
                                        responseJson.decodeFromJsonElement(method.output, delivery.value ?: JsonNull)
                                    } catch (error: SerializationException) {
                                        throw error.asClientFailure()
                                    }
                                    send(value)
                                    cursor = revision
                                    failures = 0
                                    refreshed = false
                                }
                                "heartbeat" -> {
                                    failures = 0
                                    refreshed = false
                                }
                                "error" -> {
                                    val data = event.data ?: throw ClientFailure(ClientError.SERIALIZATION)
                                    val body = try {
                                        responseJson.decodeFromString<ErrorBody>(data)
                                    } catch (_: SerializationException) {
                                        null
                                    } catch (_: IllegalArgumentException) {
                                        null
                                    }
                                    if (body != null) throw serverFailure(body.code, null, body.fields)
                                    throw RpcFailure(RpcError.UNKNOWN)
                                }
                                else -> Unit
                            }
                        }
                    }
                }
                throw IOException("SSE stream ended")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val failure = error.asClientFailure()
                if (failure is RpcFailure && failure.error == RpcError.UNAUTHENTICATED &&
                    session != null && !refreshed
                ) {
                    refreshed = true
                    credential = session.accessToken(credential)
                    continue
                }
                val recoverable = failure is ClientFailure &&
                    (failure.error == ClientError.NETWORK || failure.error == ClientError.SOCKET_TIMEOUT)
                if (!recoverable || failures >= options.maxReconnects) throw failure
                failures += 1
                val delayMillis = serverRetryMillis ?: options.initialReconnectDelay.inWholeMilliseconds
                delay(delayMillis.coerceAtLeast(0))
            }
        }
    }

    override fun close() {
        multiplexed.close()
        http.close()
    }

    internal val fileBaseUrl: String get() = base
    internal val fileHttpClient: HttpClient get() = http
    internal val filePlugins: List<ClientPlugin> get() = plugins
    internal val fileSession: ClientSession? get() = session
    internal val fileRequestTimeoutMillis: Long get() = requestTimeoutMillis
    internal val fileConnectTimeoutMillis: Long? get() = connectTimeoutMillis
    internal val fileSocketTimeoutMillis: Long? get() = socketTimeoutMillis
    internal val fileMaxResponseBytes: Int get() = maxResponseBytes
    internal val fileMaxAttempts: Int get() = maxAttempts

    internal suspend fun fileCredential(): String? = readCredential()
}

/** 一次 HTTP 路由调用所需的方法、路径和可选请求体，不含身份与追踪头。 */
private class HttpRequestSpec(val method: HttpMethod, val path: String, val body: String?)

private fun httpRequest(route: ProcedureRoute, body: String): HttpRequestSpec {
    val input = requestJson.parseToJsonElement(body) as? JsonObject
        ?: throw SerializationException("HTTP request payload must be a JSON object")
    val path = Regex("\\{([A-Za-z][A-Za-z0-9_]*)}").replace(route.path) { match ->
        val name = match.groupValues[1]
        val parameter = route.parameters.firstOrNull {
            it.location == ParameterLocation.PATH && it.name == name
        } ?: throw SerializationException("Missing path parameter $name")
        input[parameter.field]?.let(::scalar)?.encodeURLPathPart()
            ?: throw SerializationException("Missing path parameter $name")
    }
    val query = mutableListOf<String>()
    for (parameter in route.parameters.filter { it.location == ParameterLocation.QUERY }) {
        val element = input[parameter.field] ?: continue
        if (element is JsonNull) continue
        val values = if (element is JsonArray) element else listOf(element)
        for (value in values) {
            if (value is JsonNull) continue
            query += parameter.name.encodeURLQueryComponent() + "=" + scalar(value).encodeURLQueryComponent()
        }
    }
    val bodyParameter = route.parameters.firstOrNull { it.location == ParameterLocation.BODY }
    val payload = bodyParameter?.let { (input[it.field] ?: JsonNull).toString() }
    val suffix = if (query.isEmpty()) "" else "?" + query.joinToString("&")
    return HttpRequestSpec(HttpMethod.parse(route.method.name), path + suffix, payload)
}

private fun scalar(element: JsonElement): String = (element as? JsonPrimitive)
    ?.takeUnless { it is JsonNull }
    ?.content
    ?: throw SerializationException("HTTP path and query parameters must be scalar values")

/** 批量调用的单项结果；成功值按过程输出类型解码，失败保留稳定异常而不中断其他项。 */
class BatchCallResult<T> internal constructor(
    val id: String?,
    val status: Int,
    val value: T?,
    val failure: KoTandemException?,
    val replayed: Boolean,
)

/** Darwin 远端断开时可能取消入站通道。收集协程仍活动时按断线恢复，调用方取消则原样传播。 */
internal suspend fun ReceiveChannel<Frame>.receiveSubscriptionFrame(): Frame {
    val result = receiveCatching()
    val cause = result.exceptionOrNull()
    if (cause != null && cause !is CancellationException) throw cause
    currentCoroutineContext().ensureActive()
    return result.getOrNull() ?: throw IOException("Subscription disconnected")
}
