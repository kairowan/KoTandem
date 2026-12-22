package io.kotandem.server.transport

import io.kotandem.core.context.Principal
import io.kotandem.core.health.HealthDependency
import io.kotandem.core.health.HealthProbe
import io.kotandem.core.health.HealthRegistry
import io.kotandem.core.health.HealthResult
import io.kotandem.core.health.HealthStatus
import io.kotandem.core.health.healthCheck
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Project Name: KoTandem
 * Class Name: HealthEndpointsTest
 * Description: 用真实回环 HTTP 验证四个健康端点的空注册表、强依赖、可选依赖、启动与受保护详情语义。
 */
class HealthEndpointsTest {
    @Test
    fun emptyRegistryKeepsLegacyAndNewProbeResponses() = runBlocking {
        withTestServer(authenticate = { token -> if (token == "good") Principal("user") else null }) { port ->
            val legacy = httpRequest(port, "/health")
            assertEquals(200, legacy.statusCode())
            assertEquals("""{"status":"ok"}""", legacy.body())
            assertNoStore(legacy)

            val legacyReady = httpRequest(port, "/ready")
            assertEquals(200, legacyReady.statusCode())
            assertEquals("""{"status":"ready"}""", legacyReady.body())
            assertNoStore(legacyReady)

            val ready = httpRequest(port, "/health/ready")
            assertEquals(200, ready.statusCode())
            assertEquals("""{"status":"ready"}""", ready.body())
            assertNoStore(ready)

            val live = httpRequest(port, "/health/live")
            assertEquals(200, live.statusCode())
            assertEquals("""{"status":"ok"}""", live.body())
            assertNoStore(live)

            val startup = httpRequest(port, "/health/startup")
            assertEquals(200, startup.statusCode())
            assertEquals("""{"status":"started"}""", startup.body())
            assertNoStore(startup)

            val anonymous = httpRequest(port, "/health/details")
            assertEquals(401, anonymous.statusCode())
            assertEquals("""{"code":"unauthenticated"}""", anonymous.body())
            assertEquals("Bearer", anonymous.headers().firstValue("WWW-Authenticate").orElse(null))
            assertNoStore(anonymous)

            val invalid = httpRequest(port, "/health/details", token = "bad")
            assertEquals(401, invalid.statusCode())
            assertNoStore(invalid)

            val details = httpRequest(port, "/health/details", token = "good")
            assertEquals(200, details.statusCode())
            assertNoStore(details)
            val body = Json.parseToJsonElement(details.body()).jsonObject
            assertEquals("up", body.getValue("status").jsonPrimitive.content)
            assertTrue(body.getValue("checks").jsonArray.isEmpty())
        }
    }

    @Test
    fun readinessAggregatesRequiredAndOptionalChecksWithoutTouchingLiveness() = runBlocking {
        val databaseStatus = AtomicReference(HealthStatus.UP)
        val cacheStatus = AtomicReference(HealthStatus.DOWN)
        val livenessStatus = AtomicReference(HealthStatus.UP)
        val startupStatus = AtomicReference(HealthStatus.UP)
        val readinessCalls = AtomicInteger(0)
        val livenessCalls = AtomicInteger(0)
        val startupCalls = AtomicInteger(0)
        val health = HealthRegistry()
        health.register(
            healthCheck("database") {
                readinessCalls.incrementAndGet()
                HealthResult(databaseStatus.get())
            },
        )
        health.register(healthCheck("cache", required = false) { HealthResult(cacheStatus.get()) })
        health.register(
            healthCheck("self", probes = setOf(HealthProbe.LIVENESS)) {
                livenessCalls.incrementAndGet()
                HealthResult(livenessStatus.get())
            },
        )
        health.register(
            healthCheck("migrations", probes = setOf(HealthProbe.STARTUP)) {
                startupCalls.incrementAndGet()
                HealthResult(startupStatus.get())
            },
        )
        withTestServer(authenticate = { null }, health = health) { port ->
            val live = httpRequest(port, "/health/live")
            assertEquals(200, live.statusCode())
            assertEquals("""{"status":"ok"}""", live.body())
            assertEquals(1, livenessCalls.get())
            assertEquals(0, readinessCalls.get())
            livenessStatus.set(HealthStatus.DOWN)
            val liveDown = httpRequest(port, "/health/live")
            assertEquals(503, liveDown.statusCode())
            assertEquals("""{"status":"unavailable"}""", liveDown.body())
            livenessStatus.set(HealthStatus.UP)

            val degraded = httpRequest(port, "/health/ready")
            assertEquals(200, degraded.statusCode())
            assertEquals("""{"status":"degraded"}""", degraded.body())
            val legacyDegraded = httpRequest(port, "/ready")
            assertEquals(200, legacyDegraded.statusCode())
            assertEquals("""{"status":"degraded"}""", legacyDegraded.body())

            databaseStatus.set(HealthStatus.DOWN)
            cacheStatus.set(HealthStatus.UP)
            val down = httpRequest(port, "/health/ready")
            assertEquals(503, down.statusCode())
            assertEquals("""{"status":"unavailable"}""", down.body())
            assertEquals(503, httpRequest(port, "/ready").statusCode())
            val stillLive = httpRequest(port, "/health/live")
            assertEquals(200, stillLive.statusCode())
            assertEquals("""{"status":"ok"}""", stillLive.body())

            databaseStatus.set(HealthStatus.UP)
            cacheStatus.set(HealthStatus.DEGRADED)
            val optionalDegraded = httpRequest(port, "/health/ready")
            assertEquals(200, optionalDegraded.statusCode())
            assertEquals("""{"status":"degraded"}""", optionalDegraded.body())

            cacheStatus.set(HealthStatus.UP)
            val ready = httpRequest(port, "/health/ready")
            assertEquals(200, ready.statusCode())
            assertEquals("""{"status":"ready"}""", ready.body())

            val started = httpRequest(port, "/health/startup")
            assertEquals(200, started.statusCode())
            assertEquals("""{"status":"started"}""", started.body())
            assertEquals(1, startupCalls.get())
            startupStatus.set(HealthStatus.DOWN)
            val startupDown = httpRequest(port, "/health/startup")
            assertEquals(503, startupDown.statusCode())
            assertEquals("""{"status":"unavailable"}""", startupDown.body())
            assertNoStore(startupDown)
            assertNoStore(down)
        }
    }

