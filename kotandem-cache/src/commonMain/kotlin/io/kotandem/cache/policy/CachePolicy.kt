package io.kotandem.cache.policy

import kotlin.random.Random

/**
 * Project Name: KoTandem
 * Class Name: CachePolicy
 * Description: 配置两层缓存的 TTL、空值 TTL、L1 条目上限与可注入的 TTL 抖动。
 *
 * 只用于可公开、可重建的数据；认证、权限和会话撤销结果不适用。
 */
data class CachePolicy(
    val ttlSeconds: Int,
    val negativeTtlSeconds: Int = ttlSeconds,
    val localEntries: Int = 256,
    val jitter: TtlJitter = TtlJitter.spread(),
) {
    init {
        require(ttlSeconds > 0 && negativeTtlSeconds > 0 && localEntries > 0)
    }
}

/**
 * Project Name: KoTandem
 * Class Name: TtlJitter
 * Description: 为一次缓存写入计算实际 TTL，允许入口注入可复现的随机源。
 */
fun interface TtlJitter {
    /** 返回正数秒的实际 TTL；实现可以读取注入的随机源。 */
    fun apply(ttlSeconds: Int): Int

    companion object {
        /** 在配置值与上浮上限之间均匀选择，默认最多延长 10%，用于打散同批过期。 */
        fun spread(fraction: Double = 0.1, random: Random = Random.Default): TtlJitter {
            require(fraction in 0.0..1.0)
            return TtlJitter { ttlSeconds ->
                val extra = (ttlSeconds * fraction).toInt()
                if (extra <= 0) ttlSeconds else ttlSeconds + random.nextInt(extra + 1)
            }
        }

        /** 不做抖动，实际 TTL 等于配置值。 */
        val none: TtlJitter = TtlJitter { it }
    }
}
