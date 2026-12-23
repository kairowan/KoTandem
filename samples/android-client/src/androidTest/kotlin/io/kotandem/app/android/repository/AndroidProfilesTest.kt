package io.kotandem.app.android.repository

import androidx.test.platform.app.InstrumentationRegistry
import io.kotandem.app.client.proxy.RemoteAccountApi
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.feature.user.contract.request.Credentials
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeNotNull
import io.kotandem.feature.user.contract.dto.SessionTokens
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Project Name: KoTandem
 * Class Name: AndroidProfilesTest
 * Description: 断网时关闭并重新打开真实 Room 数据库和凭证，验证待提交意图跨实例恢复。
 */
class AndroidProfilesTest {
    @Test
    fun syncWithTemporaryBackend() {
        val port = InstrumentationRegistry.getArguments().getString("koTestPort")?.toIntOrNull()
        assumeNotNull(port)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val endpoint = "http://127.0.0.1:$port"
        val login = "android_" + java.util.UUID.randomUUID().toString().take(8)
        val password = java.util.UUID.randomUUID().toString()
        fun open() = AndroidProfiles(context, endpoint, login)
        runBlocking {
            KoTandemClient(endpoint) { null }.use {
                RemoteAccountApi(it).register(Credentials(login, password))
            }
            open().use { client ->
                client.access.login(password)
                client.withProfiles { profiles, _ -> assertEquals("Member", profiles.get().username) }
            }
            open().use { client ->
                client.withProfiles { profiles, _ ->
                    assertEquals("Member", profiles.cached()?.username)
                    profiles.enqueue("Android")
                }
            }
            open().use { client ->
                client.withProfiles { profiles, sync ->
                    sync.drain()
                    assertEquals("Android", profiles.watch().first().username)
                    assertEquals(0, profiles.outstanding().size)
                }
                client.access.logout()
            }
        }
    }

    @Test
    fun reopenOfflineAccount() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun open() = AndroidProfiles(context, "http://127.0.0.1:1", "test_user")
        val subject = java.util.UUID.randomUUID().toString().replace("-", "").repeat(2)
        open().use { first ->
            first.access.forget()
            first.access.login({ SessionTokens(subject, "b".repeat(64), "c".repeat(64)) }) {}
            first.withProfiles { profiles, _ -> profiles.enqueue("Pending") }
        }
        open().use { next ->
            next.withProfiles { profiles, _ -> assertEquals("Pending", profiles.outstanding().single().payload) }
            next.access.forget()
        }
    }
}
