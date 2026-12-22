package io.kotandem.cache.redis.store

import io.kotandem.core.context.Deadline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: RedisTimeoutTest
 * Description: 验证命令超时取一秒上限与 RequestContext 剩余期限的较小值。
 */
class RedisTimeoutTest {
    @Test
    fun timeoutIsCappedByDefaultAndRequestDeadline() {
        assertEquals(REDIS_COMMAND_TIMEOUT_MILLIS, redisCommandTimeoutMillis(null))
        val clock = TestTimeSource()
        val longDeadline = Deadline.after(5.seconds, clock)
        assertEquals(REDIS_COMMAND_TIMEOUT_MILLIS, redisCommandTimeoutMillis(longDeadline))
        val shortDeadline = Deadline.after(250.milliseconds, clock)
        assertEquals(250, redisCommandTimeoutMillis(shortDeadline))
        clock += 100.milliseconds
        assertEquals(150, redisCommandTimeoutMillis(shortDeadline))
        clock += 200.milliseconds
        assertEquals(0, redisCommandTimeoutMillis(shortDeadline))
    }
}
