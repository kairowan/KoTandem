package io.kotandem.monitoring.metrics

import io.kotandem.monitoring.lifecycle.DatabaseMetrics
import io.kotandem.monitoring.lifecycle.Metrics
import io.kotandem.monitoring.lifecycle.PoolMetrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: PrometheusMetricsTest
 * Description: 验证 Prometheus 指标名、类型、数值换算、路由标签与文本转义。
 */
class PrometheusMetricsTest {
    @Test
    fun rendersCountersHistogramsAndDatabaseMetrics() {
        val histogram = LatencyHistogram().record(2).record(20).record(40_000)
        val database = DatabaseMetrics(
            statements = 3,
            slow = 1,
            failed = 1,
            cancelled = 1,
            durationMicros = 1_500_000,
            maxMicros = 2_000_000,
            transactions = 2,
            transactionMicros = 750_000,
            commits = 1,
            rollbacks = 1,
            transactionErrors = 1,
            transactionTimeouts = 1,
            savepoints = 2,
            savepointRollbacks = 1,
            interceptorFailures = 1,
            pool = PoolMetrics(
                capacity = 4,
                active = 1,
                idle = 2,
                waiting = 3,
                acquired = 5,
                waitMicros = 250,
                timeouts = 1,
                cancelled = 1,
                opened = 2,
                retired = 1,
                openFailures = 1,
            ),
        )
        val metrics = Metrics(
            calls = 3,
            failures = 1,
            subscriptionsClosed = 2,
            acknowledged = 7,
            notifications = 4,
            disconnects = 1,
            dropped = 2,
            writeFailures = 1,
            cacheHits = 5,
            cacheMisses = 4,
            cacheFailures = 1,
            database = database,
            rpcLatency = histogram,
        )
        val text = PrometheusMetrics.render(metrics)

        assertTrue(text.endsWith("\n"))
        assertFalse('\r' in text)
        assertTrue("# TYPE kotandem_rpc_duration_seconds histogram" in text)
        assertTrue("# TYPE kotandem_db_pool_capacity gauge" in text)
        assertTrue("# TYPE kotandem_db_pool_acquired_total counter" in text)

        assertHasLine(text, "kotandem_rpc_requests_total 3")
        assertHasLine(text, "kotandem_rpc_server_errors_total 1")
        assertHasLine(text, "kotandem_rpc_duration_seconds_bucket{le=\"0.001\"} 0")
        assertHasLine(text, "kotandem_rpc_duration_seconds_bucket{le=\"0.002\"} 1")
        assertHasLine(text, "kotandem_rpc_duration_seconds_bucket{le=\"0.025\"} 2")
        assertHasLine(text, "kotandem_rpc_duration_seconds_bucket{le=\"30\"} 2")
        assertHasLine(text, "kotandem_rpc_duration_seconds_bucket{le=\"+Inf\"} 3")
        assertHasLine(text, "kotandem_rpc_duration_seconds_sum 40.022")
        assertHasLine(text, "kotandem_rpc_duration_seconds_count 3")
        assertHasLine(text, "kotandem_rpc_route_overflow_total 0")
        assertHasLine(text, "kotandem_subscriptions_closed_total 2")
        assertHasLine(text, "kotandem_subscription_acknowledgements_total 7")
        assertHasLine(text, "kotandem_notifications_total 4")
        assertHasLine(text, "kotandem_disconnects_total 1")
        assertHasLine(text, "kotandem_cache_hits_total 5")
        assertHasLine(text, "kotandem_cache_misses_total 4")
        assertHasLine(text, "kotandem_cache_failures_total 1")
        assertHasLine(text, "kotandem_monitoring_dropped_events_total 2")
        assertHasLine(text, "kotandem_monitoring_write_failures_total 1")

        assertHasLine(text, "kotandem_db_sql_statements_total 3")
        assertHasLine(text, "kotandem_db_sql_slow_total 1")
        assertHasLine(text, "kotandem_db_sql_failed_total 1")
        assertHasLine(text, "kotandem_db_sql_cancelled_total 1")
        assertHasLine(text, "kotandem_db_sql_duration_seconds_total 1.5")
        assertHasLine(text, "kotandem_db_sql_max_duration_seconds 2")
        assertHasLine(text, "kotandem_db_transactions_total 2")
        assertHasLine(text, "kotandem_db_transaction_duration_seconds_total 0.75")
        assertHasLine(text, "kotandem_db_commits_total 1")
        assertHasLine(text, "kotandem_db_rollbacks_total 1")
        assertHasLine(text, "kotandem_db_transaction_errors_total 1")
        assertHasLine(text, "kotandem_db_transaction_timeouts_total 1")
        assertHasLine(text, "kotandem_db_savepoints_total 2")
        assertHasLine(text, "kotandem_db_savepoint_rollbacks_total 1")
        assertHasLine(text, "kotandem_db_interceptor_failures_total 1")
        assertHasLine(text, "kotandem_db_pool_capacity 4")
        assertHasLine(text, "kotandem_db_pool_active 1")
        assertHasLine(text, "kotandem_db_pool_idle 2")
        assertHasLine(text, "kotandem_db_pool_waiting 3")
        assertHasLine(text, "kotandem_db_pool_acquired_total 5")
        assertHasLine(text, "kotandem_db_pool_wait_seconds_total 0.00025")
        assertHasLine(text, "kotandem_db_pool_timeouts_total 1")
        assertHasLine(text, "kotandem_db_pool_cancelled_total 1")
        assertHasLine(text, "kotandem_db_pool_opened_total 2")
        assertHasLine(text, "kotandem_db_pool_retired_total 1")
        assertHasLine(text, "kotandem_db_pool_open_failures_total 1")

        assertFalse("kotandem_rpc_route_duration_seconds" in text)
    }

