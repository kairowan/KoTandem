package io.kotandem.cache.redis.store

import io.kotandem.cache.store.CacheUnavailable
import io.kotandem.cache.store.CacheWrite
import io.kotandem.core.context.Deadline
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.withRequestContext
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.sockets.port
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Project Name: KoTandem
 * Class Name: RedisBatchTest
 * Description: 用本机随机端口的伪 RESP 服务验证 pipeline、部分响应隔离、请求期限、外部取消和失效通知通道。
 */
class RedisBatchTest {
    @Test
    fun batchCommandsUseOneConnectionAndRoundTrip() = runBlocking {
        val received = mutableListOf<String>()
        withFakeRedis({ _, input, output ->
            val reads = List(3) { input.readRespCommand() }
            received += reads.map { it.first().decodeToString() }
            output.reply("\$1\r\nA\r\n\$1\r\nB\r\n\$-1\r\n")
            val writes = List(2) { input.readRespCommand() }
            received += writes.map { it.first().decodeToString() }
            output.reply("+OK\r\n:1\r\n")
        }) { port ->
            Redis("127.0.0.1", port, "batch", maxConnections = 2).use { cache ->
                val values = cache.getAll(listOf("a", "b", "missing"))
                assertEquals(setOf("a", "b"), values.keys)
                assertEquals("A", values.getValue("a").decodeToString())
                assertEquals("B", values.getValue("b").decodeToString())
                cache.applyAll(
                    listOf(
                        CacheWrite.Put("a", "v".encodeToByteArray(), 30),
                        CacheWrite.Remove("b"),
                    ),
                )
            }
        }
        assertEquals(listOf("GET", "GET", "GET", "SET", "DEL"), received)
    }

    @Test
    fun partialResponseClosesConnectionAndNeverReplays() = runBlocking {
        val received = mutableListOf<String>()
        var connections = 0
        withFakeRedis({ connection, input, output ->
            connections = connection
            val commands = List(2) { input.readRespCommand() }
            received += commands.map { it.first().decodeToString() }
            if (connection == 1) {
                output.reply("\$3\r\nab")
            } else {
                output.reply("\$1\r\nX\r\n\$1\r\nY\r\n")
            }
        }) { port ->
            Redis("127.0.0.1", port, "partial", maxConnections = 1).use { cache ->
                assertFailsWith<CacheUnavailable> { cache.getAll(listOf("x", "y")) }
                assertEquals(2, received.size)
                val values = cache.getAll(listOf("x", "y"))
                assertEquals("X", values.getValue("x").decodeToString())
                assertEquals("Y", values.getValue("y").decodeToString())
                assertEquals(4, received.size)
                assertEquals(2, connections)
            }
        }
    }

    @Test
    fun requestDeadlineCapsWaitAndStillReportsCacheUnavailable() = runBlocking {
        withFakeRedis({ _, input, _ ->
            input.readRespCommand()
            delay(5_000)
        }) { port ->
            Redis("127.0.0.1", port, "deadline").use { cache ->
                val context = RequestContext(
                    requestId = "request-1",
                    traceId = "trace-1",
                    procedure = "test",
                    deadline = Deadline.after(100.milliseconds),
                )
                val started = TimeSource.Monotonic.markNow()
                assertFailsWith<CacheUnavailable> {
                    withRequestContext(context) {
                        cache.get("key")
                    }
                }
                assertTrue(started.elapsedNow() < 900.milliseconds)
            }
        }
    }

    @Test
    fun outerCancellationIsNotConvertedToCacheUnavailable() = runBlocking {
        withFakeRedis({ _, input, _ ->
            input.readRespCommand()
            delay(5_000)
        }) { port ->
            Redis("127.0.0.1", port, "cancel").use { cache ->
                assertNull(withTimeoutOrNull(100) { cache.get("key") })
            }
        }
    }
    @Test
    fun invalidationChannelPublishesKeysAndReceivesMessages() = runBlocking {
        val published = mutableListOf<List<ByteArray>>()
        val received = CompletableDeferred<List<String>>()
        withFakeRedis({ _, input, output ->
            val command = input.readRespCommand()
            when (command.first().decodeToString()) {
                "PUBLISH" -> {
                    published += command
                    output.reply(":1\r\n")
                }
                "SUBSCRIBE" -> {
                    val channel = command[1]
                    output.reply("*3\r\n\$9\r\nsubscribe\r\n" + bulk(channel) + ":1\r\n")
                    val payload = encodeInvalidationKeys(listOf("first", "second"))
                    output.reply(
                        "*3\r\n\$7\r\nmessage\r\n" + bulk(channel) + bulk(payload),
                    )
                }
            }
        }) { port ->
            RedisInvalidationChannel("127.0.0.1", port, "notify").use { channel ->
                channel.publish(listOf("key-1", "key-2"))
                val subscription = channel.subscribe { keys -> received.complete(keys) }
                try {
                    assertEquals(listOf("first", "second"), withTimeout(5_000) { received.await() })
                } finally {
                    subscription.close()
                }
            }
        }
        assertEquals(1, published.size)
        assertEquals("PUBLISH", published.single()[0].decodeToString())
        assertEquals("kotandem:notify:v1:invalidate", published.single()[1].decodeToString())
        assertEquals(
            encodeInvalidationKeys(listOf("key-1", "key-2")).decodeToString(),
            published.single()[2].decodeToString(),
        )
    }

