package io.kotandem.offline.store

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import platform.CoreFoundation.CFRelease
import platform.Security.SecKeychainCreate
import platform.Security.SecKeychainDelete
import platform.Security.SecKeychainRefVar
import platform.Security.errSecSuccess
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: MacKeychainCredentialStoreTest
 * Description: 在专用的临时钥匙串验证 UTF-8、覆盖、服务与账号隔离及移除语义。
 */
@OptIn(ExperimentalForeignApi::class)
class MacKeychainCredentialStoreTest {
    @Test
    fun isolatedKeychainRoundTrip(): Unit = runBlocking {
        val path = testStorePath("keychain")
        FileSystem.SYSTEM.createDirectories(checkNotNull(path.toPath().parent))
        try {
            memScoped {
                val ref = alloc<SecKeychainRefVar>()
                val password = Random.nextLong().toString().encodeToByteArray()
                val status = password.usePinned {
                    SecKeychainCreate(path, password.size.toUInt(), it.addressOf(0), false, null, ref.ptr)
                }
                assertEquals(errSecSuccess, status)
                val chain = checkNotNull(ref.value)
                try {
                    val first = MacKeychainCredentialStore("io.kotandem.test.first", path)
                    val second = MacKeychainCredentialStore("io.kotandem.test.second", path)
                    assertNull(first.get("one"))
                    first.put("one", "资料\u0000test")
                    assertEquals("资料\u0000test", first.get("one"))
                    first.put("two", "other")
                    second.put("one", "separate")
                    first.put("one", "replaced")
                    assertEquals("replaced", MacKeychainCredentialStore("io.kotandem.test.first", path).get("one"))
                    assertTrue(first.remove("one"))
                    assertFalse(first.remove("one"))
                    assertNull(first.get("one"))
                    assertEquals("other", first.get("two"))
                    assertEquals("separate", second.get("one"))
                } finally {
                    val deleted = SecKeychainDelete(chain)
                    CFRelease(chain)
                    assertEquals(errSecSuccess, deleted)
                }
            }
        } finally {
            deleteTestStoreFile(path)
        }
    }
}
