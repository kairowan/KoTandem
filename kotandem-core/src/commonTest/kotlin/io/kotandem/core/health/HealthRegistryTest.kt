package io.kotandem.core.health

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Project Name: KoTandem
 * Class Name: HealthRegistryTest
 * Description: 验证强/弱依赖聚合、超时和异常转换、startup 探针、注销替换与并发安全。
 */
class HealthRegistryTest {
    @Test
    fun requiredFailureMakesReadinessDownWhileOptionalFailureOnlyDegrades() = runTest {
        val registry = HealthRegistry()
        registry.register(healthCheck("db") { HealthResult(HealthStatus.DOWN, "down") })
        registry.register(healthCheck("cache", required = false) { HealthResult(HealthStatus.DOWN) })
        registry.register(healthCheck("self", probes = setOf(HealthProbe.LIVENESS)) { HealthResult(HealthStatus.UP) })
        val ready = registry.readiness()
        assertEquals(HealthStatus.DOWN, ready.status)
        assertEquals(listOf("db", "cache"), ready.checks.map { it.name })
        val live = registry.liveness()
        assertEquals(HealthStatus.UP, live.status)
        assertEquals(listOf("self"), live.checks.map { it.name })

        val optional = HealthRegistry()
        optional.register(healthCheck("db") { HealthResult(HealthStatus.UP) })
        optional.register(healthCheck("cache", required = false) { HealthResult(HealthStatus.DOWN) })
        assertEquals(HealthStatus.DEGRADED, optional.readiness().status)

        val degraded = HealthRegistry()
        degraded.register(healthCheck("replica") { HealthResult(HealthStatus.DEGRADED) })
        assertEquals(HealthStatus.DEGRADED, degraded.readiness().status)
    }

    @Test
    fun emptyRegistryAndUnknownResultsMapToTheirStatuses() = runTest {
        val registry = HealthRegistry()
        assertEquals(HealthStatus.UP, registry.readiness().status)
        assertEquals(HealthStatus.UP, registry.liveness().status)
        assertEquals(HealthStatus.UP, registry.startup().status)
        assertTrue(registry.readiness().checks.isEmpty())
        registry.register(healthCheck("later") { HealthResult(HealthStatus.UNKNOWN) })
        assertEquals(HealthStatus.UNKNOWN, registry.readiness().status)
        registry.register(healthCheck("optional", required = false) { HealthResult(HealthStatus.UNKNOWN) })
        assertEquals(HealthStatus.UNKNOWN, registry.readiness().status)
        registry.register(healthCheck("broken", required = false) { HealthResult(HealthStatus.DOWN) })
        assertEquals(HealthStatus.DEGRADED, registry.readiness().status)
    }

    @Test
    fun timeoutAndExceptionBecomeDownWithoutLeakingExceptionText() = runTest {
        val registry = HealthRegistry(defaultTimeout = 50.milliseconds)
        registry.register(healthCheck("slow") {
            delay(1.seconds)
            HealthResult(HealthStatus.UP)
        })
        val timeoutReport = registry.readiness()
        assertEquals(HealthStatus.DOWN, timeoutReport.status)
        val timeout = timeoutReport.checks.single()
        assertEquals(HealthFailure.TIMEOUT, timeout.failure)
        assertNull(timeout.message)
        assertEquals(HealthStatus.UP, registry.liveness().status)

        val failing = HealthRegistry(defaultTimeout = 5.seconds)
        failing.register(healthCheck("boom") { throw IllegalStateException("password=super-secret") })
        failing.register(healthCheck("short", timeout = 20.milliseconds) {
            delay(1.seconds)
            HealthResult(HealthStatus.UP)
        })
        val report = failing.readiness()
        assertEquals(HealthStatus.DOWN, report.status)
        val boom = report.checks.first { it.name == "boom" }
        assertEquals(HealthStatus.DOWN, boom.status)
        assertEquals(HealthFailure.ERROR, boom.failure)
        assertNull(boom.message)
        assertFalse(report.toString().contains("super-secret"))
        assertEquals(HealthFailure.TIMEOUT, report.checks.first { it.name == "short" }.failure)
    }

