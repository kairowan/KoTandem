package io.kotandem.data.postgres.connection

import io.kotandem.core.context.Deadline
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.RequestIds
import io.kotandem.core.context.withRequestContext
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.error.TransactionTimeout
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.Database
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Project Name: KoTandem
 * Class Name: PostgresStreamTest
 * Description: 在临时 PostgreSQL 验证单行模式流式结果的字段复制、背压、取消、超时、行上限和错误复用。
 */
@OptIn(ExperimentalForeignApi::class)
class PostgresStreamTest {
    private val info = checkNotNull(getenv("KOTANDEM_TEST_POSTGRES")?.toKString())

    @Test
    fun cancellableConnectionFailureDoesNotExposeConfiguration(): Unit = runBlocking {
        val marker = "stream_private_connection_value"
        val db = postgres("invalid_key=$marker")
        try {
            val failure = assertFailsWith<DatabaseUnavailable> { db.stream("SELECT 1 AS value").collect() }
            assertEquals("Database unavailable", failure.message)
            assertFalse(failure.toString().contains(marker))
        } finally {
            db.close()
        }
    }

    @Test
    fun streamAlsoHonorsTheCurrentRequestDeadline(): Unit = runBlocking {
        val db = postgres(info, capacity = 1, streamCapacity = 1)
        try {
            val context = RequestContext(
                requestId = RequestIds.next(),
                traceId = RequestIds.next(),
                procedure = "test.stream.deadline",
                deadline = Deadline.after(50.milliseconds),
            )
            withRequestContext(context) {
                assertFailsWith<TransactionTimeout> {
                    db.stream("SELECT pg_sleep(1) AS value").collect()
                }
            }
            assertEquals(1, db.stream("SELECT 1 AS one").single().int("one"))
        } finally {
            db.close()
        }
    }

