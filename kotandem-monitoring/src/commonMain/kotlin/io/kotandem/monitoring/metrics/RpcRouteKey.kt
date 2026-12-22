package io.kotandem.monitoring.metrics

/**
 * Project Name: KoTandem
 * Class Name: RpcRouteKey
 * Description: 公开 RPC 过程名与响应状态类别的统计键，不携带请求、用户身份或异常文本。
 */
data class RpcRouteKey(val procedure: String, val statusClass: String) {
    companion object {
        /** 单个 Metrics 快照最多保留的路由统计键数；达到上限后只累计全局指标与溢出计数。 */
        const val MAX_KEYS: Int = 64

        /** 将 RPC 事件字段归一化为有界标签；非法或过长过程名折叠为 other，非 100..599 状态折叠为 other。 */
        fun of(procedure: String?, status: Int): RpcRouteKey = RpcRouteKey(
            procedure = procedureLabel(procedure),
            statusClass = statusClass(status),
        )

        private fun statusClass(status: Int): String = if (status in 100..599) "${status / 100}xx" else "other"
    }
}

private val procedureNamePattern = Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+")

internal fun procedureLabel(procedure: String?): String =
    if (procedure != null && procedure.length <= 128 && procedureNamePattern.matches(procedure)) {
        procedure
    } else {
        "other"
    }
