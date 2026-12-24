package io.kotandem.offline.store

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: LinuxSecretStoreTest
 * Description: 在专用 D-Bus 会话内验证 libsecret 与真实 Secret Service 的凭证存取。
 */
class LinuxSecretStoreTest {
    @OptIn(ExperimentalForeignApi::class)
    private fun isolatedStore(): LinuxSecretStore {
        check(getenv("KOTANDEM_TEST_SECRET_SERVICE")?.toKString() == "1") { "Use the isolated Secret Service runner" }
        return LinuxSecretStore("io.kotandem.test.restart")
    }

    @Test
    fun write(): Unit = runBlocking {
        val store = isolatedStore()
        checkCredentialStore(::LinuxSecretStore)
        assertNull(store.get("session"))
        store.put("session", "测试会话")
    }

    @Test
    fun unavailable(): Unit = runBlocking {
        val store = isolatedStore()
        assertFailsWith<IllegalStateException> { store.get("session") }
        assertFailsWith<IllegalStateException> { store.put("session", "unexpected") }
        assertFailsWith<IllegalStateException> { store.remove("session") }
    }

    @Test
    fun reopen(): Unit = runBlocking {
        val store = isolatedStore()
        assertEquals("测试会话", store.get("session"))
        assertTrue(store.remove("session"))
        assertNull(store.get("session"))
    }
}