    @Test
    fun detailsPreservesMessagesAndReportedDependencies() = runTest {
        val dependencies = listOf(HealthDependency("primary", HealthStatus.DOWN, required = true, message = "unreachable"))
        val registry = HealthRegistry()
        registry.register(healthCheck("db") {
            HealthResult(HealthStatus.DEGRADED, "replica lag", dependencies)
        })
        val report = registry.details()
        assertEquals(HealthStatus.DEGRADED, report.status)
        val check = report.checks.single()
        assertEquals("replica lag", check.message)
        assertEquals(dependencies, check.dependencies)
        assertNull(check.failure)
    }

    @Test
    fun startupProbeIsAggregatedSeparatelyAndChecksCanJoinMultipleProbes() = runTest {
        var migrated = false
        val registry = HealthRegistry()
        registry.register(healthCheck("migrations", probes = setOf(HealthProbe.STARTUP)) {
            if (migrated) HealthResult(HealthStatus.UP) else HealthResult(HealthStatus.DOWN, "pending")
        })
        assertEquals(HealthStatus.DOWN, registry.startup().status)
        assertEquals(HealthStatus.UP, registry.readiness().status)
        migrated = true
        assertEquals(HealthStatus.UP, registry.startup().status)

        val shared = HealthRegistry()
        shared.register(healthCheck("db", probes = setOf(HealthProbe.READINESS, HealthProbe.STARTUP)) {
            HealthResult(HealthStatus.UP)
        })
        assertEquals(listOf("db"), shared.readiness().checks.map { it.name })
        assertEquals(listOf("db"), shared.startup().checks.map { it.name })
        assertTrue(shared.liveness().checks.isEmpty())
    }

    @Test
    fun registrationUnregistrationReplacementAndSnapshotIsolation() = runTest {
        val registry = HealthRegistry()
        val check = healthCheck("db") { HealthResult(HealthStatus.UP) }
        registry.register(check)
        assertEquals(listOf("db"), registry.names())
        assertTrue(registry.unregister("db"))
        assertFalse(registry.unregister("db"))
        assertTrue(registry.readiness().checks.isEmpty())
        assertEquals(HealthStatus.UP, registry.readiness().status)

        registry.register(check)
        assertFailsWith<IllegalArgumentException> {
            registry.register(healthCheck("db") { HealthResult(HealthStatus.DOWN) })
        }
        registry.register(healthCheck("db") { HealthResult(HealthStatus.DOWN) }, replace = true)
        assertEquals(HealthStatus.DOWN, registry.readiness().status)

        val gate = CompletableDeferred<Unit>()
        val isolated = HealthRegistry()
        isolated.register(healthCheck("slow") {
            gate.await()
            HealthResult(HealthStatus.UP)
        })
        val pending = async { isolated.readiness() }
        testScheduler.runCurrent()
        assertTrue(isolated.unregister("slow"))
        gate.complete(Unit)
        val inFlight = pending.await()
        assertEquals(listOf("slow"), inFlight.checks.map { it.name })
        assertTrue(isolated.readiness().checks.isEmpty())
    }

    @Test
    fun invalidChecksAndTimeoutAreRejected() = runTest {
        val registry = HealthRegistry()
        assertFailsWith<IllegalArgumentException> {
            registry.register(healthCheck("bad name") { HealthResult(HealthStatus.UP) })
        }
        assertFailsWith<IllegalArgumentException> {
            registry.register(healthCheck("noprobe", probes = emptySet()) { HealthResult(HealthStatus.UP) })
        }
        assertFailsWith<IllegalArgumentException> {
            registry.register(healthCheck("badtimeout", timeout = Duration.ZERO) { HealthResult(HealthStatus.UP) })
        }
        assertFailsWith<IllegalArgumentException> { HealthRegistry(Duration.ZERO) }
    }

    @Test
    fun concurrentRegistrationReadsAndUnregistrationAreSafe() = runTest {
        val registry = HealthRegistry()
        withContext(Dispatchers.Default) {
            coroutineScope {
                repeat(50) { index ->
                    launch { registry.register(healthCheck("c$index") { HealthResult(HealthStatus.UP) }) }
                    launch { registry.readiness() }
                }
            }
        }
        assertEquals(50, registry.names().size)
        assertEquals(HealthStatus.UP, registry.readiness().status)
        val names = registry.names()
        withContext(Dispatchers.Default) {
            coroutineScope {
                for (name in names) {
                    launch {
                        assertTrue(registry.unregister(name))
                        registry.readiness()
                    }
                }
            }
        }
        assertTrue(registry.names().isEmpty())
    }
}
