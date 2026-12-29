package io.kotandem.offline.sync

import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.queue.MutationState
import io.kotandem.offline.queue.OfflineWriteQueue
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlin.time.Clock

/** 客户端实时同步通道的当前连接状态。 */
enum class SyncConnectionState {
    /** 离线或未建立实时订阅连接。 */
    OFFLINE,

    /** 正在建立首次实时连接。 */
    CONNECTING,

    /** 已连接并持续接收增量推送。 */
    LIVE,

    /** 连接中断，正在退避重连与游标补读。 */
    RECONNECTING,
}

/** 面向多端 UI 的统一 Local-First 同步健康快照。 */
data class SyncHealth(
    val account: String,
    val connection: SyncConnectionState = SyncConnectionState.OFFLINE,
    val pendingCount: Int = 0,
    val retryingCount: Int = 0,
    val conflictCount: Int = 0,
    val rejectedCount: Int = 0,
    val syncing: Boolean = false,
    val lastSyncedRevision: Long? = null,
    val lastSyncedAtMillis: Long? = null,
) {
    /** 本地是否仍有尚未完成上行提交的写操作。 */
    val hasPendingWork: Boolean get() = pendingCount > 0 || retryingCount > 0

    /** 是否存在等待人工或策略解决的版本冲突。 */
    val hasConflicts: Boolean get() = conflictCount > 0

    /** 连接在线且无冲突、无永久拒绝项。 */
    val isHealthy: Boolean get() = connection == SyncConnectionState.LIVE && conflictCount == 0 && rejectedCount == 0
}

/**
 * 聚合 [OfflineWriteQueue] 队列积压、实时流连接状态与最新游标进度的状态机。
 *
 * UI 层只需观察 [health]（[StateFlow]）即可一行驱动离线提示条、待同步角标与冲突处理入口。
 */
class SyncHealthMonitor(
    private val account: String,
    private val queue: OfflineWriteQueue,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val state = MutableStateFlow(SyncHealth(account = account))

    /** 当前账户的实时同步健康状态流。 */
    val health: StateFlow<SyncHealth> = state.asStateFlow()

    /** 重新扫描 [OfflineWriteQueue] 并刷新待提交、重试、冲突与拒绝计数。 */
    suspend fun refreshFromQueue(): SyncHealth {
        val entries = queue.all(account)
        var pending = 0
        var retrying = 0
        var conflicts = 0
        var rejected = 0
        for (item in entries) {
            when (item.state) {
                MutationState.PENDING -> pending++
                MutationState.RETRY -> retrying++
                MutationState.CONFLICT -> conflicts++
                MutationState.REJECTED -> rejected++
            }
        }
        var latest = state.value
        state.update { current ->
            current.copy(
                pendingCount = pending,
                retryingCount = retrying,
                conflictCount = conflicts,
                rejectedCount = rejected,
            ).also { latest = it }
        }
        return latest
    }

    /** 显式更新连接状态（例如网络可达性变化或重连回调）。 */
    fun setConnectionState(connection: SyncConnectionState) {
        state.update { it.copy(connection = connection) }
    }

    /** 记录最近一次成功应用的游标版本与同步时间。 */
    fun recordSynced(revision: Long?) {
        val now = clock()
        state.update { current ->
            val maxRev = when {
                revision == null -> current.lastSyncedRevision
                current.lastSyncedRevision == null -> revision
                else -> maxOf(current.lastSyncedRevision, revision)
            }
            current.copy(
                connection = SyncConnectionState.LIVE,
                lastSyncedRevision = maxRev,
                lastSyncedAtMillis = now,
            )
        }
    }

    /** 包裹一次同步/重放操作，自动维护 [SyncHealth.syncing] 并在结束后刷新队列计数。 */
    suspend fun <T> runSyncing(block: suspend () -> T): T {
        state.update { it.copy(syncing = true) }
        return try {
            block()
        } finally {
            refreshFromQueue()
            state.update { it.copy(syncing = false) }
        }
    }

    /**
     * 结合 [OfflineRepository.observeLive] 与健康状态机：
     * 自动在连接建立、收到变更、断连或失败时更新 [health]，同时保留 0ms 缓存首屏与游标原子落盘语义。
     */
    fun <T> observeLiveWithHealth(
        repository: OfflineRepository<T>,
        key: String,
        subscription: String,
        cursors: OfflineCursorStore,
        stream: Flow<Change<T>>,
    ): Flow<T> {
        val monitoredStream = stream
            .onStart {
                val next = if (state.value.lastSyncedAtMillis == null) {
                    SyncConnectionState.CONNECTING
                } else {
                    SyncConnectionState.RECONNECTING
                }
                setConnectionState(next)
            }
            .onEach { change ->
                recordSynced(change.revision)
            }
            .catch { error ->
                if (error is CancellationException) throw error
                setConnectionState(SyncConnectionState.OFFLINE)
                throw error
            }
            .onCompletion { cause ->
                if (cause == null) {
                    setConnectionState(SyncConnectionState.OFFLINE)
                }
            }
        return repository.observeLive(
            account = account,
            key = key,
            subscription = subscription,
            cursors = cursors,
            stream = monitoredStream,
        )
    }
}
