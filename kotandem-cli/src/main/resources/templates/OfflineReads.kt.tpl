package @pkg@.client.sdk

import io.kotandem.client.transport.isTransient
import io.kotandem.contract.error.KoTandemException
import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineRepository

/** 网络优先的单次读取仅在暂时性故障时回退，鉴权失败和业务错误原样传给调用方。 */
internal suspend fun <T> OfflineRepository<T>.readWithTransientFallback(
    account: String,
    key: String,
    policy: FetchPolicy,
    fetch: suspend () -> T?,
): T? {
    if (policy != FetchPolicy.NETWORK_FIRST && policy != FetchPolicy.CACHE_AND_NETWORK) {
        return read(account, key, policy, fetch)
    }
    return try {
        read(account, key, FetchPolicy.NETWORK_ONLY, fetch)
    } catch (failure: KoTandemException) {
        if (!failure.isTransient()) throw failure
        cached(account, key)?.value ?: throw failure
    }
}
