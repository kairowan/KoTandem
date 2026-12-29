package io.kotandem.data.postgres.connection

import io.kotandem.core.logging.DatabaseOutcome
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.SqlFinished
import io.kotandem.core.logging.TransactionFinished
import io.kotandem.core.logging.TransactionStatus
import io.kotandem.data.error.CommitResultUnknown
import io.kotandem.data.error.ConstraintKind
import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.error.TransactionTimeout
import io.kotandem.data.repository.Column
import io.kotandem.data.repository.SqlTable
import io.kotandem.data.repository.repository
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlTelemetry
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.Propagation
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: PostgresTest
 * Description: 在独立的临时 PostgreSQL 中验证绑定、会话隔离、事务回滚和坏连接替换。
 */
@OptIn(ExperimentalForeignApi::class)
class PostgresTest {
    private val info = checkNotNull(getenv("KOTANDEM_TEST_POSTGRES")?.toKString())

    @Test
    fun reportsSlowBoundSqlWithoutTextOrValues(): Unit = runBlocking {
        val statements = mutableListOf<SqlFinished>()
        val transactions = mutableListOf<TransactionFinished>()
        val sink = EventSink {
            if (it is SqlFinished) statements.add(it)
            if (it is TransactionFinished) transactions.add(it)
        }
        val db = postgres(info, telemetry = SqlTelemetry(sink, slowQueryMillis = 10))
        try {
            db.transaction {
                query("SELECT pg_sleep(0.025), $1::text, 'private_literal'", "private_value")
            }
        } finally {
            db.close()
        }
        val sql = statements.single()
        assertTrue(sql.slow && sql.log && sql.durationMicros >= 10_000)
        assertEquals(1, sql.call.parameterCount)
        assertEquals(DatabaseOutcome.SUCCESS, sql.outcome)
        assertEquals(transactions.single().transactionId, sql.call.transactionId)
        assertEquals(TransactionStatus.COMMITTED, transactions.single().status)
        assertFalse("private" in sql.toString() || "pg_sleep" in sql.toString())
    }

