package io.kotandem.example.engineering.backend.bootstrap

import io.kotandem.example.engineering.server.plugin.Plugin
import io.kotandem.example.engineering.server.plugin.withPlugins
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Project Name: KoTandem
 * Class Name: AssemblyTest
 * Description: 验证入口注入的日志、插件启动顺序和异常时的资源回收。
 */
class AssemblyTest {
    @Test
    fun injectedLogReceivesOnlyLifecycleEvents() {
        val messages = mutableListOf<String>()
        runBackend { messages.add(it.code) }
        assertEquals(listOf("monitor.started", "server.ready", "monitor.stopped"), messages)
    }

    private val calls = mutableListOf<String>()

    private fun plugin(name: String, failStart: Boolean = false, failClose: Boolean = false) =
        object : Plugin {
            override val id = name
            override fun start(): AutoCloseable {
                calls.add("+$id")
                if (failStart) error("start $id")
                return AutoCloseable {
                    calls.add("-$id")
                    if (failClose) error("close $id")
                }
            }
        }

    @Test
    fun duplicateRegistrationFailsBeforeStartup() {
        assertFailsWith<IllegalArgumentException> {
            withPlugins(listOf(plugin("a"), plugin("a"))) { fail() }
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun startupFailureRollsBackAndPreservesBothErrors() {
        val plugins = listOf(plugin("a"), plugin("b", failClose = true), plugin("c", failStart = true))
        val failure = assertFailsWith<IllegalStateException> { withPlugins(plugins) { fail() } }
        assertEquals("start c", failure.message)
        assertEquals("close b", failure.suppressedExceptions.single().message)
        assertEquals(listOf("+a", "+b", "+c", "-b", "-a"), calls)
    }

    @Test
    fun servingFailureStillClosesPlugins() {
        assertFailsWith<IllegalStateException> { withPlugins(listOf(plugin("a"))) { error("serve") } }
        assertEquals(listOf("+a", "-a"), calls)
    }
}
