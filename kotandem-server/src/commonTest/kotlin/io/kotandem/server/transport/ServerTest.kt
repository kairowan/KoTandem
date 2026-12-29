package io.kotandem.server.transport

import io.kotandem.core.lifecycle.Plugin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlin.text.CharacterCodingException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ServerTest
 * Description: 使用真实回环端口确认服务就绪后取消协程会关闭应用插件。
 */
class ServerTest {
    @Test
    fun jsonBodyConsumesExactlyTheReadableRangeAndRejectsMalformedUtf8() {
        val buffer = Buffer()
        assertEquals("", buffer.readRpcJson())
        buffer.write("skip{\"name\":\"林音\"}".encodeToByteArray())
        buffer.skip(4)
        assertEquals("{\"name\":\"林音\"}", buffer.readRpcJson())
        assertEquals(0L, buffer.size)
        val large = "x".repeat(8191) + "林音" + "y".repeat(16384)
        buffer.write(large.encodeToByteArray())
        assertEquals(large, buffer.readRpcJson())
        assertEquals(0L, buffer.size)
        for (padding in listOf(0, 32768)) {
            val malformed = Buffer()
            malformed.write(ByteArray(padding))
            malformed.write(byteArrayOf(0xe4.toByte(), 0xb8.toByte()))
            assertFailsWith<CharacterCodingException> { malformed.readRpcJson() }
        }
    }

    @Test
    fun broadcastBetweenQueryAndWaitReleasesAllCurrentReaders() {
        val changes = ChangeSignal()
        val first = changes.beforeQuery()
        val second = changes.beforeQuery()
        changes.notifyChange()
        assertTrue(first.isCompleted && second.isCompleted)
        assertFalse(changes.beforeQuery().isCompleted)
    }

    @Test
    fun partitionWakeDoesNotReleaseUnrelatedReaders() {
        val changes = ChangeSignal(2) { it.length % 2 }
        val first = changes.beforeQuery(changes.partition("a"))
        val same = changes.beforeQuery(changes.partition("b"))
        val other = changes.beforeQuery(changes.partition("ab"))
        changes.notifyChange(1)
        assertTrue(first.isCompleted && same.isCompleted)
        assertFalse(other.isCompleted)
        val next = changes.beforeQuery(1)
        assertFalse(next.isCompleted)
        changes.notifyChange()
        assertTrue(next.isCompleted && other.isCompleted)
    }

    @Test
    fun cancellationClosesPluginAfterServing() = runBlocking {
        val ready = CompletableDeferred<Int>()
        val events = mutableListOf<String>()
        val plugin = object : Plugin {
            override val id = "probe"
            override fun start(): AutoCloseable {
                events.add("started")
                return AutoCloseable { events.add("closed") }
            }
        }
        val server = launch {
            kotandem(
                port = 0,
                authenticate = { null },
                plugins = listOf(plugin),
                onReady = { ready.complete(it) },
            ) {}
        }
        try {
            assertTrue(withTimeout(10_000) { ready.await() } > 0)
            assertEquals(listOf("started"), events)
        } finally {
            server.cancelAndJoin()
        }
        assertEquals(listOf("started", "closed"), events)
    }
}
