package io.kotandem.app.client.repository

import io.kotandem.client.transport.isTransient
import io.kotandem.contract.error.KoTandemException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random
import kotlin.time.Clock

/** 一次同步不会越过需要用户处理的队首记录。 */
enum class SyncPhase { PAUSED, RUNNING, RETRY, AUTH_REQUIRED, BLOCKED, IDLE }

/** 仅暴露数量、时间和错误编码。 */
data class ProfileSyncState(
    val phase: SyncPhase = SyncPhase.PAUSED,
    val pending: Int = 0,
    val lastSuccessMillis: Long? = null,
    val error: String? = null,
)

/** 单账号前台任务。宿主用网络和生命周期共同控制开关，取消会停止等待并保留在途记录。 */
class ProfileSync(private val profiles: OfflineProfiles) {
    private val lock = Mutex()
    private val current = MutableStateFlow(ProfileSyncState())
    val state = current.asStateFlow()

    suspend fun run(enabled: Flow<Boolean>) = try {
        enabled.distinctUntilChanged().collectLatest { active ->
            if (!active) {
                current.value = current.value.copy(phase = SyncPhase.PAUSED)
                return@collectLatest
            }
            while (true) {
                try {
                    drain()
                } catch (error: KoTandemException) {
                    if (state.value.phase == SyncPhase.AUTH_REQUIRED) throw error
                    return@collectLatest
                }
                delay(5_000)
            }
        }
    } catch (cancelled: CancellationException) {
        current.value = current.value.copy(phase = SyncPhase.PAUSED)
        throw cancelled
    }

    /** 只重试暂时传输错误。重试延迟在上限的一半与上限间随机取值。 */
    suspend fun drain() = lock.withLock {
        var backoff = 1_000L
        while (true) {
            val pending = profiles.outstanding().size
            if (pending == 0) {
                current.value = current.value.copy(phase = SyncPhase.IDLE, pending = 0, error = null)
                break
            }
            current.value = current.value.copy(phase = SyncPhase.RUNNING, pending = pending, error = null)
            try {
                profiles.flush()
                current.value = ProfileSyncState(SyncPhase.IDLE, lastSuccessMillis = Clock.System.now().toEpochMilliseconds())
            } catch (failure: KoTandemException) {
                val phase = when {
                    failure is RpcFailure && failure.error == RpcError.UNAUTHENTICATED -> SyncPhase.AUTH_REQUIRED
                    failure.isTransient() -> SyncPhase.RETRY
                    else -> SyncPhase.BLOCKED
                }
                val remaining = try {
                    profiles.outstanding().size
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failure.addSuppressed(error)
                    current.value = current.value.copy(phase = phase, error = failure.code)
                    throw failure
                }
                current.value = current.value.copy(phase = phase, pending = remaining, error = failure.code)
                if (phase != SyncPhase.RETRY) throw failure
                delay(Random.nextLong(backoff / 2, backoff + 1))
                backoff = (backoff * 2).coerceAtMost(60_000L)
            }
        }
    }
}
