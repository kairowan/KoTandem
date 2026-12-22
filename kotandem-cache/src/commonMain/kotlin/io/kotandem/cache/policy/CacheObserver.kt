package io.kotandem.cache.policy

import kotlin.time.Duration

/** 缓存值命中的来源。 */
enum class CacheHitSource {
    /** 进程内本地缓存。 */
    L1,
    /** 经 CacheStore 访问的远端缓存。 */
    L2,
    /** 缓存未命中后由加载器返回。 */
    LOADER,
}

/** 缓存指标观察器；只接收来源、耗时和计数，不接收原始键、值或异常。 */
interface CacheObserver {
    /** 一次命中，包括缓存的空值；等待同键加载的合并调用不计入。 */
    fun onHit(source: CacheHitSource) {}

    /** 一次加载器调用的耗时，含失败和空值；取消不计。 */
    fun onLoad(duration: Duration) {}

    /** 一个等待调用合并进同键正在进行的加载。 */
    fun onMerged() {}

    /** L2 不可用或响应无法解码，缓存降级到本地层或加载器。 */
    fun onDegraded() {}

    companion object {
        /** 不记录任何指标的空观察器。 */
        val None: CacheObserver = object : CacheObserver {}
    }
}