    @Test
    fun streamsEmptyAndMultipleRowsWithNamesNullsParametersAndTypeValidation(): Unit = runBlocking {
        val db = postgres(info, capacity = 1, streamCapacity = 1)
        try {
            val empty = db.stream(
                "SELECT \$1::text AS label, NULL::text AS optional, 7::int AS count WHERE false",
                SqlParameter.text("ignored"),
                batchSize = 2,
                maxRows = 10,
            ).toList()
            assertTrue(empty.isEmpty())
            assertFailsWith<IllegalStateException> {
                db.stream("SELECT 1 AS duplicate, 2 AS duplicate WHERE false").toList()
            }
            val rows = db.stream(
                "SELECT g::int AS id, CASE WHEN g % 2 = 0 THEN NULL ELSE \$1::text || g::text END AS label, " +
                    "\$2::int AS base FROM generate_series(1, 5) AS g ORDER BY g",
                SqlParameter.text("row-"),
                SqlParameter.int(10),
                batchSize = 2,
                maxRows = 100,
            ).toList()
            assertEquals(listOf(1, 2, 3, 4, 5), rows.map { it.int("id") })
            assertNull(rows[1].textOrNull("label"))
            assertEquals("row-1", rows[0].text("label"))
            assertEquals(10, rows[0].int("base"))
            assertFailsWith<IllegalStateException> { rows[0].long("missing") }
            assertFailsWith<IllegalStateException> { rows[0].int("label") }
            assertFailsWith<IllegalStateException> {
                db.stream("SELECT 'not-an-int' AS value").collect { row -> row.int("value") }
            }
            assertEquals(
                listOf(1, 2, 3),
                db.stream("SELECT g::int AS value FROM generate_series(1, 3) AS g ORDER BY g", batchSize = 2)
                    .toList().map { it.int("value") },
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun slowCollectorHoldsBackServerDataWithoutOccupyingTheOrdinaryPool(): Unit = runBlocking {
        val db = postgres(info, capacity = 1, streamCapacity = 1)
        try {
            val first = CompletableDeferred<Int>()
            val resume = CompletableDeferred<Unit>()
            val done = CompletableDeferred<Unit>()
            var total = 0
            var streamPid = ""
            val reader = launch {
                db.stream(
                    "SELECT pg_backend_pid()::text AS pid, g::int AS id, repeat('x', 65536) AS body " +
                        "FROM generate_series(1, 128) AS g",
                    batchSize = 2,
                ).collect { row ->
                    if (total == 0) {
                        streamPid = row.text("pid")
                        first.complete(row.int("id"))
                        resume.await()
                    }
                    total++
                }
                done.complete(Unit)
            }
            try {
                withTimeout(5_000) { assertEquals(1, first.await()) }
                assertEquals("1", db.transaction { query("SELECT 1").single().single() })
                withTimeout(5_000) {
                    while (true) {
                        val active = db.transaction {
                            query(
                                "SELECT state, COALESCE(wait_event, '') FROM pg_stat_activity WHERE pid = \$1::int",
                                streamPid,
                            ).single()
                        }
                        if (active[0] == "active" && active[1] == "ClientWrite") break
                        delay(20)
                    }
                }
                assertFalse(done.isCompleted)
                resume.complete(Unit)
                withTimeout(5_000) { done.await() }
                assertEquals(128, total)
            } finally {
                resume.complete(Unit)
                reader.cancelAndJoin()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun maxRowsStopsReadingAndLeavesConnectionReusable(): Unit = runBlocking {
        val db = postgres(info, capacity = 1, streamCapacity = 1)
        try {
            val limited = db.stream(
                "SELECT pg_backend_pid()::text AS pid, g::int AS id FROM generate_series(1, 100) AS g ORDER BY g",
                batchSize = 4,
                maxRows = 7,
            ).toList()
            assertEquals((1..7).toList(), limited.map { it.int("id") })
            val pid = limited.first().text("pid")
            val next = db.stream("SELECT pg_backend_pid()::text AS pid, 42::int AS id", batchSize = 1).single()
            assertEquals(pid, next.text("pid"))
            assertEquals(42, next.int("id"))
            assertTrue(db.stream("SELECT 1 / 0 AS boom", maxRows = 0).toList().isEmpty())
            assertEquals(100, db.stream("SELECT g::int AS id FROM generate_series(1, 100) AS g").toList().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun timeoutsAndCancellationDrainServerWorkWithoutLeakingConnections(): Unit = runBlocking {
        val control = postgres(info, capacity = 1)
        try {
            suspend fun otherConnections(): Int {
                val count = control.transaction {
                    query(
                        "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() " +
                            "AND backend_type = 'client backend' AND pid <> pg_backend_pid()",
                    ).single().single()
                }
                return checkNotNull(count).toInt()
            }
            val baseline = otherConnections()
            val db = postgres(info, capacity = 1, streamCapacity = 1)
            try {
                val elapsed = TimeSource.Monotonic.markNow()
                assertFailsWith<TransactionTimeout> {
                    db.stream(
                        "SELECT g::int AS id, pg_sleep(0.02) FROM generate_series(1, 100) AS g " +
                            "/* stream-timeout-probe */",
                        batchSize = 1,
                        timeoutMillis = 60,
                    ).collect()
                }
                assertTrue(elapsed.elapsedNow() < 3.seconds)
                assertEquals(0, activeCount(db, "stream-timeout-probe"))
                assertNull(
                    withTimeoutOrNull(70) {
                        db.stream(
                            "SELECT g::int AS id, pg_sleep(0.02) FROM generate_series(1, 100) AS g " +
                                "/* stream-cancel-probe */",
                            batchSize = 1,
                        ).collect()
                    },
                )
                assertEquals(0, activeCount(db, "stream-cancel-probe"))
                val first = db.stream(
                    "SELECT g::int AS id FROM generate_series(1, 100000) AS g /* stream-take-probe */",
                    batchSize = 1,
                ).first()
                assertEquals(1, first.int("id"))
                assertEquals(0, activeCount(db, "stream-take-probe"))
                assertEquals(1, db.stream("SELECT 1 AS one").single().int("one"))
                assertTrue(otherConnections() <= baseline + 2)
            } finally {
                db.close()
            }
            withTimeout(5_000) {
                while (otherConnections() > baseline) delay(20)
            }
            assertTrue(otherConnections() <= baseline)
        } finally {
            control.close()
        }
    }

    @Test
    fun streamErrorsCleanUpPartialRowsColumnsAndConsumerFailuresBeforeReuse(): Unit = runBlocking {
        val db = postgres(info, capacity = 1, streamCapacity = 1)
        try {
            val pid = db.stream("SELECT pg_backend_pid()::text AS pid").single().text("pid")
            val seen = mutableListOf<Int>()
            assertFailsWith<IllegalStateException> {
                db.stream(
                    "SELECT pg_backend_pid()::text AS pid, (10 / (3 - g))::int AS value " +
                        "FROM generate_series(1, 5) AS g",
                    batchSize = 1,
                ).collect { seen.add(it.int("value")) }
            }
            assertEquals(listOf(5, 10), seen)
            val afterError = db.stream("SELECT pg_backend_pid()::text AS pid, 1::int AS value").single()
            assertEquals(pid, afterError.text("pid"))
            assertEquals(1, afterError.int("value"))
            assertFailsWith<IllegalStateException> {
                db.stream("SELECT 1 AS dup, 2 AS dup").collect()
            }
            assertEquals(pid, db.stream("SELECT pg_backend_pid()::text AS pid").single().text("pid"))
            assertFailsWith<IllegalStateException> {
                db.stream("SELECT 'bad' AS value, pg_backend_pid()::text AS pid").collect { it.int("value") }
            }
            assertEquals("1", db.transaction { query("SELECT 1").single().single() })
        } finally {
            db.close()
        }
    }

    private suspend fun activeCount(database: Database, marker: String): Int {
        val count = database.transaction {
            query(
                "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() " +
                    "AND state = 'active' AND query LIKE \$1",
                "%$marker%",
            ).single().single()
        }
        return checkNotNull(count).toInt()
    }
}
