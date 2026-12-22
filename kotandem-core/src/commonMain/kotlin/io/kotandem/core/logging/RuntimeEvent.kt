package io.kotandem.core.logging

/** 仅允许框架声明的结构化事件进入日志出口，不接受任意文本或异常。 */
sealed interface RuntimeEvent

/** 服务绑定成功，记录实际监听端口。 */
data class ServerReady(val port: Int) : RuntimeEvent

/** 单次调用完成，只保留响应状态、耗时和经过校验的关联标识。 */
data class RpcCompleted(
    val status: Int,
    val durationMillis: Long,
    val requestId: String? = null,
    val traceId: String? = null,
    val procedure: String? = null,
) : RuntimeEvent

/** 订阅结束，统计已确认的业务帧并携带经过校验的关联标识，心跳不计入交付数。 */
data class SubscriptionClosed(
    val status: Int,
    val durationMillis: Long,
    val acknowledged: Long,
    val requestId: String? = null,
    val traceId: String? = null,
) : RuntimeEvent

/** 同步组件状态和唤醒计数，禁止附带通知载荷、数据库配置或用户标识。 */
enum class SyncEvent(val code: String) : RuntimeEvent {
    DISABLED("sync.disabled"),
    POLLING("sync.polling"),
    LISTENING("sync.listening"),
    DISCONNECTED("sync.disconnected"),
    NOTIFIED("sync.notified"),
}

/** 资料缓存只记录计数，禁止传入键、版本或内容。 */
enum class CacheEvent : RuntimeEvent { HIT, MISS, FAILURE }

/** 运行时事件出口。实现须线程安全、非阻塞，采集失败不得干扰业务调用。 */
fun interface EventSink {
    /** 尝试提交一个事件，出口拥塞时自行记录丢弃量。 */
    fun record(event: RuntimeEvent)
}
