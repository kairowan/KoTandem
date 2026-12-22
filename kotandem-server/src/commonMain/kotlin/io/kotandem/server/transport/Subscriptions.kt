package io.kotandem.server.transport

import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.error.BusinessException
import io.kotandem.core.context.Deadline
import io.kotandem.core.context.Principal
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.RequestIds
import io.kotandem.core.context.TenantId
import io.kotandem.core.context.withRequestContext
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.SubscriptionClosed
import io.kotandem.rpc.call.RpcRouter
import io.kotandem.sync.subscription.Ack
import io.kotandem.sync.subscription.Delivery
import io.kotandem.sync.subscription.Subscribe
import io.kotandem.sync.subscription.SubscriptionIds
import io.kotandem.sync.subscription.Unsubscribe
import io.ktor.server.routing.Route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.send
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.text.CharacterCodingException

private const val SUBSCRIPTION_HEARTBEAT_MILLIS = 3_000L
private const val SUBSCRIPTION_FRAME_TIMEOUT_MILLIS = 15_000L
private const val SUBSCRIPTION_POLL_MILLIS = 300L
private const val MULTIPLEX_OUTBOUND_CAPACITY = 64

private suspend fun requireTenantAccess(
    tenant: TenantId?,
    actor: Principal,
    access: suspend (Principal, TenantId) -> Boolean,
) {
    if (tenant != null && !access(actor, tenant)) throw RpcFailure(RpcError.FORBIDDEN)
}

internal fun Route.subscriptions(
    router: RpcRouter,
    authenticate: suspend (String) -> Principal?,
    changes: ChangeSignal?,
    events: EventSink,
    accepting: StateFlow<Boolean>,
    admission: SubscriptionAdmission,
    limits: ServerLimits,
    tenantAccess: suspend (Principal, TenantId) -> Boolean,
) {
    // 共享端点是常量路径，先注册并依赖 Ktor 的常量段优先级，避免落入 {procedure}。
    webSocket("/sync/multiplex") {
        multiplexedSubscriptions(router, authenticate, changes, events, accepting, admission, limits, tenantAccess)
    }
    webSocket("/sync/{procedure}") {
        singleSubscription(router, authenticate, changes, events, accepting, admission, limits, tenantAccess)
    }
}

/** 旧协议：一条连接只承载一个订阅，首帧和 ACK 共用 15 秒期限，空闲 3 秒发送心跳。 */
private suspend fun DefaultWebSocketServerSession.singleSubscription(
    router: RpcRouter,
    authenticate: suspend (String) -> Principal?,
    changes: ChangeSignal?,
    events: EventSink,
    accepting: StateFlow<Boolean>,
    admission: SubscriptionAdmission,
    limits: ServerLimits,
    tenantAccess: suspend (Principal, TenantId) -> Boolean,
) {
    val started = TimeSource.Monotonic.markNow()
    val requestId = RequestIds.next()
    val traceId = RequestIds.nextTrace()
    var status = 200
    var acknowledged = 0L
    try {
        if (!accepting.value) throw RpcFailure(RpcError.UNAVAILABLE)
        if (!call.request.queryParameters.isEmpty()) throw RpcFailure(RpcError.INVALID_REQUEST)
        val name = call.parameters["procedure"].orEmpty()
        val tenant = call.tenantIdentifier()
        val tenantId = tenant?.value
        val start = receiveMessage<Subscribe> { status = 408 } ?: return
        // 旧端点拒绝共享协议字段，避免同一条连接出现两种确认语义。
        if (start.id != null || start.procedure != null) throw RpcFailure(RpcError.INVALID_REQUEST)
        val auth = SubscriptionAuthenticator(authenticate, limits, requestId, traceId, tenantId)
        val original = auth.authenticate(start.token, name)
        requireTenantAccess(tenant, original, tenantAccess)
        router.enforceRateLimits(name)
        val partition = changes?.partition(original.subject) ?: 0
        admission.execute(original) {
            var cursor = start.after
            var lastFrame = started
            while (true) {
                // 先保存等待句柄再读库，提交发生在读库和挂起之间时也能立即补读。
                val wake = changes?.beforeQuery(partition)
                val actor = auth.verify(original, start.token, name)
                requireTenantAccess(tenant, actor, tenantAccess)
                val update = querySubscription(
                    router, limits, requestId, traceId, name, start.input, actor, cursor, tenantId,
                )
                val remaining = SUBSCRIPTION_HEARTBEAT_MILLIS - lastFrame.elapsedNow().inWholeMilliseconds
                if (update == null && remaining > 0) {
                    val wait = if (wake == null) minOf(SUBSCRIPTION_POLL_MILLIS, remaining) else remaining
                    val closed = withTimeoutOrNull(wait) {
                        select {
                            incoming.onReceiveCatching {
                                if (!it.isClosed) throw RpcFailure(RpcError.INVALID_REQUEST)
                                true
                            }
                            if (wake != null) wake.onAwait { false }
                        }
                    }
                    if (closed == true) break
                    continue
                }
                // 等待客户端确认前已归还查询连接。写入可能与注销并发，发送前重新认证、复核方法权限并重读资源；
                // 只发送这次复核后取得的帧，等待前读取的数据不会跨过授权检查发送。
                val sender = auth.verify(original, start.token, name)
                router.authorize(name, sender)
                val fresh = querySubscription(
                    router, limits, requestId, traceId, name, start.input, sender, cursor, tenantId,
                )
                val frame = fresh ?: Delivery()
                send(responseJson.encodeToString(frame))
                val ack = receiveMessage<Ack> { status = 408 } ?: break
                if (ack.revision != frame.revision || ack.id != null) throw RpcFailure(RpcError.INVALID_REQUEST)
                lastFrame = TimeSource.Monotonic.markNow()
                if (fresh != null) {
                    cursor = fresh.revision
                    acknowledged++
                }
            }
        }
    } catch (cancel: CancellationException) {
        status = 499
        throw cancel
    } catch (error: Exception) {
        val code = when (error) {
            is RpcFailure -> error.error.code
            is BusinessException -> error.businessError.code
            else -> RpcError.INTERNAL.code
        }
        status = when (error) {
            is RpcFailure -> error.error.status
            is BusinessException -> error.businessError.status
            else -> RpcError.INTERNAL.status
        }
        send(responseJson.encodeToString(Delivery(error = code)))
    } finally {
        events.record(SubscriptionClosed(
            status, started.elapsedNow().inWholeMilliseconds, acknowledged, requestId, traceId,
        ))
    }
}

