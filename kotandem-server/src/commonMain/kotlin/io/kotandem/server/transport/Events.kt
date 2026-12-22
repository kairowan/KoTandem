package io.kotandem.server.transport

import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.ErrorBody
import io.kotandem.contract.error.BusinessException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.RequestIds
import io.kotandem.core.context.TenantId
import io.kotandem.core.context.withRequestContext
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.SubscriptionClosed
import io.kotandem.rpc.call.RpcRouter
import io.kotandem.rpc.protocol.SseCodec
import io.kotandem.rpc.protocol.SseEvent
import io.kotandem.sync.subscription.Delivery
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException

private const val SSE_HEARTBEAT_MILLIS = 3_000L
private const val SSE_POLL_MILLIS = 300L
private const val LAST_EVENT_ID_HEADER = "Last-Event-ID"

/**
 * 注册 `GET /events/{procedure}` 的 Server-Sent Events 出口。
 * 订阅语义、身份和游标与现有 WebSocket 订阅一致：Bearer 认证、`input` JSON 查询参数、
 * `after` 查询参数或 `Last-Event-ID` 续传；首帧用 `retry`，交付用 `event: delivery` 和 `id`，
 * 空闲时发送 `event: heartbeat`。断开或取消时走同一订阅准入与清理统计。
 */
internal fun Route.sseRoutes(
    router: RpcRouter,
    authenticate: suspend (String) -> Principal?,
    changes: ChangeSignal?,
    events: EventSink,
    accepting: StateFlow<Boolean>,
    admission: SubscriptionAdmission,
    maxRequestBytes: Int,
    tenantAccess: suspend (Principal, TenantId) -> Boolean,
) {
    get("/events/{procedure}") {
        call.serveEventStream(router, authenticate, changes, events, accepting, admission, maxRequestBytes, tenantAccess)
    }
}

