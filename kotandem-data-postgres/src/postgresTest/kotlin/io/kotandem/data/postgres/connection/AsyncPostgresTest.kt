package io.kotandem.data.postgres.connection

import io.kotandem.data.error.CommitResultUnknown
import io.kotandem.data.error.ConstraintKind
import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.error.DeadlockDetected
import io.kotandem.data.error.SerializationFailure
import io.kotandem.data.error.TransactionTimeout
import io.kotandem.data.pool.ConnectionPool
import io.kotandem.data.postgres.connection.readiness.kt_poll_fd
import io.kotandem.data.statement.SqlParameter
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix.POLLIN
import platform.posix.POLLOUT
import platform.posix.close
import platform.posix.pipe
import platform.posix.write
import platform.posix.getenv
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Project Name: KoTandem
 * Class Name: AsyncPostgresTest
 * Description: 在临时 PostgreSQL 验证非阻塞等待让出调度器、取消、SQLSTATE 分类与提交结果未知。
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class)
class AsyncPostgresTest {
    private val info = checkNotNull(getenv("KOTANDEM_TEST_POSTGRES")?.toKString())

    @Test
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun dedicatedWorkerYieldsOnLongWaitAndStaysOwnedByCaller(): Unit = runBlocking {
        val worker = newFixedThreadPoolContext(1, "postgres-test")
        try {
            val db = postgres(info, capacity = 2, workerDispatcher = worker)
            try {
                withTimeout(5.seconds) {
                    val started = CompletableDeferred<Unit>()
                    val waiting = launch {
                        db.transaction {
                            check(kotlin.coroutines.coroutineContext[ContinuationInterceptor] === worker)
                            started.complete(Unit)
                            query("SELECT pg_sleep(10)")
                        }
                    }
                    started.await()
                    db.transaction { assertEquals("1", query("SELECT 1").single().single()) }
                    waiting.cancelAndJoin()
                    db.transaction { assertEquals("2", query("SELECT 2").single().single()) }
                }
            } finally {
                db.close()
            }
            withContext(worker) { assertTrue(kotlin.coroutines.coroutineContext[ContinuationInterceptor] === worker) }
        } finally {
            worker.close()
        }
    }

    @Test
    fun asyncQueriesYieldTheDispatcherAndReturnDetachedRows(): Unit = runBlocking {
        val dispatcher = Dispatchers.Default.limitedParallelism(1)
        val db = ConnectionPool(1, dispatcher) { openAsyncConnection(info) }
        try {
            val started = CompletableDeferred<Unit>()
            val observed = CompletableDeferred<Unit>()
            val observer = launch(dispatcher) {
                started.await()
                observed.complete(Unit)
            }
            val result = db.transaction {
                started.complete(Unit)
                query("SELECT pg_sleep(0.2)")
                assertTrue(observed.isCompleted, "The dispatcher stayed blocked while waiting for PostgreSQL")
                fetch(
                    "SELECT $1::text AS label, $2::text AS optional, $3::int AS count",
                    SqlParameter.text("O'Connor"), SqlParameter.text(null), SqlParameter.int(7),
                )
            }
            observer.join()
            // 另一条事务已复用连接；先前返回的结果仍只持有驱动边界复制的值。
            db.transaction { query("SELECT 1") }
            val row = result.one(listOf("label", "optional", "count")) {
                Triple(text("label"), textOrNull("optional"), int("count"))
            }
            assertEquals(Triple("O'Connor", null, 7), row)
        } finally {
            db.close()
        }
    }

    @Test
    fun cancelledRegistrationCannotWakeANewWaitOnTheSameDescriptor(): Unit = runBlocking {
        withTimeout(3000) {
            memScoped {
                val fds = allocArray<IntVar>(2)
                check(pipe(fds) == 0)
                val selector = SocketSelector()
                try {
                    val old = launch(start = CoroutineStart.UNDISPATCHED) { selector.await(fds[0], POLLIN) }
                    old.cancelAndJoin()
                    val next = launch(start = CoroutineStart.UNDISPATCHED) { selector.await(fds[0], POLLIN) }
                    delay(40)
                    assertTrue(next.isActive)
                    assertEquals(0, kt_poll_fd(fds[0], POLLIN, 0))
                    assertEquals(POLLOUT, kt_poll_fd(fds[1], POLLOUT, 0))
                    val byte = alloc<ByteVar>().apply { value = 1 }
                    assertEquals(1L, write(fds[1], byte.ptr, 1.convert()))
                    next.join()
                    assertEquals(POLLIN, kt_poll_fd(fds[0], POLLIN, 0))
                } finally {
                    selector.shutdown()
                    close(fds[0])
                    close(fds[1])
                }
            }
        }
    }

