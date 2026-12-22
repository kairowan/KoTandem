package io.kotandem.server.transport

import io.kotandem.contract.codec.responseJson
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.util.concurrent.CompletionStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** 读取 JSON 对象里的字符串字段，字段缺失或不是字符串时返回 null。 */
internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/**
 * Project Name: KoTandem
 * Class Name: JdkWebSocketClient
 * Description: 收集文本帧并保留未消费帧的 JDK WebSocket 回环测试客户端。
 */
internal class JdkWebSocketClient(
    private val socket: WebSocket,
    private val frames: Channel<String>,
    private val closed: CompletableDeferred<Unit>,
) {
    private val pending = mutableListOf<JsonObject>()

    /** 发送一条完整文本帧。 */
    suspend fun send(text: String) {
        socket.sendText(text, true).join()
    }

    /** 按到达顺序等待满足条件的 JSON 帧，期间不匹配的帧留作后续查询。 */
    suspend fun await(predicate: (JsonObject) -> Boolean): JsonObject {
        return withTimeout<JsonObject>(10_000) {
            while (true) {
                val index = pending.indexOfFirst(predicate)
                if (index >= 0) return@withTimeout pending.removeAt(index)
                val frame = responseJson.parseToJsonElement(frames.receive()).jsonObject
                if (predicate(frame)) return@withTimeout frame
                pending.add(frame)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    /** 返回尚未消费且不匹配先前条件帧的版本列表，用于确认错误前没有旧数据帧。 */
    fun pendingRevisions(): List<String?> = pending.map { it.string("revision") }

    /** 等待服务端关闭连接。 */
    suspend fun awaitClosed() {
        withTimeout(10_000) { closed.await() }
    }

    /** 不等待关闭握手，直接中止底层连接。 */
    fun abort() {
        socket.abort()
    }
}

/** 连接回环端口的指定 WebSocket 路径，可按需附带握手头，返回只读取文本帧的测试客户端。 */
internal suspend fun connectWebSocket(
    port: Int,
    path: String = "/sync/multiplex",
    headers: Map<String, String> = emptyMap(),
): JdkWebSocketClient {
    val frames = Channel<String>(Channel.UNLIMITED)
    val closed = CompletableDeferred<Unit>()
    val buffer = StringBuilder()
    val listener = object : WebSocket.Listener {
        override fun onOpen(webSocket: WebSocket) {
            webSocket.request(1)
        }

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            buffer.append(data)
            if (last) {
                frames.trySend(buffer.toString())
                buffer.setLength(0)
            }
            webSocket.request(1)
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            closed.complete(Unit)
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            closed.complete(Unit)
            frames.close(error)
        }
    }
    val builder = HttpClient.newHttpClient().newWebSocketBuilder()
    for ((name, value) in headers) builder.header(name, value)
    val socket = builder.buildAsync(URI.create("ws://127.0.0.1:$port$path"), listener).join()
    return JdkWebSocketClient(socket, frames, closed)
}
