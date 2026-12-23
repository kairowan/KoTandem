package io.kotandem.test.server

import io.kotandem.contract.codec.procedure
import io.kotandem.contract.error.KoTandemException
import io.kotandem.core.context.TenantId
import io.kotandem.core.context.withTenant
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.sync.subscription.Change
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Project Name: KoTandem
 * Class Name: KoTandemTestServerTest
 * Description: 验证测试服务助手可启动、按测试身份调用并在退出时自动关闭。
 */
class KoTandemTestServerTest {
    @Test
    fun checksSnapshotAndResumeOnRealTransports() = runBlocking {
        val method = procedure<Int, Int>("v1.test.changes")
        withKoTandemTestServer(
            authenticate = testTokenAuthenticator(testPrincipal()),
            configure = {
                bindStream(method) { _, input, after ->
                    when (after) {
                        null -> Change(1, input, snapshot = true)
                        1L -> Change(2, input + 1)
                        else -> null
                    }
                }
            },
        ) { server ->
            server.withClient { client ->
                client.assertWebSocket(method, 7, listOf(Change(1, 7, snapshot = true), Change(2, 8)))
                client.assertWebSocket(method, 7, listOf(Change(2, 8)), after = 1)
                client.assertSse(method, 7, listOf(7, 8))
            }
        }
    }

    @Test
    fun recordsPluginLifecycleAndAcceptsExtendedTestOptions() = runBlocking {
        val plugin = RecordingPlugin("recorder")
        val completed = CopyOnWriteArrayList<RpcCompleted>()
        val method = procedure<Int, Int>("v1.test.scoped")
        withKoTandemTestServer(
            authenticate = testTokenAuthenticator(testPrincipal("tester")),
            plugins = listOf(plugin),
            tenantAccess = { _, tenant -> tenant.value == "allowed" },
            events = EventSink { event -> if (event is RpcCompleted) completed += event },
            configure = { bind(method) { _, value -> value + 1 } },
        ) { server ->
            assertEquals(listOf("start"), plugin.events.value)
            server.withClient { client ->
                val value = withTenant(TenantId.parse("allowed")) { client.call(method, 1) }
                assertEquals(2, value)
            }
        }
        assertEquals(listOf("start", "close"), plugin.events.value)
        assertEquals(1, completed.size)
    }

    @Test
    fun startsServerAndCallsProcedureWithTestPrincipal() = runBlocking {
        val method = procedure<Int, Int>("v1.test.echo")
        val actor = testPrincipal("tester", roles = setOf("admin"))
        withKoTandemTestServer(
            authenticate = testTokenAuthenticator(actor),
            configure = { bind(method) { principal, value -> assertEquals("tester", principal.subject); value + 1 } },
        ) { server ->
            server.client().use { client -> assertEquals(2, client.call(method, 1)) }
            server.client(accessToken = null).use { client ->
                val failure = runCatching { client.call(method, 1) }.exceptionOrNull()
                assertEquals("unauthenticated", (failure as? KoTandemException)?.code)
            }
        }
    }
}
