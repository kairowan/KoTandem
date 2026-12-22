package io.kotandem.monitoring.metrics

import io.kotandem.core.logging.RpcCompleted
import io.kotandem.monitoring.lifecycle.Monitoring
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: MetricsHttpTest
 * Description: 验证无 HTTP 框架依赖的指标响应、Accept 协商、HEAD、方法拒绝与可选就绪状态。
 */
class MetricsHttpTest {
    @Test
    fun wrapsPrometheusExposureForGet() = runBlocking {
        val monitor = Monitoring(this) {}
        monitor.record(RpcCompleted(200, 10, "request-1", "trace-1", "user.get"))
        val response = MetricsHttp.prometheus(monitor)
        assertEquals(200, response.status)
        assertEquals(MetricsHttp.PROMETHEUS_CONTENT_TYPE, response.contentType)
        assertTrue("text/plain" in response.contentType)
        assertTrue("version=0.0.4" in response.contentType)
        assertEquals(monitor.exportPrometheus(), response.body)
        assertTrue("kotandem_rpc_requests_total 1" in response.body)
        assertEquals("no-store", response.headers["Cache-Control"])
        assertEquals("Accept", response.headers["Vary"])
    }

    @Test
    fun negotiatesAcceptHeader() = runBlocking {
        val monitor = Monitoring(this) {}
        val accepted = listOf(
            null,
            "",
            "text/plain",
            "text/plain;version=0.0.4;q=0.8",
            "text/*",
            "*/*",
            "application/json, text/plain;q=0.1",
            "application/json;q=0.9, */*;q=0.1",
        )
        for (accept in accepted) {
            assertEquals(200, MetricsHttp.prometheus(monitor, accept = accept).status, "Accept: $accept")
        }
        val rejected = listOf(
            "application/json",
            "text/html, application/xml;q=0.9",
            "text/plain;q=0",
            "text/plain;q=0, */*;q=0.5",
            "text/plain;q=2",
            "garbage",
        )
        for (accept in rejected) {
            val response = MetricsHttp.prometheus(monitor, accept = accept)
            assertEquals(406, response.status, "Accept: $accept")
            assertFalse("kotandem_rpc_requests_total" in response.body)
        }
    }

    @Test
    fun headReturnsSameHeadersAndEmptyBody() = runBlocking {
        val monitor = Monitoring(this) {}
        val get = MetricsHttp.prometheus(monitor, method = "GET")
        val head = MetricsHttp.prometheus(monitor, method = "HEAD", accept = "text/plain")
        assertEquals(200, head.status)
        assertEquals("", head.body)
        assertEquals(get.contentType, head.contentType)
        assertEquals(get.headers, head.headers)
        assertEquals(200, MetricsHttp.prometheus(monitor, method = "get").status)

        val unavailable = MetricsHttp.prometheus(monitor, method = "HEAD", ready = false)
        assertEquals(503, unavailable.status)
        assertEquals("", unavailable.body)
    }

    @Test
    fun rejectsUnsupportedMethodsAndReportsUnavailable() = runBlocking {
        val monitor = Monitoring(this) {}
        val post = MetricsHttp.prometheus(monitor, method = "POST")
        assertEquals(405, post.status)
        assertEquals("GET, HEAD", post.headers["Allow"])
        assertTrue(post.body.isNotBlank())

        val unavailable = MetricsHttp.prometheus(monitor, ready = false)
        assertEquals(503, unavailable.status)
        assertTrue("kotandem_rpc_requests_total" !in unavailable.body)
        assertTrue(unavailable.body.isNotBlank())

        val notAcceptable = MetricsHttp.prometheus(monitor, accept = "application/json")
        assertEquals(406, notAcceptable.status)
        assertTrue(notAcceptable.body.isNotBlank())
    }
}
