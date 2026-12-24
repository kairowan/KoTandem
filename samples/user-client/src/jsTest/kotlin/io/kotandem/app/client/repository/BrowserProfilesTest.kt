package io.kotandem.app.client.repository

import io.kotandem.feature.user.contract.dto.ProfileSnapshot
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.offline.store.BrowserLocalStore
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: BrowserProfilesTest
 * Description: 跨同源页面重载验证资料缓存、幂等队列与订阅游标恢复。
 */
class BrowserProfilesTest {
    @Test
    fun restoreProfilesAfterSameOriginReload() = runTest {
        val name = "profiles-test-${Random.nextLong()}"
        val documentKey = "io.kotandem.offline.$name"
        val page = js("document")
        val frame = page.createElement("iframe")
        val ada = UserDto("1", "Ada")
        var committed = ada
        var sentKey: String? = null
        var resumed: Long? = null
        fun profiles(subject: String = "1") = OfflineProfiles(
            BrowserLocalStore(name), "https://test", true, subject,
            fetch = { ProfileSnapshot(committed, 9) },
            rename = { input, key, version ->
                assertEquals(8L, version)
                sentKey = key
                committed = UserDto("1", input.username)
                committed
            },
            subscribe = { cursor ->
                resumed = cursor
                if (cursor == null) flowOf(Change(8L, ada, snapshot = true)) else emptyFlow()
            },
        )
        try {
            val loaded = CompletableDeferred<Unit>()
            frame.onload = { loaded.complete(Unit) }
            frame.srcdoc = "<!doctype html><title>KoTandem</title>"
            page.body.appendChild(frame)
            loaded.await()
            suspend fun prepare(): String {
                val first = profiles()
                assertEquals(ada, first.watch().first())
                first.enqueue("Offline")
                return first.outstanding().single().idempotencyKey
            }
            val key = prepare()
            val reloaded = CompletableDeferred<Unit>()
            frame.onload = { reloaded.complete(Unit) }
            frame.contentWindow.location.reload()
            reloaded.await()
            assertNotNull(frame.contentWindow.localStorage.getItem(documentKey) as String?)
            val restored = profiles()
            assertEquals(ada, restored.cached())
            assertEquals(key, restored.outstanding().single().idempotencyKey)
            assertNull(profiles("2").cached())
            assertTrue(profiles("2").outstanding().isEmpty())
            assertNull(restored.watch().firstOrNull())
            assertEquals(8L, resumed)
            assertEquals("Offline", restored.flush().username)
            assertEquals(key, sentKey)
            assertTrue(profiles().outstanding().isEmpty())
            assertEquals(committed, profiles().cached())
            restored.clearLocalData()
            assertNull(profiles().cached())
        } finally {
            frame.remove()
            js("window.localStorage").removeItem(documentKey)
        }
    }
}
