package io.kotandem.server.plugin

import io.kotandem.core.audit.AuditResult
import io.kotandem.server.application.HealthPlugin
import io.kotandem.server.application.LiveSyncHubKey
import io.kotandem.server.application.LiveSyncPlugin
import io.kotandem.server.application.kotandemApplication
import io.kotandem.server.transport.kotandem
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
 * Class Name: SignaturePluginsHttpIntegrationTest
 * Description: 在真实 JVM HTTP 服务上端到端验证版本门禁、功能开关、HMAC Webhook、流量录制与开发台 /_dev/snapshot 聚合视图。
 */
class SignaturePluginsHttpIntegrationTest {
    @Test
    fun servesGovernanceWebhookTrafficAndDevStudioSnapshotEndToEnd() {
        val temp = Files.createTempFile("kotandem-signature-plugins", ".yaml")
        val port = ServerSocket(0).use { it.localPort }
        try {
            val secret = "whsec_live_integration_secret_123456"
            Files.writeString(
                temp,
                """
                kotandem:
                  application:
                    environment: development
                  server:
                    host: 127.0.0.1
                    port: $port
                  appVersion:
                    minimum: 2.0.0
                    latest: 2.3.0
                  stripeWebhook:
                    secret: $secret
                """.trimIndent() + "\n",
            )
            val receivedEvents = mutableListOf<String>()
            val auditSink = InMemoryAuditSink()
            val stripeWebhook = webhookPlugin(
                id = "external.stripe.webhook",
                path = "/webhooks/stripe",
                secretConfigPath = "stripeWebhook.secret",
                secretSettingKey = "STRIPE_WEBHOOK_SECRET",
            ) { envelope, _ ->
                receivedEvents.add(envelope.eventId)
            }
            val ready = CompletableDeferred<Unit>()
            var versionBody = ""
            var flagsBody = ""
            var firstWebhookBody = ""
            var dupWebhookBody = ""
            var studioBody = ""

            kotandemApplication(
                args = arrayOf("--config", temp.toString()),
                plugins = listOf(
                    HealthPlugin,
                    LiveSyncPlugin,
                    AuditPlugin,
                    AppVersionGatePlugin,
                    TandemFlagsPlugin,
                    TrafficRecorderPlugin,
                    stripeWebhook,
                    DevStudioPlugin,
                ),
            ) {
                install(AuditPlugin) { sink = auditSink }
                install(TandemFlagsPlugin) {
                    initialFlags["new_checkout"] = true
                    publishToLiveSync = true
                }
                install(DevStudioPlugin) {
                    includeHealth = true
                    includeLiveSync = true
                    includeFlags = true
                    includeAppVersion = true
                    includeTraffic = true
                    this.auditSink = auditSink
                }
                start {
                    val services = this
                    services[AuditLogKey].record("studio.boot", AuditResult.SUCCESS, targetType = "system")
                    services[LiveSyncHubKey].topic<String>("orders").publish("order-1")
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
                            versionBody = httpGet("http://127.0.0.1:$port/tandem/version?version=1.5.0")
                            flagsBody = httpGet("http://127.0.0.1:$port/tandem/flags")

                            val nowSec = System.currentTimeMillis() / 1000L
                            val payload = """{"id":"ch_1"}"""
                            val verifier = WebhookVerifier(secret)
                            val sig = verifier.computeSignature(nowSec, payload)
                            val webhookJson =
                                """{"eventId":"evt_live_1","timestampSeconds":$nowSec,"signature":"$sig","payload":"{\"id\":\"ch_1\"}"}"""
                            firstWebhookBody = httpPost("http://127.0.0.1:$port/webhooks/stripe", webhookJson)
                            dupWebhookBody = httpPost("http://127.0.0.1:$port/webhooks/stripe", webhookJson)

                            studioBody = httpGet("http://127.0.0.1:$port/_dev/snapshot")
                        }
                        serverJob.cancel()
                        serverJob.join()
                    }
                }
            }

            assertTrue(""""upgradeRequired":true""" in versionBody, versionBody)
            assertTrue(""""new_checkout":true""" in flagsBody, flagsBody)
            assertTrue(""""accepted":true""" in firstWebhookBody && """"duplicate":true""" !in firstWebhookBody, firstWebhookBody)
            assertTrue(""""accepted":true""" in dupWebhookBody && """"duplicate":true""" in dupWebhookBody, dupWebhookBody)
            assertEquals(listOf("evt_live_1"), receivedEvents)
            assertTrue(""""environment":"development"""" in studioBody, studioBody)
            assertTrue(""""minimumAppVersion":"2.0.0"""" in studioBody, studioBody)
            assertTrue(""""orders"""" in studioBody, studioBody)
            assertTrue(""""studio.boot"""" in studioBody, studioBody)
            assertTrue(""""kotandem.version.check"""" in studioBody, studioBody)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun httpGet(url: String): String {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.connectTimeout = 2_000
        conn.readTimeout = 2_000
        try {
            assertEquals(200, conn.responseCode)
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPost(url: String, body: String): String {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 2_000
        conn.readTimeout = 2_000
        conn.setRequestProperty("Content-Type", "application/json")
        try {
            conn.outputStream.bufferedWriter().use { it.write(body) }
            assertEquals(200, conn.responseCode)
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
