package io.kotandem.client.transport

import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.sync.subscription.Ack
import io.kotandem.sync.subscription.Delivery
import io.kotandem.sync.subscription.Subscribe
import io.kotandem.sync.subscription.Unsubscribe
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.websocket.Frame
import io.ktor.websocket.send
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.serialization.json.JsonElement

private const val MULTIPLEX_FRAME_TIMEOUT_MILLIS = 15_000L
private const val MULTIPLEX_OUTBOUND_CAPACITY = 64
private const val MULTIPLEX_CONTROL_TIMEOUT_MILLIS = 1_000L

/**
 * 让同一个 KoTandemClient 的多个冷订阅 Flow 共用一条 /sync/multiplex WebSocket。
 *
 * 每条 Attempt 独立持有入站缓冲，服务端按订阅确认后才继续投递，因此缓冲上限为 1。
 * 共享写端使用有界队列：队列满时 Subscribe、Ack、Unsubscribe 挂起调用方形成背压，不丢弃关键帧；
 * 控制帧在收集协程取消后仍会在有界等待内尽力发出。连接失败会把异常交给各 Flow，
 * 由各自的恢复循环按已交付游标重新注册，不在此处静默重放。
 */
internal class MultiplexedSubscriptions(
    private val http: HttpClient,
    private val socketBase: String,
    private val socketFactory: (suspend () -> MultiplexEndpoint)? = null,
    private val outboundCapacity: Int = MULTIPLEX_OUTBOUND_CAPACITY,
) {
    init {
        require(outboundCapacity > 0) { "Outbound capacity must be positive" }
    }

    private val mutex = Mutex()
    private val closed = MutableStateFlow(false)
    private val connections = mutableMapOf<String?, MultiplexConnection>()
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * 在共享连接上注册一个 id；不存在该租户的连接时用首个收集者的上下文创建读写协程。
     * 共享连接按租户标识隔离，避免不同租户的订阅落到同一条 WebSocket 上。
     */
    suspend fun subscribe(
        id: String,
        procedure: String,
        input: JsonElement,
        after: Long?,
        credential: String,
        context: CoroutineContext,
        tenantId: String? = null,
    ): MultiplexAttempt {
        val frame = requestJson.encodeToString(Subscribe(credential, input, after, id, procedure))
        val (connection, attempt) = mutex.withLock {
            if (closed.value) throw RpcFailure(RpcError.UNAVAILABLE)
            val connection = connections[tenantId] ?: open(context, tenantId).also { connections[tenantId] = it }
            val attempt = MultiplexAttempt(id, connection)
            check(connection.attempts.put(id, attempt) == null) { "Duplicate subscription id" }
            connection to attempt
        }
        try {
            // 不在持锁期间等待有界队列，避免阻塞其他订阅的确认与错误分发。
            connection.enqueue(frame)
        } catch (failure: Throwable) {
            discard(connection, attempt)
            throw failure
        }
        return attempt
    }

    /** 入队失败时撤销只属于该失败订阅的注册，并在无人使用时关闭连接。 */
    private suspend fun discard(connection: MultiplexConnection, attempt: MultiplexAttempt) {
        val closing = withContext(NonCancellable) {
            mutex.withLock {
                if (connection.attempts[attempt.id] === attempt) connection.attempts.remove(attempt.id)
                if (connection.attempts.isEmpty() && connections.values.any { it === connection }) {
                    dropCurrent(connection)
                    connection
                } else {
                    null
                }
            }
        }
        closing?.shutdown()
    }

    /** 通过该 Attempt 所属连接的写端发送带 id 的确认；队列满时等待，写端关闭时要求恢复循环重连。 */
    suspend fun acknowledge(attempt: MultiplexAttempt, revision: Long?) {
        attempt.connection.enqueue(requestJson.encodeToString(Ack(revision, attempt.id)))
    }

    /**
     * 移除本地注册并发送 Unsubscribe；最后一条订阅离开时关闭整个连接。
     * 收集协程已取消时仍在有界时间内尝试入队，队列持续堵塞则使连接失败，让其他订阅按游标重连，
     * 而不是静默丢弃注销帧或无限挂起。
     */
    suspend fun unsubscribe(attempt: MultiplexAttempt) {
        val connection = attempt.connection
        var removed = false
        val closing = mutex.withLock {
            if (connection.attempts[attempt.id] === attempt) {
                connection.attempts.remove(attempt.id)
                removed = true
            }
            if (connection.attempts.isEmpty() && connections.values.any { it === connection }) {
                dropCurrent(connection)
                connection
            } else {
                null
            }
        }
        attempt.deliveries.cancel()
        if (closing != null) {
            closing.shutdown()
            return
        }
        if (!removed) return
        withContext(NonCancellable) {
            val sent = try {
                withTimeoutOrNull(MULTIPLEX_CONTROL_TIMEOUT_MILLIS) {
                    connection.enqueue(requestJson.encodeToString(Unsubscribe(attempt.id)))
                    true
                }
            } catch (_: IOException) {
                false
            }
            if (sent != true) {
                fail(connection, IOException("Subscription control queue blocked"))
                connection.shutdown()
            }
        }
    }

    /** 读取端按 id 投递帧；取消后的迟到帧被忽略，重复投递说明服务端违反确认约定。 */
    suspend fun deliver(connection: MultiplexConnection, delivery: Delivery) {
        val id = delivery.id ?: throw IOException("Missing subscription id")
        val attempt = mutex.withLock { connection.attempts[id] } ?: return
        if (attempt.deliveries.trySend(delivery).isFailure) throw IOException("Subscription buffer overflow")
    }

    /** 连接异常：把原因交给每条订阅的恢复循环，连接本身不再复用。 */
    suspend fun fail(connection: MultiplexConnection, cause: Throwable) {
        val dropped = mutex.withLock {
            dropCurrent(connection)
            connection.attempts.values.toList().also { connection.attempts.clear() }
        }
        dropped.forEach { it.deliveries.close(cause) }
    }

    /** 连接协程结束后的兜底清理，确保没有订阅遗留在已死连接上。 */
    suspend fun done(connection: MultiplexConnection) {
        val dropped = mutex.withLock {
            dropCurrent(connection)
            connection.attempts.values.toList().also { connection.attempts.clear() }
        }
        dropped.forEach { it.deliveries.close(IOException("Subscription connection closed")) }
        connection.shutdown()
    }

    private fun dropCurrent(connection: MultiplexConnection) {
        // 无租户连接使用 null 键，不能用 Elvis 把空键当成未找到。
        val entry = connections.entries.firstOrNull { it.value === connection } ?: return
        connections.remove(entry.key)
    }

    private suspend fun open(context: CoroutineContext, tenantId: String?): MultiplexConnection {
        val endpoint = socketFactory?.invoke()
            ?: KtorMultiplexEndpoint(
                http.webSocketSession("$socketBase/sync/multiplex") {
                    if (tenantId != null) header(RpcHeaders.TENANT_ID, tenantId)
                },
            )
        return MultiplexConnection(endpoint, this, outboundCapacity).also { it.start(context) }
    }

    /** 关闭客户端时终止全部共享连接，后续收集立即以公开错误结束。 */
    fun close() {
        closed.value = true
        managerScope.launch {
            val (active, attempts) = mutex.withLock {
                val connections = connections.values.toList()
                this@MultiplexedSubscriptions.connections.clear()
                val drained = connections.flatMap { connection ->
                    connection.attempts.values.toList().also { connection.attempts.clear() }
                }
                connections to drained
            }
            attempts.forEach { it.deliveries.close(IOException("Client closed")) }
            active.forEach { it.shutdown() }
        }
    }
}