    @Test
    fun invalidationPayloadRoundTripsBinaryKeysAndRejectsMalformed() {
        val keys = listOf("plain", "line\r\n\u0000", "键-🔒")
        assertEquals(keys, decodeInvalidationKeys(encodeInvalidationKeys(keys)))
        assertEquals(emptyList<String>(), decodeInvalidationKeys(encodeInvalidationKeys(emptyList())))
        assertNull(decodeInvalidationKeys(byteArrayOf(2)))
        assertNull(decodeInvalidationKeys(byteArrayOf(1, 0, 0, 0, 5, 65)))
        assertNull(decodeInvalidationKeys(byteArrayOf(1, -1, -1, -1, -1)))
    }

    @Test
    fun subscriptionConnectionDoesNotBlockStoreConnectionPool() = runBlocking {
        val subscribed = CompletableDeferred<Unit>()
        withFakeRedis({ _, input, output ->
            when (input.readRespCommand().first().decodeToString()) {
                "SUBSCRIBE" -> {
                    output.reply("*3\r\n\$9\r\nsubscribe\r\n" + bulk("kotandem:pool:v1:invalidate".encodeToByteArray()) + ":1\r\n")
                    subscribed.complete(Unit)
                    delay(60_000)
                }
                "GET" -> output.reply("\$-1\r\n")
            }
        }) { port ->
            Redis("127.0.0.1", port, "pool", maxConnections = 1).use { store ->
                RedisInvalidationChannel("127.0.0.1", port, "pool").use { channel ->
                    val subscription = channel.subscribe { }
                    try {
                        withTimeout(5_000) { subscribed.await() }
                        assertNull(store.get("key"))
                    } finally {
                        subscription.close()
                    }
                }
            }
        }
    }

}

private suspend fun withFakeRedis(
    handler: suspend (connection: Int, input: ByteReadChannel, output: ByteWriteChannel) -> Unit,
    block: suspend (port: Int) -> Unit,
) = coroutineScope {
    val selector = SelectorManager(Dispatchers.IO)
    val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
    val job = launch(Dispatchers.IO) {
        var connections = 0
        while (isActive) {
            val socket = try {
                server.accept()
            } catch (error: Exception) {
                if (isActive) throw error
                break
            }
            val connection = ++connections
            launch {
                try {
                    handler(connection, socket.openReadChannel(), socket.openWriteChannel())
                } finally {
                    socket.close()
                }
            }
        }
    }
    try {
        block(server.port)
    } finally {
        job.cancel()
        server.close()
        job.join()
        selector.close()
    }
}

private suspend fun ByteReadChannel.readRespLine(): String {
    val line = StringBuilder()
    while (true) {
        val code = readByte().toInt()
        if (code == 13) {
            check(readByte().toInt() == 10)
            return line.toString()
        }
        line.append(code.toChar())
    }
}

private suspend fun ByteReadChannel.readRespCommand(): List<ByteArray> {
    val header = readRespLine()
    check(header.startsWith("*"))
    val count = header.substring(1).toInt()
    return List(count) {
        val line = readRespLine()
        check(line.startsWith("\$"))
        val size = line.substring(1).toInt()
        val data = ByteArray(size)
        readFully(data)
        check(readByte().toInt() == 13 && readByte().toInt() == 10)
        data
    }
}

private fun bulk(bytes: ByteArray): String = "\$${bytes.size}\r\n${bytes.decodeToString()}\r\n"

private suspend fun ByteWriteChannel.reply(text: String) {
    writeFully(text.encodeToByteArray())
    flush()
}
