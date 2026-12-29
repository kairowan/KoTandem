package io.kotandem.data.postgres.connection

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: PostgresPoolTest
 * Description: 验证连接池惰性初始化，配置非法时在访问驱动前拒绝。
 */
class PostgresPoolTest {
    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun textParametersPreserveUtf8AndRejectEmbeddedNul() = memScoped {
        for (value in listOf("", "123", "a".repeat(128), "b".repeat(129), "林晓🙂")) {
            assertEquals(value, parameterText(value).toKString())
        }
        for (invalid in listOf("a\u0000b", "林\u0000", "x".repeat(130) + "\u0000")) {
            assertFailsWith<IllegalArgumentException> { parameterText(invalid) }
        }
        Unit
    }

    @Test
    fun validatesBeforeBorrowing(): Unit = runBlocking {
        assertFailsWith<IllegalArgumentException> { postgres(" ") }
        assertFailsWith<IllegalArgumentException> { postgres("host=localhost\u0000dbname=invalid") }
        assertFailsWith<IllegalArgumentException> { postgres("unused", acquireTimeoutMillis = 0) }
        assertFailsWith<IllegalArgumentException> { postgresAsync("unused", prepareReusableTransaction = true) }
        assertFailsWith<IllegalArgumentException> {
            postgres("unused", nonBlocking = false, reusableTransaction = listOf("SELECT 1"),
                prepareReusableTransaction = true)
        }
        postgres("unused").close()
    }
}