/**
 * 共享协议：一个连接同时承载多条订阅。单读循环分发 Subscribe/Ack/Unsubscribe，
 * 每条订阅有自己的身份复核、准入额度、游标和确认 channel；写端由唯一的 writer 协程串行化，
 * 只在该订阅确认前一帧后才投递下一帧，因此慢订阅不会占用其他订阅的写机会。
 * 单条订阅失败只向该 id 发送公开错误码帧并移除该订阅，无法归属到订阅的协议违规关闭整个连接。
 */
private suspend fun DefaultWebSocketServerSession.multiplexedSubscriptions(
    router: RpcRouter,
    authenticate: suspend (String) -> Principal?,
    changes: ChangeSignal?,
    events: EventSink,
    accepting: StateFlow<Boolean>,
    admission: SubscriptionAdmission,
    limits: ServerLimits,
    tenantAccess: suspend (Principal, TenantId) -> Boolean,
) {
    if (!accepting.value) {
        send(responseJson.encodeToString(Delivery(error = RpcError.UNAVAILABLE.code)))
        return
    }
    if (!call.request.queryParameters.isEmpty()) {
        send(responseJson.encodeToString(Delivery(error = RpcError.INVALID_REQUEST.code)))
        return
    }
    val tenant = try {
        call.tenantIdentifier()
    } catch (_: RpcFailure) {
        send(responseJson.encodeToString(Delivery(error = RpcError.INVALID_REQUEST.code)))
        return
    }
    val tenantId = tenant?.value
    val outbox = Channel<String>(MULTIPLEX_OUTBOUND_CAPACITY)
    val registry = MultiplexRegistry()
    coroutineScope {
        launch {
            for (text in outbox) send(text)
        }
        try {
            while (true) {
                val received = if (registry.isEmpty()) {
                    // 空闲连接和未携带首帧的连接沿用 15 秒期限。
                    withTimeoutOrNull(SUBSCRIPTION_FRAME_TIMEOUT_MILLIS) { incoming.receiveCatching() }
                } else {
                    incoming.receiveCatching()
                }
                if (received == null) break
                val frame = received.getOrNull() ?: break
                if (frame is Frame.Close) break
                if (frame !is Frame.Text) throw RpcFailure(RpcError.INVALID_REQUEST)
                val text = try {
                    frame.data.decodeToString(throwOnInvalidSequence = true)
                } catch (_: CharacterCodingException) {
                    throw RpcFailure(RpcError.INVALID_REQUEST)
                }
                when (val dispatch = decodeMultiplexInbound(text)) {
                    is MultiplexSubscribe -> {
                        if (registry.size() >= limits.maxSubscriptions) {
                            if (outbox.trySend(subscriptionError(dispatch.id, RpcError.OVERLOADED.code)).isFailure) {
                                throw RpcFailure(RpcError.OVERLOADED)
                            }
                        } else {
                            val handle = MultiplexSubscription(
                                dispatch.id, dispatch.procedure, RequestIds.next(), RequestIds.nextTrace(),
                                TimeSource.Monotonic.markNow(),
                            )
                            if (!registry.add(handle)) throw RpcFailure(RpcError.INVALID_REQUEST)
                            val job = launch(start = CoroutineStart.LAZY) {
                                runMultiplexSubscription(
                                    handle, dispatch.frame, router, authenticate, changes, events,
                                    admission, limits, outbox, registry, tenantId, tenantAccess,
                                )
                            }
                            handle.job = job
                            job.start()
                        }
                    }
                    is MultiplexAck -> {
                        val handle = registry.find(dispatch.id) ?: continue
                        if (handle.acknowledgements.trySend(dispatch.frame).isFailure) {
                            throw RpcFailure(RpcError.INVALID_REQUEST)
                        }
                    }
                    is MultiplexUnsubscribe -> {
                        val handle = registry.find(dispatch.id) ?: continue
                        registry.remove(handle)
                        handle.job?.cancel()
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: RpcFailure) {
            outbox.trySend(responseJson.encodeToString(Delivery(error = failure.error.code)))
        } catch (failure: BusinessException) {
            outbox.trySend(responseJson.encodeToString(Delivery(error = failure.businessError.code)))
        } catch (failure: Exception) {
            outbox.trySend(responseJson.encodeToString(Delivery(error = RpcError.INTERNAL.code)))
        } finally {
            val handles = withContext(NonCancellable) { registry.drain() }
            handles.forEach { it.job?.cancel() }
            outbox.close()
        }
    }
}

private suspend fun runMultiplexSubscription(
    handle: MultiplexSubscription,
    start: Subscribe,
    router: RpcRouter,
    authenticate: suspend (String) -> Principal?,
    changes: ChangeSignal?,
    events: EventSink,
    admission: SubscriptionAdmission,
    limits: ServerLimits,
    outbox: SendChannel<String>,
    registry: MultiplexRegistry,
    tenantId: String?,
    tenantAccess: suspend (Principal, TenantId) -> Boolean,
) {
    var status = 200
    var acknowledged = 0L
    val started = handle.started
    try {
        val auth = SubscriptionAuthenticator(authenticate, limits, handle.requestId, handle.traceId, tenantId)
        val original = auth.authenticate(start.token, handle.procedure)
        requireTenantAccess(tenantId?.let(TenantId::parse), original, tenantAccess)
        router.enforceRateLimits(handle.procedure)
        val partition = changes?.partition(original.subject) ?: 0
        admission.execute(original) {
            var cursor = start.after
            var lastFrame = started
            loop@ while (true) {
                val wake = changes?.beforeQuery(partition)
                val actor = auth.verify(original, start.token, handle.procedure)
                requireTenantAccess(tenantId?.let(TenantId::parse), actor, tenantAccess)
                val update = querySubscription(
                    router, limits, handle.requestId, handle.traceId, handle.procedure, start.input, actor, cursor,
                    tenantId,
                )
                val remaining = SUBSCRIPTION_HEARTBEAT_MILLIS - lastFrame.elapsedNow().inWholeMilliseconds
                if (update == null && remaining > 0) {
                    val wait = if (wake == null) minOf(SUBSCRIPTION_POLL_MILLIS, remaining) else remaining
                    val closed = withTimeoutOrNull(wait) {
                        select {
                            handle.acknowledgements.onReceiveCatching {
                                if (!it.isClosed) throw RpcFailure(RpcError.INVALID_REQUEST)
                                true
                            }
                            if (wake != null) wake.onAwait { false }
                        }
                    }
                    if (closed == true) break@loop
                    continue@loop
                }
                // 与旧单订阅一致：发送前用重新认证的身份复核方法权限并重新执行带资源授权的读取，
                // 只发送这次读取的帧，避免发送等待期间已经撤权的旧数据。
                val sender = auth.verify(original, start.token, handle.procedure)
                router.authorize(handle.procedure, sender)
                val fresh = querySubscription(
                    router, limits, handle.requestId, handle.traceId, handle.procedure, start.input, sender, cursor,
                    tenantId,
                )
                val frame = if (fresh == null) {
                    Delivery(id = handle.id)
                } else {
                    Delivery(
                        revision = fresh.revision,
                        value = fresh.value,
                        snapshot = fresh.snapshot,
                        error = fresh.error,
                        id = handle.id,
                    )
                }
                outbox.send(responseJson.encodeToString(frame))
                val receivedAck = withTimeoutOrNull(SUBSCRIPTION_FRAME_TIMEOUT_MILLIS) {
                    handle.acknowledgements.receiveCatching()
                }
                if (receivedAck == null) {
                    status = 408
                    sendSubscriptionError(outbox, handle.id, RpcError.DEADLINE_EXCEEDED.code)
                    break@loop
                }
                val ack = receivedAck.getOrNull()
                if (ack == null) {
                    status = 408
                    break@loop
                }
                if (ack.revision != frame.revision) throw RpcFailure(RpcError.INVALID_REQUEST)
                lastFrame = TimeSource.Monotonic.markNow()
                if (fresh != null) {
                    cursor = fresh.revision
                    acknowledged++
                }
            }
        }
    } catch (cancel: CancellationException) {
        status = 499
        throw cancel
    } catch (error: Exception) {
        val code = when (error) {
            is RpcFailure -> error.error.code
            is BusinessException -> error.businessError.code
            else -> RpcError.INTERNAL.code
        }
        status = when (error) {
            is RpcFailure -> error.error.status
            is BusinessException -> error.businessError.status
            else -> RpcError.INTERNAL.status
        }
        sendSubscriptionError(outbox, handle.id, code)
    } finally {
        withContext(NonCancellable) {
            registry.remove(handle)
            events.record(SubscriptionClosed(
                status, started.elapsedNow().inWholeMilliseconds, acknowledged, handle.requestId, handle.traceId,
            ))
        }
    }
}

/** 旧单订阅与共享订阅共用的身份读取：统一首帧格式校验、超时和 RequestContext。 */
private class SubscriptionAuthenticator(
    private val authenticate: suspend (String) -> Principal?,
    private val limits: ServerLimits,
    private val requestId: String,
    private val traceId: String,
    private val tenantId: String?,
) {
    suspend fun authenticate(token: String, procedure: String): Principal {
        if (token.isBlank() || token.length > 1024) throw RpcFailure(RpcError.UNAUTHENTICATED)
        val authenticated = withRequestContext(
            RequestContext(requestId, traceId, null, procedure, Deadline.after(limits.requestTimeout), tenantId),
        ) {
            withTimeoutOrNull(limits.requestTimeout.inWholeMilliseconds) {
                true to authenticate(token)
            } ?: throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
        }
        return authenticated.second ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
    }

    suspend fun verify(original: Principal, token: String, procedure: String): Principal {
        val actor = authenticate(token, procedure)
        if (actor.subject != original.subject || actor.sessionId != original.sessionId) {
            throw RpcFailure(RpcError.UNAUTHENTICATED)
        }
        return actor
    }
}

/** 每次查询使用新的请求期限与已验证身份，供两条订阅路径复用，避免规则分叉。 */
private suspend fun querySubscription(
    router: RpcRouter,
    limits: ServerLimits,
    requestId: String,
    traceId: String,
    procedure: String,
    input: JsonElement,
    actor: Principal,
    cursor: Long?,
    tenantId: String?,
): Delivery? = withRequestContext(
    RequestContext(requestId, traceId, actor, procedure, Deadline.after(limits.requestTimeout), tenantId),
) {
    withTimeoutOrNull(limits.requestTimeout.inWholeMilliseconds) {
        true to router.next(procedure, actor, input, cursor)
    } ?: throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
}.second

private fun subscriptionError(id: String, code: String): String =
    responseJson.encodeToString(Delivery(error = code, id = id))

private suspend fun sendSubscriptionError(outbox: SendChannel<String>, id: String, code: String) {
    try {
        withTimeoutOrNull(1_000) { outbox.send(subscriptionError(id, code)) }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        // 写端已经随连接关闭时无需再报告，连接清理会结束其余订阅。
    }
}

/** 共享端点的入站帧分类结果，id 已通过格式校验。 */
internal sealed interface MultiplexInbound

/** 共享端点新增一条订阅的请求。 */
internal data class MultiplexSubscribe(
    val id: String,
    val procedure: String,
    val frame: Subscribe,
) : MultiplexInbound

/** 共享端点对某条订阅的版本确认。 */
internal data class MultiplexAck(val id: String, val frame: Ack) : MultiplexInbound

/** 共享端点注销某条订阅的请求。 */
internal data class MultiplexUnsubscribe(val id: String) : MultiplexInbound

/**
 * 分类共享端点的文本帧，要求 id 和 Subscribe.procedure 同时存在且格式安全。
 * 非法 JSON、旧端点帧或无法归属到订阅的字段组合抛出 INVALID_REQUEST。
 */
internal fun decodeMultiplexInbound(text: String): MultiplexInbound {
    val element = try {
        responseJson.parseToJsonElement(text)
    } catch (_: SerializationException) {
        throw RpcFailure(RpcError.INVALID_REQUEST)
    }
    val fields = element as? JsonObject ?: throw RpcFailure(RpcError.INVALID_REQUEST)
    return when {
        "token" in fields -> {
            val frame = decodeSharedFrame<Subscribe>(text)
            val id = sharedSubscriptionId(frame.id)
            val procedure = frame.procedure
            if (procedure == null || !isValidSubscriptionProcedure(procedure)) {
                throw RpcFailure(RpcError.INVALID_REQUEST)
            }
            MultiplexSubscribe(id, procedure, frame)
        }
        "unsubscribe" in fields -> {
            val frame = decodeSharedFrame<Unsubscribe>(text)
            MultiplexUnsubscribe(sharedSubscriptionId(frame.id))
        }
        "id" in fields -> {
            val frame = decodeSharedFrame<Ack>(text)
            MultiplexAck(sharedSubscriptionId(frame.id), frame)
        }
        else -> throw RpcFailure(RpcError.INVALID_REQUEST)
    }
}

private inline fun <reified T> decodeSharedFrame(text: String): T = try {
    requestJson.decodeFromString<T>(text)
} catch (_: SerializationException) {
    throw RpcFailure(RpcError.INVALID_REQUEST)
}

private fun sharedSubscriptionId(id: String?): String {
    if (id == null || !SubscriptionIds.isValid(id)) throw RpcFailure(RpcError.INVALID_REQUEST)
    return id
}

private fun isValidSubscriptionProcedure(procedure: String): Boolean =
    procedure.length in 1..128 && procedure.none(Char::isISOControl)

/** 共享连接上一条订阅的确认入口与清理句柄。 */
private class MultiplexSubscription(
    val id: String,
    val procedure: String,
    val requestId: String,
    val traceId: String,
    val started: TimeMark,
) {
    val acknowledgements = Channel<Ack>(capacity = 1)
    var job: Job? = null
}

/** 共享连接内的订阅表，按稳定 id 去重并以实例身份释放所有权。 */
private class MultiplexRegistry {
    private val lock = Mutex()
    private val active = mutableMapOf<String, MultiplexSubscription>()

    suspend fun add(subscription: MultiplexSubscription): Boolean = lock.withLock {
        if (active.containsKey(subscription.id)) {
            false
        } else {
            active[subscription.id] = subscription
            true
        }
    }

    suspend fun find(id: String): MultiplexSubscription? = lock.withLock { active[id] }

    suspend fun remove(subscription: MultiplexSubscription) {
        lock.withLock {
            if (active[subscription.id] === subscription) active.remove(subscription.id)
        }
    }

    suspend fun size(): Int = lock.withLock { active.size }

    suspend fun isEmpty(): Boolean = lock.withLock { active.isEmpty() }

    suspend fun drain(): List<MultiplexSubscription> = lock.withLock {
        val drained = active.values.toList()
        active.clear()
        drained
    }
}

private suspend inline fun <reified T> WebSocketSession.receiveMessage(onTimeout: () -> Unit): T? {
    val received = withTimeoutOrNull(SUBSCRIPTION_FRAME_TIMEOUT_MILLIS) { incoming.receiveCatching() }
    if (received == null) {
        onTimeout()
        return null
    }
    val frame = received.getOrNull() ?: return null
    if (frame !is Frame.Text) throw RpcFailure(RpcError.INVALID_REQUEST)
    return try {
        requestJson.decodeFromString<T>(frame.data.decodeToString(throwOnInvalidSequence = true))
    } catch (_: SerializationException) {
        throw RpcFailure(RpcError.INVALID_REQUEST)
    } catch (_: kotlin.text.CharacterCodingException) {
        throw RpcFailure(RpcError.INVALID_REQUEST)
    }
}
