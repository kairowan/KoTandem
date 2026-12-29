package io.kotandem.server.transport

import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import io.kotandem.server.application.HealthPlugin
import io.kotandem.server.application.kotandemApplication
import io.kotandem.server.application.runApplication
import io.kotandem.server.plugin.DevStudioPlugin
import io.kotandem.server.plugin.StaticFilesPlugin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: StaticFilesAndDevStudioTest
 * Description: 验证静态资源托管的防路径穿越、ETag 304、SPA 回退，以及 DevStudioPlugin 内嵌 /_dev HTML 控制台与生产拒绝。
 */
class StaticFilesAndDevStudioTest {
    @Test
    fun resolverBlocksPathTraversalSymlinkEscapeAndReservedPaths() {
        val root = Files.createTempDirectory("kotandem-static-root")
        val outside = Files.createTempFile("kotandem-secret", ".txt")
        try {
            Files.writeString(outside, "top-secret")
            Files.writeString(root.resolve("index.html"), "<html><body>KoTandem App</body></html>")
            Files.createDirectories(root.resolve("assets"))
            Files.writeString(root.resolve("assets/app.js"), "console.log('ok');")
            runCatching { Files.createSymbolicLink(root.resolve("leak.txt"), outside) }

            val resolver = StaticFileResolver(
                StaticFilesConfig(
                    rootDirectory = root.toString(),
                    spaFallback = true,
                ),
            )

            val index = assertNotNull(resolver.resolve("/"))
            assertEquals("text/html; charset=utf-8", index.contentType)
            assertTrue("KoTandem App" in index.bytes.decodeToString())

            val js = assertNotNull(resolver.resolve("/assets/app.js"))
            assertEquals("text/javascript; charset=utf-8", js.contentType)

            // SPA 无扩展名路径回退 index.html，带扩展名缺失文件不回退
            val spa = assertNotNull(resolver.resolve("/dashboard/settings"))
            assertTrue("KoTandem App" in spa.bytes.decodeToString())
            assertNull(resolver.resolve("/assets/missing.js"))

            // 路径穿越、编码穿越、符号链接逃逸与保留路径全部拒绝
            assertNull(resolver.resolve("/../secret.txt"))
            assertNull(resolver.resolve("/%2e%2e/secret.txt"))
            assertNull(resolver.resolve("/assets/../../etc/passwd"))
            assertNull(resolver.resolve("/leak.txt"))
            assertNull(resolver.resolve("/health"))
            assertNull(resolver.resolve("/rpc/v1.user.get"))
            assertNull(resolver.resolve("/_dev"))
        } finally {
            outside.toFile().delete()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun servesStaticFilesWithEtag304AndEmbeddedDevStudioUiOverHttp() = runBlocking {
        val root = Files.createTempDirectory("kotandem-http-static")
        try {
            Files.writeString(root.resolve("index.html"), "<!doctype html><h1>SPA Home</h1>")
            Files.writeString(root.resolve("style.css"), "body { color: #fff; }")

            val ready = CompletableDeferred<Int>()
            coroutineScope {
                val job = launch(Dispatchers.Default) {
                    kotandem(
                        port = 0,
                        authenticate = { null },
                        staticFiles = StaticFilesConfig(
                            rootDirectory = root.toString(),
                            spaFallback = true,
                        ),
                        devStudioUi = "/_dev" to "/_dev/snapshot",
                        onReady = { ready.complete(it) },
                    ) {}
                }
                val port = withTimeout(10_000) { ready.await() }
                try {
                    // 1. 静态 CSS 获取 + ETag 304 协商
                    val cssRes = httpGet("http://127.0.0.1:$port/style.css")
                    assertEquals(200, cssRes.status)
                    assertEquals("nosniff", cssRes.headers["X-Content-Type-Options"])
                    val etag = assertNotNull(cssRes.headers["ETag"])
                    assertTrue("body { color: #fff; }" in cssRes.body)

                    val notModified = httpGet("http://127.0.0.1:$port/style.css", mapOf("If-None-Match" to etag))
                    assertEquals(304, notModified.status)

                    // 2. SPA 回退与 /health 保留路由不被劫持
                    val spa = httpGet("http://127.0.0.1:$port/orders/42")
                    assertEquals(200, spa.status)
                    assertTrue("SPA Home" in spa.body)

                    val health = httpGet("http://127.0.0.1:$port/health")
                    assertEquals(200, health.status)
                    assertTrue("""{"status":"ok"}""" in health.body)

                    // 3. 嵌入式 /_dev HTML 控制台
                    val devUi = httpGet("http://127.0.0.1:$port/_dev")
                    assertEquals(200, devUi.status)
                    assertTrue("KoTandem Dev Studio" in devUi.body)
                    assertTrue("/_dev/snapshot" in devUi.body)
                } finally {
                    job.cancel()
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun devStudioAndStaticFilesPluginsValidateCorrectlyInApplicationPreflight() = runTest {
        val devConfig = Files.createTempFile("kotandem-dev-static", ".yaml")
        val staticDir = Files.createTempDirectory("kotandem-app-static")
        val port = ServerSocket(0).use { it.localPort }
        try {
            val prodEnv = Configuration { key -> if (key == "KOTANDEM_ENV") "production" else null }
            assertFailsWith<InvalidSetting> {
                runApplication(
                    configuration = prodEnv,
                    checkOnly = true,
                    plugins = listOf(DevStudioPlugin),
                ) {
                    install(DevStudioPlugin) { enableUi = true }
                    start { error("must fail preflight") }
                }
            }

            Files.writeString(
                devConfig,
                """
                kotandem:
                  server:
                    host: 127.0.0.1
                    port: $port
                  static:
                    root: ${staticDir.toAbsolutePath()}
                    spaFallback: true
                """.trimIndent() + "\n",
            )
            kotandemApplication(
                args = arrayOf("--config", devConfig.toString(), "--check-config"),
                plugins = listOf(HealthPlugin, DevStudioPlugin, StaticFilesPlugin),
            ) {
                install(HealthPlugin)
                install(DevStudioPlugin) {
                    includeHealth = true
                    enableUi = true
                }
                install(StaticFilesPlugin)
                start { error("check-config must not launch server") }
            }
        } finally {
            devConfig.toFile().delete()
            staticDir.toFile().deleteRecursively()
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: SimpleHttpResponse
     * Description: 保存本地 HTTP 测试请求的响应状态、头与文本正文。
     */
    private data class SimpleHttpResponse(
        val status: Int,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): SimpleHttpResponse {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        val status = conn.responseCode
        val stream = if (status in 200..399) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        val respHeaders = linkedMapOf<String, String>()
        for ((k, v) in conn.headerFields) {
            if (k != null && !v.isNullOrEmpty()) respHeaders[k] = v.first()
        }
        conn.disconnect()
        return SimpleHttpResponse(status, respHeaders, body)
    }
}