    @Test
    fun typedRepositoryBindsAndMapsByColumnName(): Unit = runBlocking {
        val id = Column<Long>("id", SqlParameter::long)
        val name = Column<String>("name", SqlParameter::text)
        val table = SqlTable("profiles", id, listOf(name, id), setOf(name)) { long("id") to text("name") }
        val db = postgres(info, capacity = 1)
        try {
            db.transaction {
                query("CREATE TEMP TABLE profiles (id bigint PRIMARY KEY, name text NOT NULL)")
                val users = repository(table)
                val quoted = "O'Connor; --"
                assertEquals(1L to quoted, users.insert(1) { set(name, quoted) })
                users.insert(2) { set(name, "Ada") }
                users.insert(3) { set(name, "Ada") }
                assertEquals(1L to quoted, users.findById(1))
                assertEquals(listOf(2L to "Ada"), users.list(limit = 1, offset = 1) {
                    gt(id, 1L)
                    like(name, "A%")
                    orderBy(id, descending = true)
                })
                assertEquals(2L to quoted, users.updateById(2) { set(name, quoted) })
                assertEquals(2L to quoted, users.deleteById(2))
                assertEquals(null, users.findById(2))
                assertEquals(1L, fetch("SELECT name, id FROM profiles WHERE id = 1").one { long("id") })
                assertFailsWith<IllegalStateException> { fetch("SELECT id FROM profiles").oneOrNull { long("id") } }
                assertFailsWith<IllegalArgumentException> { users.updateById(1) { set(id, 2L) } }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun independentReadsResetTheSessionAndJoinExistingTransactions(): Unit = runBlocking {
        val id = Column<String>("id", SqlParameter::text)
        val name = Column<String>("username", SqlParameter::text)
        val users = SqlTable("kotandem.users", id, listOf(id, name), setOf(name)) { text("username") }
        val db = postgres(info, capacity = 1)
        try {
            val original = checkNotNull(users.findById(db, "10001"))
            assertEquals(null, users.findById(db, "10001' OR TRUE --"))
            assertFailsWith<IllegalStateException> {
                db.transaction {
                    repository(users).updateById("10001") { set(name, "pending") }
                    assertEquals("pending", users.findById(db, "10001"))
                    error("rollback")
                }
            }
            assertEquals(original, users.findById(db, "10001"))
            db.transaction { query("CREATE TEMP TABLE stale (id text PRIMARY KEY)") }
            val stale = SqlTable("stale", id, listOf(id), emptySet()) { text("id") }
            assertFailsWith<IllegalStateException> { stale.findById(db, "10001") }
            assertEquals(original, users.findById(db, "10001"))
        } finally {
            db.close()
        }
    }

    @Test
    fun notificationsFollowCommitAndReleaseTheirDedicatedSession(): Unit = runBlocking {
        val db = postgres(info, capacity = 1)
        val ready = CompletableDeferred<Unit>()
        val changed = CompletableDeferred<Unit>()
        val listener = launch {
            listenPostgres(info, "test_updates", { ready.complete(Unit) }, { changed.complete(Unit) })
        }
        try {
            withTimeout(5_000) { ready.await() }
            assertFailsWith<IllegalStateException> {
                db.transaction {
                    query("NOTIFY test_updates")
                    error("rollback")
                }
            }
            assertEquals(null, withTimeoutOrNull(300) { changed.await() })
            db.transaction { query("NOTIFY test_updates") }
            withTimeout(5_000) { changed.await() }
            listener.cancelAndJoin()
            db.transaction {
                val count = query("""SELECT count(*) FROM pg_stat_activity WHERE query = 'LISTEN "test_updates"'""")
                assertEquals("0", count.single().single())
            }
        } finally {
            listener.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun connectionErrorsDoNotExposeConfiguration(): Unit = runBlocking {
        val marker = "private_connection_value"
        val db = postgres("invalid_key=$marker")
        try {
            val failure = assertFailsWith<DatabaseUnavailable> { db.transaction { Unit } }
            assertFalse(failure.toString().contains(marker))
            assertEquals("Database unavailable", failure.message)
        } finally {
            db.close()
        }
    }

    @Test
    fun replacesDisconnectedIdleSessionsBeforeTransactionsAndIndependentReads(): Unit = runBlocking {
        val db = postgres(info, capacity = 1)
        val control = postgres(info, capacity = 1)
        val id = Column<String>("id", SqlParameter::text)
        val users = SqlTable("kotandem.users", id, listOf(id), emptySet()) { text("id") }
        try {
            suspend fun disconnect() {
                val pid = db.transaction { query("SELECT pg_backend_pid()").single().single() }
                control.transaction {
                    val result = query("SELECT pg_terminate_backend($1::int, 3000)", pid)
                    assertEquals("t", result.single().single())
                }
            }
            disconnect()
            var calls = 0
            db.transaction {
                calls++
                assertEquals("1", query("SELECT 1").single().single())
            }
            assertEquals(1, calls)
            disconnect()
            assertEquals("10001", users.findById(db, "10001"))
        } finally {
            control.close()
            db.close()
        }
    }

    @Test
    fun preparedTransactionRebindsAndForgetsPlansAfterSessionReset(): Unit = runBlocking {
        val first = "SELECT $1::text, prepare_time FROM pg_prepared_statements WHERE name = 'kotandem_tx_0'"
        val second = "SELECT $1::int, $2::text"
        val db = postgresAsync(info, capacity = 1, reusableTransaction = listOf(first, second),
            prepareReusableTransaction = true)
        try {
            suspend fun execute(value: String) = db.transaction(isolation = Isolation.READ_COMMITTED) {
                val row = query(first, value).single()
                assertEquals(value, row[0])
                assertEquals(listOf("42", value), query(second, "42", value).single())
                checkNotNull(row[1])
            }
            val preparedAt = execute("first")
            assertEquals(preparedAt, execute("中文 ' ?"))
            // 读出两条已准备的语句，额外查询使下次借用必须重置。
            val count = "SELECT count(*) FROM pg_prepared_statements WHERE name IN ('kotandem_tx_0','kotandem_tx_1')"
            assertEquals("2", db.transaction { query(count).single().single() })
            assertEquals("0", db.transaction { query(count).single().single() })
            assertNotEquals(preparedAt, execute("after reset"))
            assertFailsWith<IllegalStateException> {
                db.transaction(isolation = Isolation.READ_COMMITTED) {
                    query(first, "rollback")
                    error("abort")
                }
            }
            assertEquals("0", db.transaction { query(count).single().single() })
            execute("after rollback")
        } finally {
            db.close()
        }
    }

    @Test
    fun transactionReuseRequiresExactSequenceAndConfirmedCommit(): Unit = runBlocking {
        // 仅在隔离测试里故意留下标记，用它观察 DISCARD ALL。真实复用清单禁止修改会话设置。
        val marker = "SELECT set_config('application_name', $1, false)"
        val read = "SELECT $1::text"
        for (async in listOf(true, false)) {
            val approved = mutableListOf(marker, read)
            val db = postgres(info, capacity = 1, nonBlocking = async, reusableTransaction = approved)
            approved.clear()
            try {
                suspend fun observed() = db.transaction {
                    query("SELECT current_setting('application_name')").single().single()
                }
                val original = observed()
                db.transaction(isolation = Isolation.READ_COMMITTED) {
                    query(marker, "matched")
                    assertEquals("bound", query(read, "bound").single().single())
                }
                assertEquals("matched", observed())
                assertEquals(original, observed())
                for (steps in listOf(listOf(marker), listOf(read, marker), listOf(marker, read, read),
                    listOf(marker, "$read "), listOf(read, marker, read))) {
                    db.transaction(isolation = Isolation.READ_COMMITTED) {
                        for (sql in steps) query(sql, "unexpected")
                    }
                    assertEquals(original, observed())
                }
                db.transaction {
                    query(marker, "wrong_isolation")
                    query(read, "ok")
                }
                assertEquals(original, observed())
                assertFailsWith<IllegalStateException> {
                    db.transaction(isolation = Isolation.READ_COMMITTED) {
                        query(marker, "rolled_back")
                        query(read, "ok")
                        error("rollback")
                    }
                }
                assertEquals(original, observed())
                db.transaction(isolation = Isolation.READ_COMMITTED) {
                    query(marker, "nested")
                    db.transaction(propagation = Propagation.NESTED) { query(read, "ok") }
                }
                assertEquals(original, observed())
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun primaryKeyReuseRebindsValuesChangesProjectionAndResetsDirtySessions(): Unit = runBlocking {
        val id = Column<String>("id", SqlParameter::text)
        val name = Column<String>("username", SqlParameter::text)
        val ids = SqlTable("kotandem.users", id, listOf(id), emptySet()) { text("id") }
        val users = SqlTable("kotandem.users", id, listOf(id, name), emptySet()) { text("username") }
        for (async in listOf(true, false)) {
            val db = postgres(info, capacity = 1, nonBlocking = async, reusePrimaryKeyReads = true)
            val control = postgres(info, capacity = 1)
            try {
                assertEquals("10001", ids.findById(db, "10001"))
                assertEquals(null, ids.findById(db, "10001' OR TRUE --"))
                assertEquals("10001", ids.findById(db, "10001"))
                val username = checkNotNull(users.findById(db, "10001"))
                assertEquals(null, users.findById(db, "missing"))
                assertEquals(username, users.findById(db, "10001"))
                // 切换投影时解析失败，不能让后续读取沿用已失效的匿名语句。
                val missing = Column<String>("no_such_column", SqlParameter::text)
                val invalid = SqlTable("kotandem.users", id, listOf(id, missing), emptySet()) { text("no_such_column") }
                assertFailsWith<IllegalStateException> { invalid.findById(db, "10001") }
                assertEquals(username, users.findById(db, "10001"))
                assertEquals("10001", ids.findById(db, "10001"))
                val pid = db.transaction {
                    query("SET application_name = 'dirty_session'")
                    query("SELECT pg_backend_pid()").single().single()
                }
                assertEquals("10001", ids.findById(db, "10001"))
                db.transaction {
                    val row = query("SELECT pg_backend_pid(), current_setting('application_name')").single()
                    assertEquals(pid, row[0])
                    assertNotEquals("dirty_session", row[1])
                }
                assertEquals("10001", ids.findById(db, "10001"))
                control.transaction {
                    assertEquals("t", query("SELECT pg_terminate_backend($1::int, 3000)", pid).single().single())
                }
                assertEquals("10001", ids.findById(db, "10001"))
            } finally {
                control.close()
                db.close()
            }
        }
    }

    @Test
    fun reusesCleanSessionsAndBindsNullableText(): Unit = runBlocking {
        val db = postgres(info, capacity = 1)
        try {
            val pid = db.transaction {
                query("SET application_name = 'old_session'")
                query("SELECT pg_backend_pid()").single().single()
            }
            db.transaction {
                val payload = "张'三; --"
                val row = query(
                    "SELECT pg_backend_pid(), current_setting('application_name'), $1::text, $2::text, $3::text",
                    payload, null, "",
                ).single()
                assertEquals(pid, row[0])
                assertNotEquals("old_session", row[1])
                assertEquals(listOf(payload, null, ""), row.drop(2))
                assertFailsWith<IllegalArgumentException> { query("SELECT $1::text", "a\u0000b") }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun nestedFailureRestoresTheOuterTransactionAndItsIsolation(): Unit = runBlocking {
        val db = postgres(info, capacity = 1)
        try {
            db.transaction(isolation = Isolation.REPEATABLE_READ) {
                assertEquals("repeatable read", query("SHOW transaction_isolation").single().single())
                query("CREATE TEMP TABLE scoped(id integer PRIMARY KEY)")
                query("INSERT INTO scoped VALUES (1)")
                db.transaction(Propagation.NESTED) {
                    query("INSERT INTO scoped VALUES (2)")
                    val violation = assertFailsWith<ConstraintViolation> {
                        db.transaction(Propagation.NESTED) {
                            query("INSERT INTO scoped VALUES (3)")
                            query("INSERT INTO scoped VALUES (1)")
                        }
                    }
                    assertEquals(ConstraintKind.UNIQUE, violation.kind)
                    query("INSERT INTO scoped VALUES (4)")
                }
                assertEquals(listOf("1", "2", "4"), query("SELECT id FROM scoped ORDER BY id").map { it.single() })
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun independentCommitSurvivesOuterRollbackAndTimeoutDiscardsWrites(): Unit = runBlocking {
        val db = postgres(info, capacity = 2)
        try {
            db.transaction { query("CREATE TABLE kotandem.independent_tx (id integer PRIMARY KEY)") }
            assertFailsWith<IllegalArgumentException> {
                db.transaction(isolation = Isolation.READ_COMMITTED) {
                    assertEquals("read committed", query("SHOW transaction_isolation").single().single())
                    val outer = query("SELECT pg_backend_pid()")
                    query("INSERT INTO kotandem.independent_tx VALUES (1)")
                    db.transaction(Propagation.REQUIRES_NEW, Isolation.SERIALIZABLE) {
                        assertEquals("serializable", query("SHOW transaction_isolation").single().single())
                        assertNotEquals(outer, query("SELECT pg_backend_pid()"))
                        query("INSERT INTO kotandem.independent_tx VALUES (2)")
                    }
                    assertEquals(outer, query("SELECT pg_backend_pid()"))
                    throw IllegalArgumentException("abort outer")
                }
            }
            assertFailsWith<TransactionTimeout> {
                db.transaction(timeoutMillis = 50) {
                    query("INSERT INTO kotandem.independent_tx VALUES (3)")
                    query("SELECT pg_sleep(0.1)")
                }
            }
            db.transaction {
                assertEquals("2", query("SELECT id FROM kotandem.independent_tx").single().single())
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun cancelledOrAbortedTransactionsNeverPersist(): Unit = runBlocking {
        val db = postgres(info, capacity = 1)
        try {
            db.transaction { query("CREATE TABLE kotandem.tx_test (n integer PRIMARY KEY)") }
            assertFailsWith<CancellationException> {
                db.transaction {
                    query("INSERT INTO kotandem.tx_test VALUES (1)")
                    throw CancellationException("cancel write")
                }
            }
            assertFailsWith<CommitResultUnknown> {
                db.transaction {
                    query("INSERT INTO kotandem.tx_test VALUES (2)")
                    assertFailsWith<ConstraintViolation> { query("INSERT INTO kotandem.tx_test VALUES (2)") }
                }
            }
            db.transaction {
                assertEquals("0", query("SELECT count(*) FROM kotandem.tx_test").single().single())
            }
        } finally {
            db.close()
        }
    }
}
