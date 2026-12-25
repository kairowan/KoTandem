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

        private fun statusClass(status: Int): String = when (status) {
            in 100..199 -> "1xx"
            in 200..299 -> "2xx"
            in 300..399 -> "3xx"
            in 400..499 -> "4xx"
            in 500..599 -> "5xx"
            else -> "other"
        }
    }
}

// 逐字符校验至少两段小写标识符，避免在每次 RPC 完成时分配正则匹配结果。
internal fun procedureLabel(procedure: String?): String {
    if (procedure == null || procedure.length !in 3..128) return "other"
    var start = 0
    for (i in procedure.indices) {
        val char = procedure[i]
        when {
            char in 'a'..'z' -> continue
            i == start -> return "other"
            char == '.' -> start = i + 1
            char != '_' && char !in '0'..'9' -> return "other"
        }
    }
    return if (start in 1 until procedure.length) procedure else "other"
}
