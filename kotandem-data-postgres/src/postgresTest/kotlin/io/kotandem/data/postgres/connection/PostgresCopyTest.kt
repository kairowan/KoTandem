package io.kotandem.data.postgres.connection

import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.transaction.Database
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: PostgresCopyTest
 * Description: 在临时 PostgreSQL 验证 CSV COPY 导入导出、NULL 与转义、行字节上限、错误回滚和取消清理。
 */
@OptIn(ExperimentalForeignApi::class)
class PostgresCopyTest {
    private val info = checkNotNull(getenv("KOTANDEM_TEST_POSTGRES")?.toKString())
    private val roundTrip = "kotandem.copy_round_trip"
    private val limits = "kotandem.copy_limits"
    private val rollback = "kotandem.copy_rollback"
    private val roundTripColumns = listOf("id", "label", "note")

    @Test
    fun copyRoundTripPreservesNullEmptyQuotesNewlinesAndUnicode(): Unit = runBlocking {
        val db = postgres(info, capacity = 1)
        val copy = postgresCopy(info, maxRows = 100, maxBytes = 64 * 1024)
        try {
            db.transaction {
                query("DROP TABLE IF EXISTS $roundTrip")
                query("CREATE TABLE $roundTrip (id integer PRIMARY KEY, label text, note text)")
            }
            val rows = listOf(
                listOf("1", "plain", "hello"),
                listOf("2", "", "empty string"),
                listOf("3", null, "NULL above"),
                listOf("4", "a,b\"c\nd\r", null),
                listOf("5", "张'三; --", ""),
                listOf("6", " ", " leading and trailing "),
            )
            assertEquals(6, copy.copyIn(roundTrip, roundTripColumns, flowOf(*rows.toTypedArray())))
            assertEquals(rows, storedRows(db))
            val exported = mutableListOf<List<String?>>()
            assertEquals(6, copy.copyOut(roundTrip, roundTripColumns) { exported.add(it) })
            assertEquals(rows, exported.sortedBy { it[0]?.toInt() ?: 0 })
            val selected = mutableListOf<List<String?>>()
            assertEquals(6, copy.copyOut(roundTrip, listOf("label", "note")) { selected.add(it) })
            assertEquals(
                rows.map { listOf(it[1], it[2]) }.sortedBy { it[0].orEmpty() },
                selected.sortedBy { it[0].orEmpty() },
            )
            val allColumns = mutableListOf<List<String?>>()
            assertEquals(6, copy.copyOut(roundTrip) { allColumns.add(it) })
            assertEquals(rows, allColumns.sortedBy { it[0]?.toInt() ?: 0 })
            db.transaction { query("DELETE FROM $roundTrip") }
            var calls = 0
            assertEquals(0, copy.copyOut(roundTrip, roundTripColumns) { calls++ })
            assertEquals(0, calls)
        } finally {
            copy.close()
            db.close()
        }
    }

    @Test
    fun rowAndByteLimitsFailWholeImportsAndExportChecksStopBeforeExtraRows(): Unit = runBlocking {
        val db = postgres(info, capacity = 1)
        val rowLimited = postgresCopy(info, maxRows = 2, maxBytes = 1024)
        val byteLimited = postgresCopy(info, maxRows = 100, maxBytes = 10)
        val exportLimited = postgresCopy(info, maxRows = 1, maxBytes = 1024)
        val exportByteLimited = postgresCopy(info, maxRows = 100, maxBytes = 8)
        try {
            db.transaction {
                query("DROP TABLE IF EXISTS $limits")
                query("CREATE TABLE $limits (id integer PRIMARY KEY, note text)")
            }
            assertFailsWith<IllegalStateException> {
                rowLimited.copyIn(
                    limits,
                    listOf("id", "note"),
                    flowOf(listOf("1", "a"), listOf("2", "b"), listOf("3", "c")),
                )
            }
            assertEquals(0, count(db, limits))
            assertFailsWith<IllegalStateException> {
                byteLimited.copyIn(
                    limits,
                    listOf("id", "note"),
                    flowOf(listOf("1", "a"), listOf("2", "1234567")),
                )
            }
            assertEquals(0, count(db, limits))
            assertEquals(
                2,
                rowLimited.copyIn(limits, listOf("id", "note"), flowOf(listOf("1", "one"), listOf("2", "two"))),
            )
            val exported = mutableListOf<List<String?>>()
            assertFailsWith<IllegalStateException> {
                exportLimited.copyOut(limits, listOf("id", "note")) { exported.add(it) }
            }
            assertEquals(1, exported.size)
            val byteExported = mutableListOf<List<String?>>()
            assertFailsWith<IllegalStateException> {
                exportByteLimited.copyOut(limits, listOf("id", "note")) { byteExported.add(it) }
            }
            assertEquals(1, byteExported.size)
        } finally {
            rowLimited.close()
            byteLimited.close()
            exportLimited.close()
            exportByteLimited.close()
            db.close()
        }
    }

