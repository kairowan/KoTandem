package io.kotandem.server.application

import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.core.lifecycle.Resource
import io.kotandem.core.lifecycle.ResourceCloseTimeoutException
import io.kotandem.core.lifecycle.resource
import io.kotandem.core.lifecycle.withModules
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.milliseconds

private val moduleValue = ModuleKey<String>("module-value")
private val first = ModuleKey<Resource>("first")
private val second = ModuleKey<Resource>("second")
private val slow = ModuleKey<Resource>("slow")

/**
 * Project Name: KoTandem
 * Class Name: ApplicationResourcesTest
 * Description: 验证应用资源声明在模块服务可见后启动、按声明顺序运行并以逆序关闭，包括失败与关闭超时。
 */
class ApplicationResourcesTest {
    @Test
    fun resourcesSeeModuleServicesStartInOrderAndCloseInReverse() = runBlocking {
        val events = mutableListOf<String>()
        val resources = ApplicationResources()
        resources.add { services ->
            register(first) {
                val value = services[moduleValue]
                resource(
                    start = { events += "start:first:$value" },
                    close = { events += "close:first" },
                )
            }
            register(second) {
                resource(start = { events += "start:second" }, close = { events += "close:second" })
            }
        }
        val result = withModules({ provide(moduleValue) { "ready" } }) {
            val services = this
            resources.use(services) {
                assertEquals("ready", this[moduleValue])
                events += "run"
                "done"
            }
        }
        assertEquals("done", result)
        assertEquals(
            listOf("start:first:ready", "start:second", "run", "close:second", "close:first"),
            events,
        )
    }

    @Test
    fun runFailureKeepsPrimaryExceptionAndClosesStartedResources() = runBlocking {
        val events = mutableListOf<String>()
        val resources = ApplicationResources()
        resources.add {
            register(first) { resource(close = { events += "close:first" }) }
            register(second) { resource(close = { events += "close:second" }) }
        }
        val failure = try {
            withModules({ provide(moduleValue) { "ready" } }) {
                val services = this
                resources.use(services) {
                    events += "run"
                    error("boom")
                }
            }
            null
        } catch (error: IllegalStateException) {
            error
        }
        assertEquals("boom", failure?.message)
        assertEquals(listOf("run", "close:second", "close:first"), events)
    }

    @Test
    fun slowCloseTimesOutAndStillClosesEarlierResources() = runBlocking {
        val events = mutableListOf<String>()
        val resources = ApplicationResources(closeTimeout = 50.milliseconds)
        resources.add {
            register(slow) {
                resource(
                    close = {
                        events += "close:slow"
                        delay(5_000)
                    },
                )
            }
            register(second) { resource(close = { events += "close:second" }) }
        }
        var failure: Throwable? = null
        try {
            withModules({ provide(moduleValue) { "ready" } }) {
                val services = this
                resources.use(services) { events += "run" }
            }
        } catch (error: Throwable) {
            failure = error
        }
        assertTrue(failure is ResourceCloseTimeoutException, "unexpected failure: $failure")
        assertEquals(listOf("run", "close:second", "close:slow"), events)
    }

    @Test
    fun withoutDeclarationsRunsActionDirectly() = runBlocking {
        val resources = ApplicationResources()
        val value = withModules({ provide(moduleValue) { "ready" } }) {
            val services = this
            resources.use(services) { this[moduleValue] }
        }
        assertEquals("ready", value)
    }
}
