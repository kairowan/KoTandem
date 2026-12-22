package io.kotandem.core.lifecycle

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Project Name: KoTandem
 * Class Name: ResourceTest
 * Description: 验证统一资源的依赖顺序、回滚、取消清理、关闭超时汇总和幂等语义。
 */
class ResourceTest {
    private fun tracked(events: MutableList<String>, name: String, close: suspend () -> Unit = {}) =
        resource(
            start = { events += "+$name" },
            close = {
                events += "-$name"
                close()
            },
        )

    @Test
    fun resourcesStartByDependencyAndCloseInReverseRegistrationOrder() = runTest {
        val events = mutableListOf<String>()
        val db = ModuleKey<Resource>("db")
        val cache = ModuleKey<Resource>("cache")
        val api = ModuleKey<Resource>("api")
        val registry = resources {
            register(api, db, cache) { tracked(events, "api") }
            register(db) { tracked(events, "db") }
            register(cache, db) { tracked(events, "cache") }
        }
        assertEquals(listOf("db", "cache", "api"), registry.order())
        assertTrue(events.isEmpty())
        registry.use {
            events += "serve"
            assertSame(this[db], this[db])
        }
        assertEquals(listOf("+db", "+cache", "+api", "serve", "-api", "-cache", "-db"), events)
    }

    @Test
    fun failedStartupReleasesStartedResourcesInReverseWithSuppressedErrors() = runTest {
        val events = mutableListOf<String>()
        val first = ModuleKey<Resource>("first")
        val second = ModuleKey<Resource>("second")
        val failing = ModuleKey<Resource>("failing")
        val failure = assertFailsWith<IllegalStateException> {
            resources {
                register(first) {
                    resource(start = { events += "+first" }, close = {
                        events += "-first"
                        error("close first")
                    })
                }
                register(second, first) { tracked(events, "second") }
                register(failing, second) {
                    object : Resource {
                        override suspend fun start() {
                            events += "+failing"
                            error("start failed")
                        }

                        override suspend fun close() {
                            events += "-failing"
                        }
                    }
                }
            }.use { fail("run must not execute") }
        }
        assertEquals("start failed", failure.message)
        assertEquals(listOf("+first", "+second", "+failing", "-second", "-first"), events)
        assertEquals(listOf("close first"), failure.suppressedExceptions.map { it.message })
    }

    @Test
    fun cancellationWaitsForCleanupAndClosesInReverse() = runTest {
        val events = mutableListOf<String>()
        val ready = CompletableDeferred<Unit>()
        val job = launch {
            resources {
                register(ModuleKey<Resource>("a")) {
                    resource(start = { events += "+a" }, close = {
                        delay(10)
                        events += "-a"
                    })
                }
                register(ModuleKey<Resource>("b")) { tracked(events, "b") }
            }.use {
                ready.complete(Unit)
                awaitCancellation()
            }
        }
        ready.await()
        job.cancelAndJoin()
        assertEquals(listOf("+a", "+b", "-b", "-a"), events)
    }

    @Test
    fun cancellationDuringStartupReleasesAlreadyStartedResources() = runTest {
        val events = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        val first = ModuleKey<Resource>("first")
        val second = ModuleKey<Resource>("second")
        val job = launch {
            resources {
                register(first) { tracked(events, "first") }
                register(second, first) {
                    object : Resource {
                        override suspend fun start() {
                            events += "+second"
                            started.complete(Unit)
                            awaitCancellation()
                        }

                        override suspend fun close() {
                            events += "-second"
                        }
                    }
                }
            }.use { fail("run must not execute") }
        }
        started.await()
        job.cancelAndJoin()
        assertEquals(listOf("+first", "+second", "-first"), events)
    }