    @Test
    fun copyErrorAndCancellationRollBackPartialDataAndNextCopyUsesAFreshConnection(): Unit = runBlocking {
        val db = postgres(info, capacity = 1)
        val copy = postgresCopy(info, maxRows = 100, maxBytes = 4096)
        try {
            db.transaction {
                query("DROP TABLE IF EXISTS $rollback")
                query("CREATE TABLE $rollback (id integer PRIMARY KEY, note text)")
            }
            val columns = listOf("id", "note")
            assertFailsWith<ConstraintViolation> {
                copy.copyIn(rollback, columns, flowOf(listOf("1", "one"), listOf("1", "duplicate")))
            }
            assertEquals(0, count(db, rollback))
            assertEquals(1, copy.copyIn(rollback, columns, flowOf(listOf("1", "one"))))
            assertEquals(1, count(db, rollback))
            db.transaction { query("DELETE FROM $rollback") }
            val entered = CompletableDeferred<Unit>()
            val job = launch {
                copy.copyIn(
                    rollback,
                    columns,
                    flow {
                        emit(listOf("1", "one"))
                        entered.complete(Unit)
                        awaitCancellation()
                    },
                )
            }
            try {
                withTimeout(3_000) { entered.await() }
            } finally {
                job.cancelAndJoin()
            }
            assertTrue(job.isCancelled)
            assertEquals(0, count(db, rollback))
            assertEquals(
                2,
                copy.copyIn(rollback, columns, flowOf(listOf("1", "one"), listOf("2", "two"))),
            )
            assertEquals(2, count(db, rollback))
        } finally {
            copy.close()
            db.close()
        }
    }

    @Test
    fun copyIdentifiersAreQuotedAndInvalidNamesRejectedBeforeBorrowing(): Unit = runBlocking {
        val db = postgres(info, capacity = 1)
        val copy = postgresCopy(info)
        try {
            db.transaction {
                query("DROP TABLE IF EXISTS kotandem.\"copy \"\"odd\"\";\"")
                query("CREATE TABLE kotandem.\"copy \"\"odd\"\";\" (\"value;1\" integer)")
            }
            val table = "kotandem.copy \"odd\";"
            val column = "value;1"
            assertEquals(1, copy.copyIn(table, listOf(column), flowOf(listOf("7"))))
            assertEquals(
                "7",
                db.transaction { query("SELECT \"value;1\" FROM kotandem.\"copy \"\"odd\"\";\"").single().single() },
            )
            val exported = mutableListOf<List<String?>>()
            assertEquals(1, copy.copyOut(table, listOf(column)) { exported.add(it) })
            assertEquals(listOf<List<String?>>(listOf("7")), exported)
            assertFailsWith<IllegalArgumentException> { copy.copyIn("a.b.c", listOf("id"), emptyFlow()) }
            assertFailsWith<IllegalArgumentException> {
                copy.copyIn(roundTrip, listOf("id", "id"), emptyFlow())
            }
            assertFailsWith<IllegalArgumentException> {
                copy.copyIn("bad\u0000name", listOf("id"), emptyFlow())
            }
        } finally {
            copy.close()
            db.close()
        }
    }

    @Test
    fun largeCopyFlowsExerciseNonBlockingBufferPaths(): Unit = runBlocking {
        val bulk = "kotandem.copy_bulk"
        val db = postgres(info, capacity = 1)
        val copy = postgresCopy(info, maxRows = 10_000, maxBytes = 16L * 1024 * 1024)
        try {
            db.transaction {
                query("DROP TABLE IF EXISTS $bulk")
                query("CREATE TABLE $bulk (id integer PRIMARY KEY, payload text)")
            }
            val totalRows = 3000
            val inserted = copy.copyIn(bulk, listOf("id", "payload"), flow {
                for (row in 1..totalRows) {
                    emit(listOf(row.toString(), "$row:" + "x".repeat(1024)))
                }
            })
            assertEquals(totalRows.toLong(), inserted)
            var exported = 0L
            var characters = 0L
            val readRows = copy.copyOut(bulk, listOf("id", "payload")) { row ->
                exported++
                characters += checkNotNull(row[0]).length + checkNotNull(row[1]).length
            }
            assertEquals(totalRows.toLong(), readRows)
            assertEquals(totalRows.toLong(), exported)
            assertTrue(characters > 1024L * totalRows)
            assertEquals(totalRows, count(db, bulk))
        } finally {
            copy.close()
            db.close()
        }
    }

    private suspend fun storedRows(database: Database): List<List<String?>> = database.transaction {
        fetch("SELECT id::text AS id, label, note FROM $roundTrip ORDER BY id").many {
            listOf(text("id"), textOrNull("label"), textOrNull("note"))
        }
    }

    private suspend fun count(database: Database, table: String): Int {
        val value = database.transaction { query("SELECT count(*) FROM $table").single().single() }
        return checkNotNull(value).toInt()
    }
}
