package io.kotandem.client.transport

import io.kotandem.contract.error.BusinessException
import io.kotandem.contract.version.UpgradeRequiredError
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: TandemGovernanceClientTest
 * Description: 验证 AppVersionClientPlugin 协议头上报、强制升级检查与功能开关拉取。
 */
class TandemGovernanceClientTest {
    @Test
    fun sendsAppVersionHeaderChecksUpgradeAndFetchesFlags() = runTest {
        val observedHeaders = mutableListOf<String?>()
        val mockHttp = HttpClient(MockEngine { request ->
            observedHeaders.add(request.headers["X-App-Version"])
            val path = request.url.encodedPath
            when (path) {
                "/tandem/version" -> respond(
                    content = """{"minimumVersion":"2.0.0","latestVersion":"2.1.0","upgradeRequired":true,"updateRecommended":true}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                "/tandem/flags" -> respond(
                    content = """{"revision":5,"flags":{"dark_mode":true},"variants":{"cta":"buy_now"}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                else -> respond("{}", HttpStatusCode.NotFound)
            }
        })
        val client = KoTandemClient.create("https://api.example.test", httpClient = mockHttp) {
            install(AppVersionClientPlugin) { appVersion = "1.4.2" }
        }
        try {
            val status = client.checkAppVersion("1.4.2", enforce = false)
            assertTrue(status.upgradeRequired)
            assertEquals("2.0.0", status.minimumVersion)

            val ex = assertFailsWith<BusinessException> { client.checkAppVersion("1.4.2", enforce = true) }
            assertEquals(UpgradeRequiredError.code, ex.businessError.code)

            val flags = client.fetchFeatureFlags()
            assertEquals(5L, flags.revision)
            assertTrue(flags.isEnabled("dark_mode"))
            assertEquals("buy_now", flags.variant("cta"))
            assertEquals(listOf<String?>("1.4.2", "1.4.2", "1.4.2"), observedHeaders)
        } finally {
            client.close()
            mockHttp.close()
        }
    }
}
