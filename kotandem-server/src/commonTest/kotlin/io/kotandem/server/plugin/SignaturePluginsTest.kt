package io.kotandem.server.plugin

import io.kotandem.contract.error.BusinessException
import io.kotandem.contract.version.FeatureFlagSnapshot
import io.kotandem.contract.version.SemanticVersion
import io.kotandem.contract.version.UpgradeRequiredError
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import io.kotandem.server.application.LiveSyncHubKey
import io.kotandem.server.application.LiveSyncPlugin
import io.kotandem.server.application.runApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: SignaturePluginsTest
 * Description: 验证版本门禁热更新、端云功能开关实时推送、Webhook 验签防重放幂等去重、流量录制回放与开发台生产禁启保护。
 */
class SignaturePluginsTest {
    private fun envConfig(env: String = "development", values: Map<String, String> = emptyMap()): Configuration =
        Configuration { key ->
            if (key == "KOTANDEM_ENV") env
            else values[key.removePrefix("KOTANDEM_${env.uppercase()}_").removePrefix("KOTANDEM_")]
        }

    @Test
    fun appVersionGateEvaluatesAndHotUpdatesWithoutRestart() = runTest {
        val gate = AppVersionGate(SemanticVersion(1, 0, 0), SemanticVersion(1, 2, 0))
        assertFalse(gate.evaluate("1.1.0").upgradeRequired)
        assertTrue(gate.evaluate("1.1.0").updateRecommended)

        gate.update(SemanticVersion(2, 0, 0), SemanticVersion(2, 1, 0))
        val ex = assertFailsWith<BusinessException> { gate.requireSupported("1.9.9") }
        assertEquals(UpgradeRequiredError.code, ex.businessError.code)
        assertEquals(426, ex.businessError.status)
    }

    @Test
    fun tandemFlagsPublishesLiveSyncSnapshotsOnUpdates() = runTest {
        var latestRevision = 0L
        var darkMode = false
        runApplication(
            configuration = envConfig(),
            plugins = listOf(LiveSyncPlugin, TandemFlagsPlugin),
        ) {
            install(TandemFlagsPlugin) {
                initialFlags["dark_mode"] = false
                publishToLiveSync = true
            }
            start {
                val flags = this[FeatureFlagsKey]
                val topic = this[LiveSyncHubKey].topic<FeatureFlagSnapshot>("kotandem.flags")
                assertEquals(1L, topic.latest()?.value?.revision)
                flags.setFlag("dark_mode", true)
                val latest = topic.latest()!!.value
                latestRevision = latest.revision
                darkMode = latest.isEnabled("dark_mode")
            }
        }
        assertEquals(2L, latestRevision)
        assertTrue(darkMode)
    }

    @Test
    fun webhookVerifierEnforcesHmacTimestampWindowAndIdempotency() = runTest {
        var now = 1_700_000_000L
        val verifier = WebhookVerifier(
            secret = "whsec_0123456789abcdef012345",
            toleranceSeconds = 60L,
            nowSeconds = { now },
        )
        val payload = """{"type":"invoice.paid","amount":9900}"""
        val sig = verifier.computeSignature(now, payload)
        val envelope = WebhookEnvelope("evt_1", now, sig, payload)

        // 首次合法事件返回 true，重复同 eventId 返回 false（幂等确认）。
        assertTrue(verifier.verifyAndMark(envelope))
        assertFalse(verifier.verifyAndMark(envelope))

        // 签名篡改返回 401。
        val badSig = assertFailsWith<BusinessException> {
            verifier.verifyAndMark(envelope.copy(eventId = "evt_2", signature = "0".repeat(64)))
        }
        assertEquals(WebhookSignatureError.code, badSig.businessError.code)
        assertEquals(401, badSig.businessError.status)

        // 超出重放时间窗返回 400。
        val expired = assertFailsWith<BusinessException> {
            verifier.verifyAndMark(envelope.copy(eventId = "evt_3", timestampSeconds = now - 600L))
        }
        assertEquals(WebhookReplayError.code, expired.businessError.code)
    }

    @Test
    fun trafficRecorderExportsParsesAndReplaysJsonLines() = runTest {
        val recorder = TrafficRecorder(capacity = 4)
        recorder.record(RecordedCall("v1.order.get", "r1", "t1", "u1", 200, 3, null, 1000L))
        recorder.record(RecordedCall("v1.order.pay", "r2", "t2", "u1", 409, 5, "insufficient_balance", 1005L))
        val jsonl = recorder.exportJsonLines()
        val parsed = TrafficRecorder.parseJsonLines(jsonl)
        assertEquals(2, parsed.size)
        assertEquals("insufficient_balance", parsed[1].errorCode)

        val summary = TrafficRecorder.replay(parsed) { call ->
            if (call.procedure == "v1.order.get") 200 else 500
        }
        assertEquals(TrafficReplaySummary(total = 2, matched = 1, mismatched = 1), summary)
    }

    @Test
    fun devStudioRefusesProductionEnvironmentDuringPreflight() = runTest {
        assertFailsWith<InvalidSetting> {
            runApplication(configuration = envConfig(env = "production"), checkOnly = true) {
                install(DevStudioPlugin)
                start { error("must not run") }
            }
        }
    }
}