    @Test
    fun healthDetailsAuthorizesAndOmitsFailureText() = runBlocking {
        val health = HealthRegistry()
        health.register(healthCheck("broken") { throw IllegalStateException("password=super-secret") })
        health.register(
            healthCheck("replica", required = false, probes = setOf(HealthProbe.READINESS, HealthProbe.STARTUP)) {
                HealthResult(
                    HealthStatus.DEGRADED,
                    "replica lag",
                    listOf(HealthDependency("replica-2", HealthStatus.DOWN, required = false, message = "lagging")),
                )
            },
        )
        withTestServer(
            authenticate = { token ->
                when (token) {
                    "good" -> Principal("owner")
                    "other" -> Principal("other")
                    else -> null
                }
            },
            health = health,
            healthDetailsAllowed = { it.subject == "owner" },
        ) { port ->
            val anonymous = httpRequest(port, "/health/details")
            assertEquals(401, anonymous.statusCode())
            assertEquals("Bearer", anonymous.headers().firstValue("WWW-Authenticate").orElse(null))
            assertNoStore(anonymous)

            val forbidden = httpRequest(port, "/health/details", token = "other")
            assertEquals(403, forbidden.statusCode())
            assertEquals("""{"code":"forbidden"}""", forbidden.body())
            assertNoStore(forbidden)
            assertFalse(forbidden.body().contains("super-secret"))

            val allowed = httpRequest(port, "/health/details", token = "good")
            assertEquals(200, allowed.statusCode())
            assertNoStore(allowed)
            assertFalse(allowed.body().contains("super-secret"))
            assertFalse(allowed.body().contains("Exception"))
            val body = Json.parseToJsonElement(allowed.body()).jsonObject
            assertEquals(setOf("status", "checks"), body.keys)
            assertEquals("down", body.getValue("status").jsonPrimitive.content)
            val checks = body.getValue("checks").jsonArray.map { it.jsonObject }
            val broken = assertNotNull(checks.find { it.getValue("name").jsonPrimitive.content == "broken" })
            assertEquals(
                setOf("name", "status", "required", "probes", "message", "dependencies"),
                broken.keys,
            )
            assertEquals("down", broken.getValue("status").jsonPrimitive.content)
            assertEquals("true", broken.getValue("required").jsonPrimitive.content)
            assertEquals(listOf("readiness"), broken.getValue("probes").jsonArray.map { it.jsonPrimitive.content })
            assertTrue(broken.getValue("message") is JsonNull)
            assertNull(broken["failure"])

            val replica = assertNotNull(checks.find { it.getValue("name").jsonPrimitive.content == "replica" })
            assertEquals("degraded", replica.getValue("status").jsonPrimitive.content)
            assertEquals("false", replica.getValue("required").jsonPrimitive.content)
            assertEquals(
                listOf("readiness", "startup"),
                replica.getValue("probes").jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals("replica lag", replica.getValue("message").jsonPrimitive.content)
            val dependency = replica.getValue("dependencies").jsonArray.single().jsonObject
            assertEquals(setOf("name", "status", "required", "message"), dependency.keys)
            assertEquals("replica-2", dependency.getValue("name").jsonPrimitive.content)
            assertEquals("down", dependency.getValue("status").jsonPrimitive.content)
            assertEquals("false", dependency.getValue("required").jsonPrimitive.content)
            assertEquals("lagging", dependency.getValue("message").jsonPrimitive.content)
            assertNull(replica["failure"])
        }
    }

    private fun assertNoStore(response: HttpResponse<String>) {
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null))
    }
}
