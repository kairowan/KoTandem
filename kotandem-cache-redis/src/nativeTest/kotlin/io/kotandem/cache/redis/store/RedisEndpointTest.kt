package io.kotandem.cache.redis.store

import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: RedisEndpointTest
 * Description: 不启动 Redis，验证直接构造适配器时也会拒绝非法连接参数。
 */
class RedisEndpointTest {
    @Test
    fun invalidEndpointsFailBeforeOpeningResources() {
        assertFailsWith<IllegalArgumentException> { Redis("localhost", 0, "app") }
        assertFailsWith<IllegalArgumentException> { Redis("localhost", 65536, "app") }
        assertFailsWith<IllegalArgumentException> { Redis("relative.sock", "app") }
        assertFailsWith<IllegalArgumentException> { Redis("/tmp/app.sock", "app", password = "") }
        assertFailsWith<IllegalArgumentException> { Redis("/tmp/app.sock", "app", database = -1) }
        assertFailsWith<IllegalArgumentException> { Redis("/tmp/app.sock", "app", maxConnections = 0) }
        assertFailsWith<IllegalArgumentException> { Redis("localhost", 6379, "app", maxConnections = -1) }
    }
}
