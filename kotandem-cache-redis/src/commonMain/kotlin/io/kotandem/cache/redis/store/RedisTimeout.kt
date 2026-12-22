package io.kotandem.cache.redis.store

import io.kotandem.core.context.Deadline

/** 单条 Redis 命令的默认等待上限，单位毫秒。 */
internal const val REDIS_COMMAND_TIMEOUT_MILLIS = 1_000L

/** 返回默认上限与 RequestContext 剩余期限的较小值；已过期返回零，由命令超时处理映射为 CacheUnavailable。 */
internal fun redisCommandTimeoutMillis(deadline: Deadline?): Long {
    if (deadline == null) return REDIS_COMMAND_TIMEOUT_MILLIS
    if (deadline.expired) return 0L
    return minOf(REDIS_COMMAND_TIMEOUT_MILLIS, deadline.remaining.inWholeMilliseconds.coerceAtLeast(1))
}