    @Test
    fun rendersSortedRouteHistogramsAndOverflowCounter() {
        val success = LatencyHistogram().record(5)
        val failure = LatencyHistogram().record(2_500).record(30_000)
        val routes = linkedMapOf(
            RpcRouteKey("user.get", "5xx") to failure,
            RpcRouteKey("user.get", "2xx") to success,
        )
        val text = PrometheusMetrics.render(Metrics(rpcRoutes = routes, rpcRouteOverflow = 2))

        assertHasLine(text, "kotandem_rpc_route_overflow_total 2")
        assertHasLine(text, "kotandem_rpc_route_requests_total{procedure=\"user.get\",status_class=\"2xx\"} 1")
        assertHasLine(text, "kotandem_rpc_route_requests_total{procedure=\"user.get\",status_class=\"5xx\"} 2")
        assertHasLine(
            text,
            "kotandem_rpc_route_duration_seconds_bucket{procedure=\"user.get\",status_class=\"2xx\",le=\"0.005\"} 1",
        )
        assertHasLine(
            text,
            "kotandem_rpc_route_duration_seconds_bucket{procedure=\"user.get\",status_class=\"5xx\",le=\"2.5\"} 1",
        )
        assertHasLine(
            text,
            "kotandem_rpc_route_duration_seconds_bucket{procedure=\"user.get\",status_class=\"5xx\",le=\"30\"} 2",
        )
        assertHasLine(
            text,
            "kotandem_rpc_route_duration_seconds_bucket{procedure=\"user.get\",status_class=\"5xx\",le=\"+Inf\"} 2",
        )
        assertHasLine(
            text,
            "kotandem_rpc_route_duration_seconds_sum{procedure=\"user.get\",status_class=\"2xx\"} 0.005",
        )
        assertHasLine(
            text,
            "kotandem_rpc_route_duration_seconds_sum{procedure=\"user.get\",status_class=\"5xx\"} 32.5",
        )
        assertHasLine(
            text,
            "kotandem_rpc_route_duration_seconds_count{procedure=\"user.get\",status_class=\"5xx\"} 2",
        )
        assertEquals(
            1,
            text.lines().count { it == "# TYPE kotandem_rpc_route_duration_seconds histogram" },
        )
        assertTrue(
            text.indexOf("status_class=\"2xx\"") < text.indexOf("status_class=\"5xx\""),
        )
    }

    @Test
    fun escapesLabelValuesInSingleLineSamples() {
        val key = RpcRouteKey("bad\"route\\name\nnext", "2\"xx")
        val text = PrometheusMetrics.render(
            Metrics(rpcRoutes = mapOf(key to LatencyHistogram().record(1))),
        )
        assertTrue(
            """kotandem_rpc_route_requests_total{procedure="bad\"route\\name\nnext",status_class="2\"xx"} 1""" in text,
        )
        assertTrue(
            """kotandem_rpc_route_duration_seconds_count{procedure="bad\"route\\name\nnext",status_class="2\"xx"} 1""" in text,
        )
    }

    @Test
    fun omitsDatabaseAndRouteFamiliesWithoutData() {
        val text = PrometheusMetrics.render(Metrics())
        assertFalse("kotandem_db_" in text)
        assertFalse("kotandem_rpc_route_duration_seconds" in text)
        assertTrue("kotandem_rpc_requests_total 0" in text)
        assertTrue(text.endsWith("\n"))
    }

    private fun assertHasLine(text: String, expected: String) {
        assertTrue(expected in text.lines(), "Missing Prometheus line: $expected")
    }
}
