package io.kotandem.monitoring.metrics

import io.kotandem.monitoring.lifecycle.DatabaseMetrics
import io.kotandem.monitoring.lifecycle.Metrics

/**
 * Project Name: KoTandem
 * Class Name: PrometheusMetrics
 * Description: 把不可变监控快照渲染为 Prometheus 文本暴露格式，覆盖计数、仪表和延迟直方图。
 *
 * 时间类指标统一使用秒，直方图桶标签 le 由毫秒边界精确换算，不依赖平台数字格式化 API。
 * 输出按固定指标顺序和排序后的路由标签生成；未启用数据库采集时不输出数据库指标族，尚无路由统计时不输出路由指标族。
 */
object PrometheusMetrics {
    /** 渲染快照为 Prometheus exposition format 0.0.4 文本，末尾带换行。 */
    fun render(metrics: Metrics): String = buildString {
        counter("kotandem_rpc_requests_total", "Completed RPC calls.", metrics.calls)
        counter(
            "kotandem_rpc_server_errors_total",
            "Completed RPC calls with a status of 500 or higher.",
            metrics.failures,
        )
        histogram("kotandem_rpc_duration_seconds", "RPC completion latency in seconds.", metrics.rpcLatency)
        counter(
            "kotandem_rpc_route_overflow_total",
            "RPC calls omitted from route statistics because the label cap was reached.",
            metrics.rpcRouteOverflow,
        )
        renderRoutes(metrics.rpcRoutes)
        counter("kotandem_subscriptions_closed_total", "Closed subscriptions.", metrics.subscriptionsClosed)
        counter(
            "kotandem_subscription_acknowledgements_total",
            "Acknowledged subscription frames.",
            metrics.acknowledged,
        )
        counter("kotandem_notifications_total", "Emitted change notifications.", metrics.notifications)
        counter("kotandem_disconnects_total", "Subscription disconnects.", metrics.disconnects)
        counter("kotandem_cache_hits_total", "Cache hits.", metrics.cacheHits)
        counter("kotandem_cache_misses_total", "Cache misses.", metrics.cacheMisses)
        counter("kotandem_cache_failures_total", "Cache failures.", metrics.cacheFailures)
        counter("kotandem_monitoring_dropped_events_total", "Events dropped because the queue was full.", metrics.dropped)
        counter("kotandem_monitoring_write_failures_total", "Log lines that could not be written.", metrics.writeFailures)
        metrics.database?.let { database -> renderDatabase(database) }
    }

    private fun StringBuilder.renderRoutes(routes: Map<RpcRouteKey, LatencyHistogram>) {
        if (routes.isEmpty()) return
        val ordered = routes.entries.sortedWith(compareBy({ it.key.procedure }, { it.key.statusClass }))
        family("kotandem_rpc_route_requests_total", "counter", "Completed RPC calls by public procedure and status class.")
        for ((key, histogram) in ordered) {
            sample("kotandem_rpc_route_requests_total", histogram.count.toString(), routeLabels(key))
        }
        family("kotandem_rpc_route_duration_seconds", "histogram", "RPC completion latency in seconds by public procedure and status class.")
        for ((key, histogram) in ordered) {
            histogramSamples("kotandem_rpc_route_duration_seconds", histogram, routeLabels(key))
        }
    }