    @Test
    fun concurrentLongReadsCanCancelOneWaitAndReuseThePool(): Unit = runBlocking {
        val db = postgresAsync(info, capacity = 3)
        try {
            val started = CompletableDeferred<Unit>()
            val stalled = launch {
                db.transaction {
                    started.complete(Unit)
                    query("SELECT pg_sleep(5)")
                }
            }
            started.await()
            val other = async { db.transaction { query("SELECT 2, pg_sleep(0.15)").single().first() } }
            delay(40)
            stalled.cancelAndJoin()
            assertEquals("2", other.await())
            repeat(3) {
                assertEquals("1", db.transaction { query("SELECT 1, pg_sleep(0.01)").single().first() })
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun cancelledQueryCancelsServerWorkAndReusesConnection(): Unit = runBlocking {
        val db = postgresAsync(info, capacity = 1)
        try {
            val pid = db.transaction { query("SELECT pg_backend_pid()").single().single() }
            val elapsed = TimeSource.Monotonic.markNow()
            val cancelled = withTimeoutOrNull(250) {
                db.transaction { query("SELECT pg_sleep(5)") }
            }
            assertNull(cancelled)
            assertTrue(elapsed.elapsedNow() < 4.seconds, "PostgreSQL cancellation took too long")
            db.transaction {
                assertEquals(pid, query("SELECT pg_backend_pid()").single().single())
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun parameterlessQueriesStillRejectMultipleStatementsBeforeExecution(): Unit = runBlocking {
        val db = postgresAsync(info, capacity = 1)
        try {
            db.transaction { query("CREATE TABLE kotandem.async_single_statement (id integer)") }
            assertFailsWith<IllegalStateException> {
                db.transaction { query("INSERT INTO kotandem.async_single_statement VALUES (1); COMMIT") }
            }
            db.transaction {
                assertEquals("0", query("SELECT count(*) FROM kotandem.async_single_statement").single().single())
                query("DROP TABLE kotandem.async_single_statement")
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun asyncErrorsFollowSqlStateClassification(): Unit = runBlocking {
        val db = postgresAsync(info, capacity = 1)
        try {
            val unique = assertFailsWith<ConstraintViolation> { db.transaction { query(raise("23505")) } }
            assertEquals(ConstraintKind.UNIQUE, unique.kind)
            val check = assertFailsWith<ConstraintViolation> { db.transaction { query(raise("23514")) } }
            assertEquals(ConstraintKind.CHECK, check.kind)
            assertFailsWith<SerializationFailure> { db.transaction { query(raise("40001")) } }
            assertFailsWith<DeadlockDetected> { db.transaction { query(raise("40P01")) } }
            assertFailsWith<TransactionTimeout> { db.transaction { query(raise("57014")) } }
            assertFailsWith<IllegalStateException> { db.transaction { query(raise("22012")) } }
            db.transaction { assertEquals("1", query("SELECT 1").single().single()) }
        } finally {
            db.close()
        }
    }

    @Test
    fun commitFailureIsCommitResultUnknownAndIsNotReplayed(): Unit = runBlocking {
        val db = postgresAsync(info, capacity = 1)
        try {
            db.transaction {
                query("CREATE TABLE kotandem.async_commit_test (id integer PRIMARY KEY)")
                query(
                    "CREATE FUNCTION kotandem.async_commit_reject() RETURNS trigger LANGUAGE plpgsql AS " +
                        "\$\$ BEGIN RAISE EXCEPTION 'reject commit'; END \$\$",
                )
                query(
                    "CREATE CONSTRAINT TRIGGER async_commit_reject AFTER INSERT ON kotandem.async_commit_test " +
                        "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW " +
                        "EXECUTE FUNCTION kotandem.async_commit_reject()",
                )
            }
            val failure = assertFailsWith<CommitResultUnknown> {
                db.transaction { query("INSERT INTO kotandem.async_commit_test VALUES (1)") }
            }
            assertTrue(failure.cause is IllegalStateException)
            db.transaction {
                assertEquals("0", query("SELECT count(*) FROM kotandem.async_commit_test").single().single())
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun explicitBlockingModeRemainsCompatible(): Unit = runBlocking {
        val db = postgres(info, capacity = 1, nonBlocking = false)
        try {
            val row = db.transaction {
                query(
                    "SELECT $1::text AS value, $2::text AS optional, $3::int AS number",
                    "blocking", null, "7",
                ).single()
            }
            assertEquals(listOf("blocking", null, "7"), row)
            assertFailsWith<IllegalArgumentException> {
                db.transaction {
                    query("SELECT 1")
                    throw IllegalArgumentException("rollback")
                }
            }
            db.transaction { assertEquals("1", query("SELECT 1").single().single()) }
        } finally {
            db.close()
        }
    }

    private fun raise(code: String): String =
        "DO \$\$ BEGIN RAISE EXCEPTION 'classified' USING ERRCODE = '$code'; END \$\$"
}
