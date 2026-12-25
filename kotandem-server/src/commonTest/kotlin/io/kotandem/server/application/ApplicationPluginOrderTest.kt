package io.kotandem.server.application

import io.kotandem.config.source.ServerSettings
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.core.lifecycle.Plugin
import io.kotandem.core.lifecycle.resource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: ApplicationPluginOrderTest
 * Description: 验证应用插件的拓扑排序、版本与循环校验、配置白名单合并、外部服务封装和健康探针注册表。
 */
class ApplicationPluginOrderTest {
    private fun testConfig(values: Map<String, String> = emptyMap()): Configuration = Configuration { key ->
        if (key == "KOTANDEM_ENV") "test" else values[key.removePrefix("KOTANDEM_TEST_").removePrefix("KOTANDEM_")]
    }

    @Test
    fun ordersPluginsByRequiresAndMinimumVersionsAndRejectsCycles() {
        val log = mutableListOf<String>()
        val base = createApplicationPlugin(id = "base", apiVersion = 2) {
            modules { provide(ModuleKey<String>("base.val")) { log.add("base"); "ok" } }
        }
        val mid = createApplicationPlugin(id = "mid", requires = setOf("base"), minimumVersions = mapOf("base" to 2)) {
            modules { provide(ModuleKey<String>("mid.val")) { log.add("mid"); "ok" } }
        }
        val leaf = createApplicationPlugin(id = "leaf", requires = setOf("mid")) {
            modules { provide(ModuleKey<String>("leaf.val")) { log.add("leaf"); "ok" } }
        }
        val ordered = orderApplicationPlugins(
            listOf(
                InstalledApplicationPlugin(leaf, {}, true),
                InstalledApplicationPlugin(mid, {}, true),
                InstalledApplicationPlugin(base, {}, true),
            ),
        )
        assertEquals(listOf("base", "mid", "leaf"), ordered.map { it.id })

        val badVersion = createApplicationPlugin(id = "bad", minimumVersions = mapOf("base" to 3)) {}
        assertFailsWith<IllegalArgumentException> {
            orderApplicationPlugins(
                listOf(
                    InstalledApplicationPlugin(base, {}, true),
                    InstalledApplicationPlugin(badVersion, {}, true),
                ),
            )
        }

        val a = createApplicationPlugin(id = "a", requires = setOf("b")) {}
        val b = createApplicationPlugin(id = "b", requires = setOf("a")) {}
        val cycle = assertFailsWith<IllegalArgumentException> {
            orderApplicationPlugins(
                listOf(
                    InstalledApplicationPlugin(a, {}, true),
                    InstalledApplicationPlugin(b, {}, true),
                ),
            )
        }
        assertTrue("cycle" in cycle.message.orEmpty().lowercase())
    }

    @Test
    fun mergesPluginFieldsAndRejectsCollisions() {
        val p1 = createApplicationPlugin(id = "p1", configFields = mapOf("ext.a" to "EXT_A")) {}
        val p2 = createApplicationPlugin(id = "p2", configFields = mapOf("ext.b" to "EXT_B")) {}
        assertEquals(mapOf("ext.a" to "EXT_A", "ext.b" to "EXT_B"), pluginFields(p1, p2))

        val dupPath = createApplicationPlugin(id = "p3", configFields = mapOf("ext.a" to "EXT_C")) {}
        assertFailsWith<IllegalArgumentException> { pluginFields(p1, dupPath) }

        val dupKey = createApplicationPlugin(id = "p4", configFields = mapOf("ext.c" to "EXT_A")) {}
        assertFailsWith<IllegalArgumentException> { pluginFields(p1, dupKey) }
    }

    @Test
    fun runsExternalServicePluginLifecycleAndOfflineValidation() = runTest {
        val events = mutableListOf<String>()
        val clientKey = ModuleKey<String>("external.demo")
        val demoPlugin = externalServicePlugin(
            id = "external.demo",
            key = clientKey,
            requires = setOf("kotandem.health"),
            dependencies = listOf(HealthRegistryKey),
            validate = { cfg ->
                if (cfg["DEMO_ENDPOINT"].isNullOrBlank()) throw InvalidSetting("DEMO_ENDPOINT")
            },
            close = { value -> events.add("close:$value") },
        ) { cfg ->
            val endpoint = cfg["DEMO_ENDPOINT"]!!
            events.add("create:$endpoint")
            this[HealthRegistryKey].register("demo") { HealthCheckResult(true, "connected") }
            endpoint
        }

        val scope = CoroutineScope(Job())
        try {
            // 缺少必需配置时，离线预检应失败且不创建外部客户端。
            val invalidApp = KoTandemApplication(testConfig(), ServerSettings(testConfig()), scope)
            invalidApp.install(HealthPlugin)
            invalidApp.install(demoPlugin)
            invalidApp.start { error("must not run") }
            assertFailsWith<InvalidSetting> { invalidApp.launch(checkOnly = true) }
            assertTrue(events.isEmpty())

            // 配置合法时按顺序装配、注入依赖并支持自定义资源与逆序释放。
            val cfg = testConfig(mapOf("DEMO_ENDPOINT" to "https://api.demo.local"))
            val app = KoTandemApplication(cfg, ServerSettings(cfg), scope)
            app.install(HealthPlugin)
            app.install(demoPlugin)
            app.install(
                createApplicationPlugin(id = "worker", requires = setOf("external.demo")) {
                    lifecycle(
                        object : Plugin {
                            override val id: String = "core.native.lib"
                            override fun start(): AutoCloseable {
                                events.add("core:start")
                                return AutoCloseable { events.add("core:close") }
                            }
                        },
                    )
                    resources { services ->
                        register(ModuleKey("worker.loop")) {
                            val target = services[clientKey]
                            resource(
                                start = { events.add("res:start:$target") },
                                close = { events.add("res:close") },
                            )
                        }
                    }
                },
            )
            var report: HealthReport? = null
            app.start {
                events.add("run:${this[clientKey]}")
                report = this[HealthRegistryKey].evaluate()
            }
            app.launch(checkOnly = false)

            assertEquals("ok", report?.status)
            assertEquals(mapOf("demo" to "connected"), report?.checks)
            assertEquals(
                listOf(
                    "core:start",
                    "create:https://api.demo.local",
                    "res:start:https://api.demo.local",
                    "run:https://api.demo.local",
                    "res:close",
                    "close:https://api.demo.local",
                    "core:close",
                ),
                events,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun healthRegistryIsolatesFailingProbesAndRespectsIncludeChecks() = runTest {
        val registry = HealthRegistry()
        registry.register("db") { HealthCheckResult(true, "ready") }
        registry.register("cache") { error("timeout") }
        val full = registry.evaluate(includeChecks = true)
        assertEquals("degraded", full.status)
        assertEquals(mapOf("db" to "ready", "cache" to "error"), full.checks)

        val compact = registry.evaluate(includeChecks = false)
        assertEquals("degraded", compact.status)
        assertTrue(compact.checks.isEmpty())
    }
}
