package io.kotandem.offline.store

import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 以本次测试独有的服务名检查平台存储，失败时也只清理自己创建的条目。 */
internal suspend fun checkCredentialStore(open: (String) -> SecureCredentialStore) {
    val service = "io.kotandem.test." + Random.nextLong().toULong().toString(16)
    val first = open(service)
    val second = open("$service.other")
    try {
        assertNull(first.get("one"))
        assertFailsWith<IllegalArgumentException> { first.put(" ", "invalid") }
        assertFailsWith<IllegalArgumentException> { first.put("one", " ") }
        first.put("one", "资料\u0000test")
        assertEquals("资料\u0000test", open(service).get("one"))
        first.put("two", "other")
        second.put("one", "separate")
        first.put("one", "replaced")
        assertEquals("replaced", open(service).get("one"))
        assertTrue(first.remove("one"))
        assertFalse(first.remove("one"))
        assertNull(first.get("one"))
        assertEquals("other", first.get("two"))
        assertEquals("separate", second.get("one"))
    } finally {
        first.remove("one")
        first.remove("two")
        second.remove("one")
    }
}
