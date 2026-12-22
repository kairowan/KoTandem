package io.kotandem.server.transport

import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.ErrorBody
import io.kotandem.contract.error.BusinessException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.response.RawResponseCodec
import io.kotandem.contract.response.ResponseCodec
import io.kotandem.contract.response.ResponseContext
import io.kotandem.core.context.Principal
import io.kotandem.core.context.TenantId
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.RequestIds
import io.kotandem.core.context.withRequestContext
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.rpc.call.RpcInterceptor
import io.kotandem.rpc.call.RpcResponse
import io.kotandem.rpc.call.RpcRouter
import io.kotandem.rpc.call.runInterceptors
import io.kotandem.rpc.protocol.RpcBatchItemResult
import io.kotandem.rpc.protocol.RpcBatchProtocol
import io.kotandem.rpc.protocol.RpcBatchResponse
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.rpc.protocol.Traceparent
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock
import kotlin.time.TimeSource

/**
 * Project Name: KoTandem
 * Class Name: ParsedBatchItem
 * Description: 已通过结构校验的批量项，正文保持原始 JSON 并进入与单次调用相同的分派链。
 */
private class ParsedBatchItem(
    val id: String?,
    val procedure: String,
    val body: String,
    val idempotencyKey: String?,
)

/**
 * 处理 `POST /rpc/batch`。数组元素按顺序串行执行，共享批次请求的期限、租户、追踪与身份头；
 * 每项独立完成认证、路由、限流、幂等和拦截器检查，失败只影响该项结果并保留原有位置。
 * 整个请求体仍受 `maxRequestBytes` 限制，数组长度受 `ServerLimits.maxBatchItems` 限制。
 */
