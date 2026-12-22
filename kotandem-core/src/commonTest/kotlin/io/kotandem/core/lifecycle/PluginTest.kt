package io.kotandem.core.lifecycle

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Project Name: KoTandem
 * Class Name: PluginTest
 * Description: 验证插件依赖检查、启动顺序和失败时的资源回收。
 */
class PluginTest {
    private val events = mutableListOf<String>()

    private fun plugin(name: String, dependencies: Set<String> = emptySet(), failStart: Boolean = false) =
        object : Plugin {
            override val id = name
            override val requires = dependencies
            override fun start(): AutoCloseable {
                events.add("+$name")
                if (failStart) error("start")
                return AutoCloseable { events.add("-$name") }
            }
        }

    @Test
    fun dependencyRunsFirstAndClosesLast() = runTest {
        val plugins = listOf(plugin("routes", setOf("db")), plugin("db"))
        assertEquals(listOf("db", "routes"), pluginOrder(plugins))
        assertTrue(events.isEmpty())
        withPlugins(plugins) { events.add("serve") }
        assertEquals(listOf("+db", "+routes", "serve", "-routes", "-db"), events)
    }

    @Test
    fun invalidGraphsNeverStart() = runTest {
        for (plugins in listOf(
            listOf(plugin("a"), plugin("a")),
            listOf(plugin("a"), plugin("b", setOf("c"))),
            listOf(plugin("a", setOf("b")), plugin("b", setOf("a"))),
        )) {
            assertFailsWith<IllegalArgumentException> { withPlugins(plugins) { fail() } }
        }
        assertTrue(events.isEmpty())
    }

    @Test
    fun versionRequirementOrdersDependenciesAndRejectsIncompatibleApis() = runTest {
        val consumer = object : Plugin {
            override val id = "consumer"
            override val minimumVersions = mapOf("driver" to 2)
            override fun start(): AutoCloseable = plugin(id).start()
        }
        assertFailsWith<IllegalArgumentException> {
            withPlugins(listOf(consumer, plugin("driver"))) { fail() }
        }
        assertTrue(events.isEmpty())
        val driver = object : Plugin by plugin("driver") {
            override val apiVersion = 2
        }
        withPlugins(listOf(consumer, driver)) { events.add("serve") }
        assertEquals(listOf("+driver", "+consumer", "serve", "-consumer", "-driver"), events)
    }

    @Test
    fun partialStartupRollsBack() = runTest {
        val plugins = listOf(plugin("a"), plugin("b", failStart = true))
        assertFailsWith<IllegalStateException> { withPlugins(plugins) { fail() } }
        assertEquals(listOf("+a", "+b", "-a"), events)
    }
}