    @Test
    fun closeTimeoutContinuesRemainingResourcesAndAggregatesFailures() = runTest {
        val events = mutableListOf<String>()
        val slow = ModuleKey<Resource>("slow")
        val failing = ModuleKey<Resource>("failing")
        val fast = ModuleKey<Resource>("fast")
        val failure = assertFailsWith<IllegalStateException> {
            resources(closeTimeout = 100.milliseconds) {
                register(fast) { tracked(events, "fast") }
                register(slow, fast) {
                    resource(start = { events += "+slow" }, close = {
                        events += "-slow"
                        delay(5.seconds)
                    })
                }
                register(failing, slow) {
                    resource(start = { events += "+failing" }, close = {
                        events += "-failing"
                        error("close failing")
                    })
                }
            }.use { error("run failed") }
        }
        assertEquals("run failed", failure.message)
        assertEquals(listOf("+fast", "+slow", "+failing", "-failing", "-slow", "-fast"), events)
        assertEquals(2, failure.suppressedExceptions.size)
        assertEquals("close failing", failure.suppressedExceptions[0].message)
        val timeout = assertIs<ResourceCloseTimeoutException>(failure.suppressedExceptions[1])
        assertEquals("slow", timeout.resource)
        assertEquals(100.milliseconds, timeout.timeout)
    }

    @Test
    fun closeTimeoutWithoutPrimaryFailureIsThrownAfterRemainingResourcesClose() = runTest {
        val events = mutableListOf<String>()
        val slow = ModuleKey<Resource>("slow")
        val other = ModuleKey<Resource>("other")
        val failure = assertFailsWith<ResourceCloseTimeoutException> {
            resources(closeTimeout = 50.milliseconds) {
                register(other) { tracked(events, "other") }
                register(slow) {
                    resource(start = { events += "+slow" }, close = { awaitCancellation() })
                }
            }.use { events += "serve" }
        }
        assertEquals("slow", failure.resource)
        assertEquals(listOf("+other", "+slow", "serve", "-other"), events)
    }

    @Test
    fun closeIsIdempotentForLambdaAndAutoCloseableAdapters() = runTest {
        var lambdaCloses = 0
        var autoCloses = 0
        val lambda = resource(close = { lambdaCloses++ })
        val auto = AutoCloseable { autoCloses++ }.asResource()
        lambda.close()
        lambda.close()
        auto.close()
        auto.close()
        assertEquals(1, lambdaCloses)
        assertEquals(1, autoCloses)
    }

    @Test
    fun registryUseStartsFreshResourcesAndClosesEachOnce() = runTest {
        val events = mutableListOf<String>()
        val registry = resources {
            register(ModuleKey<Resource>("shared")) { tracked(events, "shared") }
        }
        registry.use { }
        registry.use { }
        assertEquals(listOf("+shared", "-shared", "+shared", "-shared"), events)
    }

    @Test
    fun autoCloseableAndPluginAdaptersParticipateInResourceLifecycle() = runTest {
        val events = mutableListOf<String>()
        val closeable = ModuleKey<AutoCloseable>("closeable")
        val pluginKey = ModuleKey<Resource>("plugin")
        val plugin = object : Plugin {
            override val id: String = "plugin"

            override fun start(): AutoCloseable {
                events += "+plugin"
                return AutoCloseable { events += "-plugin" }
            }
        }
        withResources(configure = {
            registerCloseable(closeable) {
                events += "+closeable"
                AutoCloseable { events += "-closeable" }
            }
            register(pluginKey) { plugin.asResource() }
        }) {
            events += "serve"
        }
        assertEquals(listOf("+closeable", "+plugin", "serve", "-plugin", "-closeable"), events)
    }

    @Test
    fun moduleResourceExtensionUsesExistingWithModulesSemantics() = runTest {
        val events = mutableListOf<String>()
        val first = ModuleKey<Resource>("first")
        val second = ModuleKey<Resource>("second")
        withModules({
            resource(second, first) { tracked(events, "second") }
            resource(first) { tracked(events, "first") }
        }) {
            events += "serve"
            assertSame(this[first], this[first])
        }
        assertEquals(listOf("+first", "+second", "serve", "-second", "-first"), events)
    }

    @Test
    fun invalidCloseTimeoutsAndDependenciesAreRejectedBeforeStarting() {
        assertFailsWith<IllegalArgumentException> { ResourceRegistry(0.seconds) }
        assertFailsWith<IllegalArgumentException> {
            resources {
                register(ModuleKey<Resource>("bad"), ModuleKey<Resource>("missing")) { fail() }
            }.order()
        }
    }
}
