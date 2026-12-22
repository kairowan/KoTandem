package io.kotandem.offline.cache

/**
 * Project Name: KoTandem
 * Class Name: FetchPolicy
 * Description: 规定一次离线仓库读取先使用缓存还是网络，以及网络失败时是否允许回退到有效缓存。
 *
 * 策略只影响本次读取的调用顺序与失败处理，不属于缓存键。同一账户和键在切换策略后仍访问同一份缓存。
 */
enum class FetchPolicy {
    /** 只调用网络；成功时写穿或删除缓存，失败原样传播，不读取缓存。 */
    NETWORK_ONLY,

    /** 只读取未过期的缓存；缺失、过期或损坏时抛出 [OfflineCacheMissException]，不调用网络。 */
    CACHE_ONLY,

    /** 有有效缓存时直接返回缓存，不访问网络；无有效缓存时调用网络并按结果写穿。 */
    CACHE_FIRST,

    /** 先调用网络，失败时回退到有效缓存；无可用缓存时传播原始异常。 */
    NETWORK_FIRST,

    /** 先发射有效缓存再调用网络，网络成功时写穿并去重发射；失败时若有缓存则正常结束，无缓存则传播异常。 */
    CACHE_AND_NETWORK,
}
