package io.kotandem.data.transaction

import io.kotandem.core.health.HealthStatus
import io.kotandem.data.pool.ConnectionPool
import io.kotandem.data.statement.SqlResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: DataSourceRoutingTest
 * Description: 验证显式读写路由、副本回退、名称校验以及关闭时的失败汇总和幂等性。
 */
class DataSourceRoutingTest {
    /**
     * Project Name: KoTandem
     * Class Name: FakeSession
     * Description: 返回所属假数据库标签的最小查询会话。
     */
    private class FakeSession(private val label: String) : SqlSession {
        override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> =
            listOf(listOf(label))
    }

    /**
     * Project Name: KoTandem
     * Class Name: FakeDatabase
     * Description: 记录事务与关闭调用并允许模拟关闭失败的测试数据库。
     */
    private class FakeDatabase(
        val label: String,
        val events: MutableList<String>,
        val closeFailure: Throwable? = null,
    ) : Database {
        private val session = FakeSession(label)

        override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T {
            events.add("transaction:$label")
            return block(session)
        }

        override suspend fun close() {
            events.add("close:$label")
            closeFailure?.let { throw it }
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: LabelConnection
     * Description: 返回固定标签并记录事务控制调用的最小连接，用于验证连接池安装的事务路由标记。
     */
    private class LabelConnection(private val label: String) : SqlConnection {
        override fun begin() = Unit
        override fun commit() = Unit
        override fun rollback() = Unit
        override fun close() = Unit
        override fun query(sql: String, parameters: List<String?>): List<List<String?>> = listOf(listOf(label))
        override fun fetch(sql: String, parameters: List<String?>): SqlResult =
            SqlResult(listOf("source"), listOf(listOf(label)))
    }

    @Test
    fun writesAndPlainDatabaseCallsUsePrimaryWhileReadsRotateReplicas() = runTest {
        val events = mutableListOf<String>()
        val primary = FakeDatabase("primary", events)
        val first = FakeDatabase("replica-a", events)
        val second = FakeDatabase("replica-b", events)
        val routing = DatabaseRouting(primary, listOf(first, second))

        suspend fun SqlSession.probe(): String = query("probe").single().single()!!

        assertEquals("primary", routing.transaction { probe() })
        assertEquals("primary", routing.withSession { probe() })
        assertEquals("primary", routing.write { probe() })
        assertEquals("primary", routing.forWrite().transaction { probe() })
        assertEquals("replica-a", routing.read { probe() })
        assertEquals("replica-b", routing.forRead().transaction { probe() })
        assertEquals("replica-a", routing.forRead().transaction { probe() })
        assertEquals("replica-b", routing.read { probe() })
        assertEquals(
            listOf(
                "transaction:primary",
                "transaction:primary",
                "transaction:primary",
                "transaction:primary",
                "transaction:replica-a",
                "transaction:replica-b",
                "transaction:replica-a",
                "transaction:replica-b",
            ),
            events,
        )
    }

    @Test
    fun readsFallBackToPrimaryWhenThereIsNoReplica() = runTest {
        val events = mutableListOf<String>()
        val primary = FakeDatabase("primary", events)
        val routing = DatabaseRouting(primary)
        assertEquals("primary", routing.forRead().transaction { query("probe").single().single() })
        assertEquals("primary", routing.read { query("probe").single().single() })
        assertEquals(listOf("transaction:primary", "transaction:primary"), events)
    }

    @Test
    fun registryRoutesByNameAndRejectsInvalidOrDuplicateNames() = runTest {
        val events = mutableListOf<String>()
        val primary = FakeDatabase("primary", events)
        val replica = FakeDatabase("replica", events)
        val registry = DataSourceRegistry()
        for (invalid in listOf("", "Upper", "1st", "has space", "a".repeat(65), "a/b")) {
            assertFailsWith<IllegalArgumentException> { registry.register(invalid, primary) }
        }
        registry.register("main", primary, listOf(replica))
        assertFailsWith<IllegalArgumentException> { registry.register("main", primary) }
        assertFailsWith<IllegalArgumentException> { registry.routing("Bad Name") }
        assertFailsWith<IllegalStateException> { registry.routing("missing") }
        assertEquals(listOf("main"), registry.names())
        assertEquals("primary", registry.forWrite("main").transaction { query("probe").single().single() })
        assertEquals("replica", registry.forRead("main").transaction { query("probe").single().single() })
        assertEquals("primary", registry.write("main") { query("probe").single().single() })
        assertEquals("replica", registry.read("main") { query("probe").single().single() })
        registry.close()
        assertFailsWith<IllegalStateException> { registry.register("other", primary) }
    }

    @Test
    fun activeTransactionPinsReadsAndRejectsImplicitSourceSwitches() = runTest {
        fun pool(label: String) = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { LabelConnection(label) }
        val primary = pool("primary")
        val replica = pool("replica")
        val audit = pool("audit")
        val registry = DataSourceRegistry()
        registry.register("main", primary, listOf(replica))
        registry.register("audit", audit)
        try {
            assertEquals("replica", registry.read("main") { query("probe").single().single() })
            registry.write("main") {
                assertEquals("primary", registry.forRead("main").withSession {
                    query("probe").single().single()
                })
                assertFailsWith<CrossDataSourceTransactionException> {
                    registry.forRead("audit").transaction { query("nested") }
                }
                assertEquals("primary", registry.forWrite("main").withSession {
                    query("probe").single().single()
                })
            }
            registry.read("main") {
                assertFailsWith<CrossDataSourceTransactionException> {
                    registry.forWrite("main").transaction { query("write") }
                }
                assertFailsWith<CrossDataSourceTransactionException> {
                    registry.forRead("audit").transaction { query("nested") }
                }
            }
            assertEquals("audit", registry.forRead("audit").transaction { query("probe").single().single() })
        } finally {
            registry.close()
        }
    }

    @Test
    fun routingCloseAggregatesEveryFailureAndIsIdempotent() = runTest {
        val events = mutableListOf<String>()
        val primary = FakeDatabase("primary", events, IllegalStateException("primary close failed"))
        val replica = FakeDatabase("replica", events, IllegalStateException("replica close failed"))
        val routing = DatabaseRouting(primary, listOf(replica, replica))

        val failure = assertFailsWith<IllegalStateException> { routing.close() }
        assertEquals("primary close failed", failure.message)
        assertEquals(listOf("replica close failed"), failure.suppressedExceptions.map { it.message })
        assertEquals(listOf("close:primary", "close:replica"), events)

        routing.close()
        assertEquals(listOf("close:primary", "close:replica"), events)
    }

    @Test
    fun registryCloseContinuesAfterFailuresAndDoesNotRepeatThem() = runTest {
        val events = mutableListOf<String>()
        val firstPrimary = FakeDatabase("first-primary", events, IllegalStateException("first failed"))
        val firstReplica = FakeDatabase("first-replica", events, IllegalStateException("replica failed"))
        val second = FakeDatabase("second", events)
        val registry = DataSourceRegistry()
        registry.register("first", firstPrimary, listOf(firstReplica))
        registry.register("second", second)

        val failure = assertFailsWith<IllegalStateException> { registry.close() }
        assertEquals("first failed", failure.message)
        assertEquals(listOf("replica failed"), failure.suppressedExceptions.map { it.message })
        assertEquals(
            listOf("close:first-primary", "close:first-replica", "close:second"),
            events,
        )
        registry.close()
        assertTrue(events.size == 3)
    }

    @Test
    fun healthChecksProbeEachDataSourceAndMaskDriverFailures() = runTest {
        val events = mutableListOf<String>()
        val registry = DataSourceRegistry()
        registry.register("read-replica", FakeDatabase("primary", events))
        val healthy = registry.healthChecks().single()
        assertEquals("database.read_replica", healthy.name)
        assertEquals(HealthStatus.UP, healthy.check().status)

        val unavailable = object : Database {
            override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T =
                error("private driver detail")

            override suspend fun close() = Unit
        }
        registry.register("broken", unavailable)
        val failed = registry.healthChecks().single { it.name == "database.broken" }.check()
        assertEquals(HealthStatus.DOWN, failed.status)
        assertEquals(null, failed.message)
    }
}
