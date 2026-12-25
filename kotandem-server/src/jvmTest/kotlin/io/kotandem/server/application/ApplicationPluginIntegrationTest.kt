package io.kotandem.server.application

import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.rpc.call.RpcInterceptor
import io.kotandem.server.transport.kotandem
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Project Name: KoTandem
 * Class Name: ApplicationPluginIntegrationTest
 * Description: 验证应用插件在 kotandemApplication 正式入口中自动合并配置白名单、支持离线预检、挂载健康路由与中间件并正常释放。
 */
class ApplicationPluginIntegrationTest {
    /**
     * Project Name: KoTandem
     * Class Name: DemoExternalClient
     * Description: 模拟外部服务客户端实例，用于验证插件依赖注入与关闭释放。
     */
    private data class DemoExternalClient(val endpoint: String, val tag: String)

    /**
     * Project Name: KoTandem
     * Class Name: DemoExternalConfig
     * Description: 模拟外部服务插件的可定制配置对象。
     */
    private class DemoExternalConfig {
        var tag: String = "default"
    }

    @Test
    fun mergesPluginConfigFieldsSupportsCheckConfigAndServesPluginRoutesWithMiddleware() {
        val temp = Files.createTempFile("kotandem-plugin-app", ".yaml")
        val port = ServerSocket(0).use { it.localPort }
        val originalOut = System.out
        try {
            Files.writeString(
                temp,
                """
                kotandem:
                  server:
                    host: 127.0.0.1
                    port: $port
                  externalDemo:
                    endpoint: https://partner.example.test
                """.trimIndent() + "\n",
            )
            val externalKey = ModuleKey<DemoExternalClient>("external.demo.client")
            val closed = mutableListOf<String>()
            val middlewareHits = mutableListOf<String>()
            val externalPlugin = externalServicePlugin(
                id = "external.demo",
                key = externalKey,
                createConfig = ::DemoExternalConfig,
                requires = setOf("kotandem.health"),
                configFields = mapOf("externalDemo.endpoint" to "EXTERNAL_DEMO_ENDPOINT"),
                dependencies = listOf(HealthRegistryKey),
                validate = { cfg, _ ->
                    val endpoint = cfg["EXTERNAL_DEMO_ENDPOINT"]
                    if (endpoint.isNullOrBlank() || !endpoint.startsWith("https://")) {
                        throw InvalidSetting("EXTERNAL_DEMO_ENDPOINT")
                    }
                },
                close = { client -> closed.add("${client.endpoint}:${client.tag}") },
            ) { cfg, pluginCfg ->
                val client = DemoExternalClient(cfg["EXTERNAL_DEMO_ENDPOINT"]!!, pluginCfg.tag)
                this[HealthRegistryKey].register("externalDemo") {
                    HealthCheckResult(healthy = true, detail = client.tag)
                }
                client
            }
            val tracePlugin = createApplicationPlugin(id = "obs.trace", requires = setOf("external.demo")) {
                middleware { services ->
                    val tag = services[externalKey].tag
                    RpcInterceptor { call, next ->
                        middlewareHits.add("${call.procedure}:$tag")
                        next()
                    }
                }
            }

            // 1. --check-config 自动识别插件声明的 externalDemo.endpoint 并通过离线预检，不创建真实客户端。
            val checkBuffer = ByteArrayOutputStream()
            System.setOut(PrintStream(checkBuffer, true, Charsets.UTF_8))
            kotandemApplication(
                args = arrayOf("--config", temp.toString(), "--check-config"),
                plugins = listOf(HealthPlugin, externalPlugin, tracePlugin),
            ) {
                install(HealthPlugin) { path = "/healthz" }
                install(externalPlugin) { tag = "prod-sdk" }
                start { error("check-config must not launch server") }
            }
            val checkOutput = checkBuffer.toString(Charsets.UTF_8)
            assertTrue(""""event":"config.valid"""" in checkOutput, checkOutput)
            assertTrue(""""kotandem.health.registry"""" in checkOutput, checkOutput)
            assertTrue(""""external.demo.client"""" in checkOutput, checkOutput)
            assertTrue(closed.isEmpty())

            // 2. 真实在 JVM 上启动 HTTP 服务，访问插件挂载的 GET /healthz，验证中间件和关闭释放。
            System.setOut(originalOut)
            val ready = CompletableDeferred<Unit>()
            var status = 0
            var body = ""
            kotandemApplication(
                args = arrayOf("--config", temp.toString()),
                plugins = listOf(HealthPlugin, externalPlugin, tracePlugin),
            ) {
                install(HealthPlugin) { path = "/healthz" }
                install(externalPlugin) { tag = "prod-sdk" }
                start {
                    val services = this
                    coroutineScope {
                        val serverJob = launch(Dispatchers.IO) {
                            kotandem(
                                port = server.port,
                                host = server.host,
                                authenticate = { null },
                                onReady = { ready.complete(Unit) },
                            ) {
                                applyPluginMiddleware(this, services)
                                bindPluginRoutes(this, services)
                            }
                        }
                        withTimeout(10_000) {
                            ready.await()
                            val connection = URI("http://127.0.0.1:$port/healthz").toURL().openConnection() as HttpURLConnection
                            connection.connectTimeout = 2_000
                            connection.readTimeout = 2_000
                            status = connection.responseCode
                            body = connection.inputStream.bufferedReader().use { it.readText() }
                            connection.disconnect()
                        }
                        serverJob.cancel()
                        serverJob.join()
                    }
                }
            }
            assertEquals(200, status)
            assertTrue(""""status":"ok"""" in body, body)
            assertTrue(""""externalDemo":"prod-sdk"""" in body, body)
            assertEquals(listOf("kotandem.health.check:prod-sdk"), middlewareHits)
            assertEquals(listOf("https://partner.example.test:prod-sdk"), closed)
        } finally {
            System.setOut(originalOut)
            Files.deleteIfExists(temp)
        }
    }
}