/**
 * 共享连接依赖的文本帧收发端点；生产实现直接转发 Ktor 会话，测试可注入受控实现。
 */
internal interface MultiplexEndpoint {
    /** 发送一条文本帧；挂起表示引擎写端暂时受限。 */
    suspend fun send(text: String)

    /** 等待下一条文本帧；读取失败或断开时抛出异常。 */
    suspend fun receive(): Frame

    /** 取消底层会话，停止收发。 */
    fun cancel()
}

/** 默认端点，把 Ktor 客户端 WebSocket 会话适配为共享连接使用的收发接口。 */
private class KtorMultiplexEndpoint(private val socket: DefaultClientWebSocketSession) : MultiplexEndpoint {
    override suspend fun send(text: String) {
        socket.send(text)
    }

    override suspend fun receive(): Frame {
        val received = socket.incoming.receiveCatching()
        received.exceptionOrNull()?.let { throw it }
        return received.getOrNull() ?: throw IOException("Subscription disconnected")
    }

    override fun cancel() {
        socket.cancel()
    }
}

/** 一条共享连接上的订阅注册与独立入站缓冲。 */
internal class MultiplexAttempt(val id: String, val connection: MultiplexConnection) {
    /** 服务端在该确认前不发送下一帧，故 1 个槽位即可覆盖握手与心跳确认。 */
    val deliveries = Channel<Delivery>(capacity = 1)
}

