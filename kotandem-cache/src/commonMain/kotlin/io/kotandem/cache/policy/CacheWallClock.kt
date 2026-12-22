package io.kotandem.cache.policy

import kotlin.time.Clock

/**
 * Project Name: KoTandem
 * Class Name: CacheWallClock
 * Description: 提供可注入的毫秒级墙上时钟，用于缓存条目的绝对到期时间与跨实例剩余有效期计算。
 */
fun interface CacheWallClock {
    /** 返回自 Unix epoch 起的毫秒数；缓存的所有实例应使用同一时间基准。 */
    fun nowMillis(): Long

    companion object {
        /** 使用系统墙上时钟；测试应注入可控时钟。 */
        val System: CacheWallClock = CacheWallClock { Clock.System.now().toEpochMilliseconds() }
    }
}