    private fun StringBuilder.renderDatabase(database: DatabaseMetrics) {
        counter("kotandem_db_sql_statements_total", "Finished SQL statements.", database.statements)
        counter("kotandem_db_sql_slow_total", "SQL statements marked slow.", database.slow)
        counter("kotandem_db_sql_failed_total", "SQL statements with a failure outcome.", database.failed)
        counter("kotandem_db_sql_cancelled_total", "SQL statements cancelled or timed out.", database.cancelled)
        valueMetric(
            "kotandem_db_sql_duration_seconds_total", "counter",
            "Total SQL execution time in seconds.", secondsFromMicros(database.durationMicros),
        )
        valueMetric(
            "kotandem_db_sql_max_duration_seconds", "gauge",
            "Maximum observed SQL execution time in seconds.", secondsFromMicros(database.maxMicros),
        )
        counter("kotandem_db_transactions_total", "Finished transactions.", database.transactions)
        valueMetric(
            "kotandem_db_transaction_duration_seconds_total", "counter",
            "Total transaction duration in seconds.", secondsFromMicros(database.transactionMicros),
        )
        counter("kotandem_db_commits_total", "Committed transactions.", database.commits)
        counter("kotandem_db_rollbacks_total", "Rolled back transactions.", database.rollbacks)
        counter("kotandem_db_transaction_errors_total", "Transactions with an error status.", database.transactionErrors)
        counter(
            "kotandem_db_transaction_timeouts_total",
            "Transactions that timed out.",
            database.transactionTimeouts,
        )
        counter("kotandem_db_savepoints_total", "Savepoint stages.", database.savepoints)
        counter(
            "kotandem_db_savepoint_rollbacks_total",
            "Savepoints that rolled back.",
            database.savepointRollbacks,
        )
        counter(
            "kotandem_db_interceptor_failures_total",
            "Database interceptor failures.",
            database.interceptorFailures,
        )
        gauge("kotandem_db_pool_capacity", "Current connection pool capacity.", database.pool.capacity.toLong())
        gauge("kotandem_db_pool_active", "Connections currently checked out.", database.pool.active.toLong())
        gauge("kotandem_db_pool_idle", "Idle connections currently in the pool.", database.pool.idle.toLong())
        gauge("kotandem_db_pool_waiting", "Current connection waiters.", database.pool.waiting.toLong())
        counter("kotandem_db_pool_acquired_total", "Successful connection acquisitions.", database.pool.acquired)
        valueMetric(
            "kotandem_db_pool_wait_seconds_total", "counter",
            "Total connection pool wait time in seconds.", secondsFromMicros(database.pool.waitMicros),
        )
        counter("kotandem_db_pool_timeouts_total", "Connection pool waits that timed out.", database.pool.timeouts)
        counter("kotandem_db_pool_cancelled_total", "Connection pool waits that were cancelled.", database.pool.cancelled)
        counter("kotandem_db_pool_opened_total", "Physical connections opened.", database.pool.opened)
        counter("kotandem_db_pool_retired_total", "Physical connections retired.", database.pool.retired)
        counter(
            "kotandem_db_pool_open_failures_total",
            "Physical connection open failures.",
            database.pool.openFailures,
        )
    }

    private fun StringBuilder.counter(name: String, help: String, value: Long) {
        valueMetric(name, "counter", help, value.toString())
    }

    private fun StringBuilder.gauge(name: String, help: String, value: Long) {
        valueMetric(name, "gauge", help, value.toString())
    }

    private fun StringBuilder.valueMetric(name: String, type: String, help: String, value: String) {
        family(name, type, help)
        sample(name, value)
    }

    private fun StringBuilder.histogram(name: String, help: String, histogram: LatencyHistogram) {
        family(name, "histogram", help)
        histogramSamples(name, histogram, emptyList())
    }

    private fun StringBuilder.histogramSamples(
        name: String,
        histogram: LatencyHistogram,
        labels: List<Pair<String, String>>,
    ) {
        val cumulative = histogram.cumulativeCounts()
        for (index in histogram.boundsMillis.indices) {
            sample(
                "${name}_bucket",
                cumulative[index].toString(),
                labels + ("le" to secondsFromMillis(histogram.boundsMillis[index])),
            )
        }
        sample("${name}_bucket", cumulative.last().toString(), labels + ("le" to "+Inf"))
        sample("${name}_sum", secondsFromMillis(histogram.sumMillis), labels)
        sample("${name}_count", histogram.count.toString(), labels)
    }

    private fun StringBuilder.family(name: String, type: String, help: String) {
        append("# HELP ").append(name).append(' ').append(help).append('\n')
        append("# TYPE ").append(name).append(' ').append(type).append('\n')
    }

    private fun StringBuilder.sample(
        name: String,
        value: String,
        labels: List<Pair<String, String>> = emptyList(),
    ) {
        append(name)
        if (labels.isNotEmpty()) {
            append('{')
            labels.forEachIndexed { index, (key, labelValue) ->
                if (index > 0) append(',')
                append(key).append("=\"").append(escapeLabelValue(labelValue)).append('"')
            }
            append('}')
        }
        append(' ').append(value).append('\n')
    }

    private fun routeLabels(key: RpcRouteKey): List<Pair<String, String>> =
        listOf("procedure" to key.procedure, "status_class" to key.statusClass)

    private fun escapeLabelValue(value: String): String = buildString(value.length) {
        for (character in value) {
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                else -> append(character)
            }
        }
    }

    private fun secondsFromMillis(millis: Long): String = scaledDecimal(millis, MILLIS_PER_SECOND, 3)

    private fun secondsFromMicros(micros: Long): String = scaledDecimal(micros, MICROS_PER_SECOND, 6)

    private fun scaledDecimal(value: Long, divisor: Long, width: Int): String {
        val negative = value < 0
        val magnitude = if (negative) {
            if (value == Long.MIN_VALUE) Long.MAX_VALUE else -value
        } else {
            value
        }
        val whole = magnitude / divisor
        val fraction = magnitude % divisor
        val sign = if (negative) "-" else ""
        if (fraction == 0L) return sign + whole.toString()
        val digits = fraction.toString().padStart(width, '0').trimEnd('0')
        return sign + whole.toString() + "." + digits
    }
}

private const val MILLIS_PER_SECOND = 1_000L

private const val MICROS_PER_SECOND = 1_000_000L