private suspend fun ApplicationCall.serveEventStream(
    router: RpcRouter,
    authenticate: suspend (String) -> Principal?,
    changes: ChangeSignal?,
    events: EventSink,
    accepting: StateFlow<Boolean>,
    admission: SubscriptionAdmission,
    maxRequestBytes: Int,
    tenantAccess: suspend (Principal, TenantId) -> Boolean,
) {
    val started = TimeSource.Monotonic.markNow()
    val requestId = RequestIds.next()
    val traceId = RequestIds.nextTrace()
    var status = 200
    var emitted = 0L
    val name = parameters["procedure"].orEmpty()
    try {
        if (!accepting.value) throw RpcFailure(RpcError.UNAVAILABLE)
        val tenant = tenantIdentifier()
        val allowed = setOf("input", "after")
        if (request.queryParameters.names().any { it !in allowed }) throw RpcFailure(RpcError.INVALID_REQUEST)
        val inputText = request.queryParameters.getAll("input")?.singleOrNull()
            ?: throw RpcFailure(RpcError.INVALID_REQUEST)
        if (inputText.length > maxRequestBytes) throw RpcFailure(RpcError.TOO_LARGE)
        val input = try {
            requestJson.parseToJsonElement(inputText)
        } catch (_: SerializationException) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
        val queryAfter = parseEventCursor(request.queryParameters.getAll("after")?.singleOrNull())
        val headerAfter = parseEventCursor(request.headers.getAll(LAST_EVENT_ID_HEADER)?.singleOrNull())
        var cursor: Long? = headerAfter ?: queryAfter
        val credential = bearer()
        val principal = authenticate(credential) ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        if (tenant != null && !tenantAccess(principal, tenant)) throw RpcFailure(RpcError.FORBIDDEN)
        val requestContext = RequestContext(
            requestId = requestId,
            traceId = traceId,
            procedure = name,
            tenantId = tenant?.value,
        )
        withRequestContext(requestContext.withPrincipal(principal)) {
            router.enforceRateLimits(name)
            admission.execute(principal) {
            // 在写出流响应头前验证订阅、输入和当前游标；失败仍能返回真实的 HTTP 错误状态。
            router.next(name, principal, input, cursor)
            response.headers.append(HttpHeaders.CacheControl, "no-store")
            response.headers.append("X-Accel-Buffering", "no")
            respondBytesWriter(ContentType.parse("text/event-stream"), HttpStatusCode.OK) {
                val partition = changes?.partition(principal.subject) ?: 0
                try {
                    writeEvent(SseEvent(retryMillis = SseCodec.DEFAULT_RETRY_MILLIS))
                    var lastFrame = TimeSource.Monotonic.markNow()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val actor = authenticate(credential) ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
                        if (tenant != null && !tenantAccess(actor, tenant)) throw RpcFailure(RpcError.FORBIDDEN)
                        val wake = changes?.beforeQuery(partition)
                        val update = withRequestContext(requestContext.withPrincipal(actor)) {
                            router.authorize(name, actor)
                            router.next(name, actor, input, cursor)
                        }
                        if (update == null) {
                            val elapsed = lastFrame.elapsedNow().inWholeMilliseconds
                            val remaining = SSE_HEARTBEAT_MILLIS - elapsed
                            if (remaining > 0) {
                                if (wake == null) {
                                    delay(minOf(SSE_POLL_MILLIS, remaining))
                                } else {
                                    withTimeoutOrNull(minOf(SSE_POLL_MILLIS, remaining)) { wake.await() }
                                }
                                continue
                            }
                            writeEvent(SseEvent(event = "heartbeat", data = "{}"))
                            lastFrame = TimeSource.Monotonic.markNow()
                            continue
                        }
                        writeEvent(
                            SseEvent(
                                id = update.revision.toString(),
                                event = "delivery",
                                data = responseJson.encodeToString(Delivery.serializer(), update),
                            ),
                        )
                        emitted += 1
                        cursor = update.revision
                        lastFrame = TimeSource.Monotonic.markNow()
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    val public = when (failure) {
                        is RpcFailure -> failure.error.status to ErrorBody(failure.error.code, failure.fields)
                        is BusinessException ->
                            failure.businessError.status to ErrorBody(failure.businessError.code, failure.fields)
                        else -> RpcError.INTERNAL.status to ErrorBody(RpcError.INTERNAL.code)
                    }
                    status = public.first
                    writeEvent(
                        SseEvent(
                            event = "error",
                            data = responseJson.encodeToString(ErrorBody.serializer(), public.second),
                        ),
                    )
                }
            }
            }
        }
    } catch (cancel: CancellationException) {
        status = 499
        throw cancel
    } catch (failure: RpcFailure) {
        status = failure.error.status
        if (failure.error == RpcError.UNAUTHENTICATED) {
            response.headers.append(HttpHeaders.WWWAuthenticate, "Bearer")
        }
        respondErrorJson(HttpStatusCode.fromValue(status), failure.error.code)
    } catch (failure: BusinessException) {
        status = failure.businessError.status
        respondErrorJson(HttpStatusCode.fromValue(status), failure.businessError.code)
    } catch (_: Exception) {
        status = 500
        try {
            respondErrorJson(HttpStatusCode.InternalServerError, RpcError.INTERNAL.code)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // 响应可能已经提交给流式写端，断开后的写失败不再尝试第二个响应。
        }
    } finally {
        events.record(SubscriptionClosed(status, started.elapsedNow().inWholeMilliseconds, emitted, requestId, traceId))
    }
}

private suspend fun ByteWriteChannel.writeEvent(event: SseEvent) {
    writeStringUtf8(SseCodec.encode(event))
    flush()
}

private fun parseEventCursor(value: String?): Long? {
    if (value == null || value.isEmpty()) return null
    if (value.length > 18 || value.any { it !in '0'..'9' }) throw RpcFailure(RpcError.INVALID_REQUEST)
    return value.toLongOrNull() ?: throw RpcFailure(RpcError.INVALID_REQUEST)
}
