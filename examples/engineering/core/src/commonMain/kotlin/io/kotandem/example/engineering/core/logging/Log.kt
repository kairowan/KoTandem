package io.kotandem.example.engineering.core.logging

/** 定义生命周期事件的稳定编码，供日志采集端识别。 */
enum class Event(val code: String) {
    STARTED("monitor.started"),
    READY("server.ready"),
    STOPPED("monitor.stopped"),
}

/** 接收已知事件，阻止原始请求和凭证进入示例日志。 */
fun interface Log {
    /** 向应用提供的出口写入一次 [event]。 */
    fun emit(event: Event)
}