internal suspend fun ApplicationCall.handleBatch(
    router: RpcRouter,
    authenticate: suspend (String) -> Principal?,
    accepting: StateFlow<Boolean>,
    admission: RequestAdmission,
    limits: ServerLimits,
    maxRequestBytes: Int,
    compression: HttpCompression,
    idempotency: IdempotencyStore?,
    effectiveIdempotent: Set<String>,
    interceptors: List<RpcInterceptor>,
    mapFailure: (Throwable) -> RpcError?,
    defaultResponseCodec: ResponseCodec,
    events: EventSink,
    onCompleted: (Int, Long) -> Unit,
    onTrace: (RpcTrace) -> Unit,
    tenantAccess: suspend (Principal, TenantId) -> Boolean,
) {
    var requestId = RequestIds.next()
    var traceId = RequestIds.nextTrace()
    var status = 200
    var errorBody: ErrorBody? = null
    var receivedTraceparent: Traceparent? = null
    val raw = try {
        if (!accepting.value) throw RpcFailure(RpcError.UNAVAILABLE)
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
        val deadline = deadline(limits.requestTimeout)
        val text = readRequest(maxRequestBytes, compression, allowCbor = true)
        val root = try {
            responseJson.parseToJsonElement(text)
        } catch (_: SerializationException) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
        val items = root as? JsonArray ?: throw RpcFailure(RpcError.INVALID_REQUEST)
        if (items.size > limits.maxBatchItems) throw RpcFailure(RpcError.TOO_LARGE)

        var credentialLoaded = false
        var credential: String = ""
        var principalLoaded = false
        var cachedPrincipal: Principal? = null

        suspend fun principalFor(name: String, initial: RequestContext): Principal? {
            if (router.isPublic(name)) return null
            if (!principalLoaded) {
                if (!credentialLoaded) {
                    credential = bearer()
                    credentialLoaded = true
                }
                cachedPrincipal = withRequestContext(initial) { authenticate(credential) }
                principalLoaded = true
            }
            return cachedPrincipal ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        }

        val results = ArrayList<RpcBatchItemResult>(items.size)
        for (element in items) {
            val parsed = parseBatchItem(element)
            if (parsed == null) {
                results += RpcBatchItemResult(
                    id = batchItemId(element),
                    status = RpcError.INVALID_REQUEST.status,
                    error = ErrorBody(RpcError.INVALID_REQUEST.code),
                )
                continue
            }
            val name = parsed.procedure
            val itemStart = TimeSource.Monotonic.markNow()
            val itemRequestId = RequestIds.next()
            var itemStatus = 200
            var itemError: ErrorBody? = null
            var replayed = false
            val itemRaw = try {
                val initial = RequestContext(itemRequestId, traceId, null, name, deadline, tenantId)
                val response = withTimeoutOrNull(deadline.remaining.inWholeMilliseconds) {
                    admission.execute(deadline, name) {
                        if (!accepting.value) throw RpcFailure(RpcError.UNAVAILABLE)
                        val actor = principalFor(name, initial)
                        val context = initial.withPrincipal(actor)
                        router.requireCallable(name, actor)
                        if (tenant != null && actor != null && !tenantAccess(actor, tenant)) {
                            throw RpcFailure(RpcError.FORBIDDEN)
                        }
                        router.enforceRateLimits(name)
                        withRequestContext(context) {
                            val key = parsed.idempotencyKey
                            val keyed = name in effectiveIdempotent
                            if (key != null && !keyed) throw RpcFailure(RpcError.INVALID_REQUEST)
                            if (key == null && keyed) throw RpcFailure(RpcError.INVALID_REQUEST)
                            if (keyed) router.authorize(name, actor)
                            var replayedNow = false
                            val body = runInterceptors(interceptors + router.groupInterceptors(name), context) {
                                if (key == null) {
                                    RpcResponse(router.dispatch(name, actor, parsed.body))
                                } else {
                                    val store = checkNotNull(idempotency)
                                    val principal = actor ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
                                    val completed = store.execute(
                                        IdempotencyRequest(name, principal.subject, key, tenantId), parsed.body,
                                    ) { router.dispatch(name, actor, parsed.body) }
                                    replayedNow = completed.replayed
                                    RpcResponse(completed.body)
                                }
                            }
                            replayed = replayedNow
                            body.body
                        }
                    }
                } ?: throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
                response
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: RpcFailure) {
                itemStatus = failure.error.status
                itemError = ErrorBody(failure.error.code, failure.fields)
                responseJson.encodeToString(ErrorBody.serializer(), checkNotNull(itemError))
            } catch (failure: Exception) {
                if (failure is BusinessException) {
                    itemStatus = failure.businessError.status
                    itemError = ErrorBody(failure.businessError.code, failure.fields)
                } else {
                    val public = mapFailure(failure)
                    val selected = public ?: RpcError.INTERNAL
                    itemStatus = public?.status ?: 500
                    itemError = ErrorBody(selected.code)
                }
                responseJson.encodeToString(ErrorBody.serializer(), checkNotNull(itemError))
            }
            val codec = router.responseCodec(name) ?: defaultResponseCodec
            val encoded = if (codec === RawResponseCodec) itemRaw else {
                val responseContext = ResponseContext(itemRequestId, Clock.System.now().toEpochMilliseconds(), name)
                try {
                    if (itemStatus == 200) {
                        codec.encodeSuccess(responseJson.parseToJsonElement(itemRaw), responseContext)
                    } else {
                        codec.encodeFailure(checkNotNull(itemError), responseContext)
                    }
                } catch (_: Exception) {
                    itemStatus = 500
                    itemError = ErrorBody(RpcError.INTERNAL.code)
                    responseJson.encodeToString(ErrorBody.serializer(), checkNotNull(itemError))
                }
            }
            val bodyElement = if (itemStatus == 200) {
                try {
                    responseJson.parseToJsonElement(encoded)
                } catch (_: SerializationException) {
                    itemStatus = 500
                    itemError = ErrorBody(RpcError.INTERNAL.code)
                    null
                }
            } else {
                null
            }
            results += RpcBatchItemResult(
                id = parsed.id,
                status = itemStatus,
                body = bodyElement,
                error = itemError,
                replayed = replayed,
            )
            val duration = itemStart.elapsedNow().inWholeMilliseconds
            events.record(RpcCompleted(itemStatus, duration, itemRequestId, traceId, name))
            onCompleted(itemStatus, duration)
            onTrace(
                RpcTrace(
                    requestId = itemRequestId,
                    traceId = traceId,
                    spanId = Traceparent.generate().parentId,
                    parentSpanId = receivedTraceparent?.parentId,
                    sampled = receivedTraceparent?.sampled ?: true,
                    procedure = name,
                    status = itemStatus,
                    durationMillis = duration,
                ),
            )
        }
        responseJson.encodeToString(RpcBatchResponse.serializer(), RpcBatchResponse(results))
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: RpcFailure) {
        status = failure.error.status
        errorBody = ErrorBody(failure.error.code, failure.fields)
        responseJson.encodeToString(ErrorBody.serializer(), checkNotNull(errorBody))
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
        responseJson.encodeToString(ErrorBody.serializer(), checkNotNull(errorBody))
    }
    response.headers.append(HttpHeaders.CacheControl, "no-store")
    response.headers.append(RpcHeaders.REQUEST_ID, requestId)
    response.headers.append(RpcHeaders.TRACE_ID, traceId)
    respondRpcJson(raw, status, compression)
}

private fun parseBatchItem(element: JsonElement): ParsedBatchItem? {
    val obj = element as? JsonObject ?: return null
    if (obj.keys.any { it !in BATCH_ITEM_KEYS }) return null
    val procedure = (obj["procedure"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    if (procedure.length !in 1..128 || procedure.any(Char::isISOControl)) return null
    val body = obj["body"] ?: return null
    val id = obj["id"]?.let { value ->
        val primitive = value as? JsonPrimitive ?: return null
        if (!primitive.isString || !RpcBatchProtocol.isValidId(primitive.content)) return null
        primitive.content
    }
    val key = obj["idempotencyKey"]?.let { value ->
        val primitive = value as? JsonPrimitive ?: return null
        if (!primitive.isString || !isValidIdempotencyKey(primitive.content)) return null
        primitive.content
    }
    return ParsedBatchItem(id, procedure, body.toString(), key)
}

private fun batchItemId(element: JsonElement): String? {
    val value = (element as? JsonObject)?.get("id") as? JsonPrimitive ?: return null
    if (!value.isString) return null
    return value.content.takeIf(RpcBatchProtocol::isValidId)
}

private val BATCH_ITEM_KEYS = setOf("procedure", "body", "id", "idempotencyKey")
