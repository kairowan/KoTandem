package io.kotandem.server.transport

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.core.context.Principal
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Project Name: KoTandem
 * Class Name: ApiLifecycleTraceTest
 * Description: 验证 API 版本和废弃声明进入服务端完成追踪，供调用统计使用。
 */
class ApiLifecycleTraceTest {
    @Test
    fun traceIncludesDeclaredVersionAndDeprecation() = runBlocking {
        val traces = CopyOnWriteArrayList<RpcTrace>()
        val method = procedure<Int, Int>(
            "v1.order.lookup",
            RpcMethodPolicy(
                apiVersion = "v1",
                deprecatedSince = "1.2.0",
                deprecatedReplacement = "lookupV2",
            ),
        )
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("caller") else null },
            onTrace = { traces += it },
            configure = { bind(method) { _, value -> value } },
        ) { port ->
            assertEquals(200, postRpc(port, method.name, "1").statusCode())
        }
        val trace = traces.single()
        assertEquals("v1", trace.apiVersion)
        assertEquals("1.2.0", trace.deprecatedSince)
        assertEquals("lookupV2", trace.deprecatedReplacement)
    }
}