/**
 * 一条共享 WebSocket：一个 writer 串行写出所有帧，一个 reader 分发所有入站帧。
 * 协程都归属于该连接自己的 SupervisorJob，最后一条订阅注销时整体取消。
 * 写端使用有界出站队列，满时由 enqueue 挂起调用方，不丢弃控制帧也不无限占用内存。
 */
internal class MultiplexConnection(
    private val endpoint: MultiplexEndpoint,
    private val owner: MultiplexedSubscriptions,
    outboundCapacity: Int = MULTIPLEX_OUTBOUND_CAPACITY,
) {
    val attempts = mutableMapOf<String, MultiplexAttempt>()
    private val outbox = Channel<String>(outboundCapacity)
    private var scope: CoroutineScope? = null

    /** 有序入队；队列满时挂起调用方形成背压，连接关闭或取消时以 IOException 明确失败。 */
    suspend fun enqueue(text: String) {
        try {
            outbox.send(text)
        } catch (cancel: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancel
            throw IOException("Subscription connection closed")
        } catch (_: Exception) {
            throw IOException("Subscription connection closed")
        }
    }

    /** 使用首个收集者的调度器创建读写协程，保留与默认单订阅路径相同的平台调度假设。 */
    fun start(context: CoroutineContext) {
        val owned = CoroutineScope(context + SupervisorJob())
        scope = owned
        owned.launch { run() }
    }

    private suspend fun run() {
        try {
            coroutineScope {
                launch {
                    for (text in outbox) endpoint.send(text)
                }
                try {
                    readLoop()
                } finally {
                    outbox.close()
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Throwable) {
            owner.fail(this, failure)
        } finally {
            endpoint.cancel()
            withContext(NonCancellable) { owner.done(this@MultiplexConnection) }
        }
    }

    private suspend fun readLoop() {
        while (true) {
            val frame = withTimeoutOrNull(MULTIPLEX_FRAME_TIMEOUT_MILLIS) { endpoint.receive() }
                ?: throw SocketTimeoutException("Subscription receive timeout")
            when (frame) {
                is Frame.Text -> {
                    if (frame.data.size > MAX_MESSAGE_BYTES) throw RpcFailure(RpcError.TOO_LARGE)
                    val delivery = responseJson.decodeFromString<Delivery>(
                        frame.data.decodeToString(throwOnInvalidSequence = true),
                    )
                    handle(delivery)
                }
                is Frame.Close -> throw IOException("Subscription disconnected")
                is Frame.Binary -> throw IOException("Unexpected subscription frame")
                else -> Unit
            }
        }
    }

    private suspend fun handle(delivery: Delivery) {
        val id = delivery.id
        if (id == null) {
            // 无 id 的错误帧表示连接级协议终止，旧端点无法共享，错误同样终止全部订阅。
            val error = delivery.error?.let { code -> RpcError.entries.firstOrNull { it.code == code } }
                ?: RpcError.UNKNOWN
            throw RpcFailure(error)
        }
        owner.deliver(this, delivery)
    }

    /** 取消读写协程并关闭 socket，不阻塞在发送或确认上。 */
    fun shutdown() {
        outbox.cancel()
        endpoint.cancel()
        scope?.cancel()
    }
}
