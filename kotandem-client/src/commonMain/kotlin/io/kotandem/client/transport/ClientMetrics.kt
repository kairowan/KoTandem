package io.kotandem.client.transport

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Duration

/** HTTP 逻辑调用的累计值。耗时包含获取凭证、退避和重试，取消不计入成功或失败。 */
data class ClientMetrics(
    val completed: Long = 0,
    val failed: Long = 0,
    val cancelled: Long = 0,
    val retries: Long = 0,
    val lastDuration: Duration = Duration.ZERO,
    val totalDuration: Duration = Duration.ZERO,
) {
    /** 已结束的非取消调用中最终失败的比例。 */
    val failureRate: Double get() = if (completed == 0L) 0.0 else failed.toDouble() / completed
}

/** 每个订阅收集者独立经历的连接阶段。 */
enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

/** 客户端的订阅数量快照。重连次数累计，每次真正开始重连时计一次。 */
data class SubscriptionStatus(
    val connecting: Int = 0,
    val connected: Int = 0,
    val reconnecting: Int = 0,
    val reconnects: Long = 0,
) {
    /** 有可用连接时优先报告在线，混合状态可读取各阶段数量。 */
    val state: ConnectionState get() = when {
        connected > 0 -> ConnectionState.CONNECTED
        reconnecting > 0 -> ConnectionState.RECONNECTING
        connecting > 0 -> ConnectionState.CONNECTING
        else -> ConnectionState.DISCONNECTED
    }

    internal fun adjust(phase: ConnectionState, delta: Int): SubscriptionStatus = when (phase) {
        ConnectionState.CONNECTING -> copy(connecting = connecting + delta)
        ConnectionState.CONNECTED -> copy(connected = connected + delta)
        ConnectionState.RECONNECTING -> copy(reconnecting = reconnecting + delta)
        ConnectionState.DISCONNECTED -> this
    }
}

/** 仅当前收集协程修改自身阶段，并以一次原子更新转移共享计数。 */
internal class SubscriptionTracker(private val status: MutableStateFlow<SubscriptionStatus>) {
    private var phase = ConnectionState.DISCONNECTED

    fun beginAttempt() {
        if (phase == ConnectionState.RECONNECTING) {
            status.update { it.copy(reconnects = it.reconnects + 1) }
        } else {
            moveTo(ConnectionState.CONNECTING)
        }
    }

    fun moveTo(next: ConnectionState) {
        if (phase == next) return
        status.update { it.adjust(phase, -1).adjust(next, 1) }
        phase = next
    }
}
