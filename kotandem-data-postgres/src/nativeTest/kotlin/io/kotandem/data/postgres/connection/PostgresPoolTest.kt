package io.kotandem.data.postgres.connection

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: PostgresPoolTest
 * Description: 验证连接池惰性初始化，配置非法时在访问驱动前拒绝。
 */
class PostgresPoolTest {
    @Test
    fun validatesBeforeBorrowing(): Unit = runBlocking {
        assertFailsWith<IllegalArgumentException> { postgres(" ") }
        assertFailsWith<IllegalArgumentException> { postgres("host=localhost\u0000dbname=invalid") }
        assertFailsWith<IllegalArgumentException> { postgres("unused", acquireTimeoutMillis = 0) }
        postgres("unused").close()
    }
}
