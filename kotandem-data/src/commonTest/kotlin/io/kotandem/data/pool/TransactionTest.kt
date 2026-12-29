package io.kotandem.data.pool

import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.Propagation
import io.kotandem.data.transaction.SavepointConnection
import io.kotandem.data.transaction.SqlConnection
import io.kotandem.data.error.ConnectionAcquireTimeout
import io.kotandem.data.error.AfterCommitFailed
import io.kotandem.data.error.TransactionTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: TransactionTest
 * Description: 验证事务传播、保存点作用域、连接耗尽与提交前超时检查。
 */
class TransactionTest {
    private val events = mutableListOf<String>()

    private fun open(failRollback: Boolean = false): SqlConnection = object : SavepointConnection {
        override fun begin() { events.add("begin") }
        override fun begin(isolation: Isolation) { events.add(isolation.name) }
        override fun savepoint(depth: Int) { events.add("save $depth") }
        override fun rollbackTo(depth: Int) {
            events.add("undo $depth")
            if (failRollback) error("undo failed")
        }
        override fun release(depth: Int) { events.add("release $depth") }
        override fun query(sql: String, parameters: List<String?>): List<List<String?>> {
            events.add(sql)
            return emptyList()
        }
        override fun commit() { events.add("commit") }
        override fun rollback() { events.add("rollback") }
        override fun close() { events.add("close") }
    }

    @Test
    fun nestedRollbackOnlyIsLocalAndOuterSessionIsRestored() = runTest {
        val db = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { open() }
        db.transaction(isolation = Isolation.SERIALIZABLE) {
            val outer = this
            assertFailsWith<IllegalStateException> {
                db.transaction(Propagation.NESTED) {
                    val nested = this
                    db.withSession { assertSame(nested, this) }
                    assertFailsWith<IllegalStateException> { outer.query("escaped") }
                    assertFailsWith<IllegalArgumentException> { db.transaction { throw IllegalArgumentException() } }
                }
            }
            db.transaction(isolation = Isolation.SERIALIZABLE) { assertSame(outer, this) }
            val stale = db.transaction(Propagation.NESTED) { this }
            assertFailsWith<IllegalStateException> { stale.query("expired") }
            query("outer")
        }
        db.close()
        assertEquals(listOf("SERIALIZABLE", "save 1", "undo 1", "release 1", "save 1", "release 1", "outer", "commit", "close"), events)
    }

    @Test
    fun failedSavepointRecoveryPoisonsParentAndPreservesOriginalError() = runTest {
        val db = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { open(failRollback = true) }
        assertFailsWith<IllegalStateException> {
            db.transaction {
                val failure = assertFailsWith<IllegalArgumentException> {
                    db.transaction(Propagation.NESTED) { throw IllegalArgumentException("failed write") }
                }
                assertEquals("undo failed", failure.suppressedExceptions.single().message)
            }
        }
        db.close()
        assertEquals(listOf("DEFAULT", "save 1", "undo 1", "rollback", "close"), events)
    }

    @Test
    fun independentFailureDoesNotPoisonOuterOrAllowEscapedAccess() = runTest {
        val db = ConnectionPool(2, StandardTestDispatcher(testScheduler)) { open() }
        db.transaction {
            val outer = this
            assertFailsWith<IllegalArgumentException> {
                db.transaction(Propagation.REQUIRES_NEW, Isolation.READ_COMMITTED) {
                    assertFailsWith<IllegalStateException> { outer.query("escaped") }
                    throw IllegalArgumentException()
                }
            }
            db.transaction { assertSame(outer, this) }
            query("restored")
        }
        db.close()
        assertEquals(listOf("DEFAULT", "READ_COMMITTED", "rollback", "restored", "commit", "close", "close"), events)
    }

    @Test
    fun cannotSilentlyChangeAnExistingTransactionOrShareItAcrossJobs() = runTest {
        val db = ConnectionPool(1, StandardTestDispatcher(testScheduler), 10) { open() }
        db.transaction(Propagation.NESTED) {
            assertFailsWith<IllegalArgumentException> { db.transaction(isolation = Isolation.SERIALIZABLE) { } }
            assertFailsWith<IllegalArgumentException> { db.transaction(Propagation.NESTED, timeoutMillis = 1) { } }
            assertFailsWith<ConnectionAcquireTimeout> { db.transaction(Propagation.REQUIRES_NEW) { } }
            kotlinx.coroutines.coroutineScope {
                launch {
                    assertFailsWith<IllegalStateException> { db.transaction(Propagation.NESTED) { } }
                    assertFailsWith<IllegalStateException> { db.transaction(Propagation.REQUIRES_NEW) { } }
                }
            }
        }
        db.close()
        assertEquals(listOf("DEFAULT", "commit", "close"), events)
    }

    @Test
    fun timeoutRollsBackSuspendedAndBlockingWorkBeforeCommit() = runTest {
        val clock = TestTimeSource()
        val db = ConnectionPool(
            1, StandardTestDispatcher(testScheduler), clock = clock, transactionTimeoutMillis = 40,
        ) { open() }
        assertFailsWith<IllegalArgumentException> { db.transaction(timeoutMillis = -1) { } }
        assertFailsWith<TransactionTimeout> { db.transaction { delay(50) } }
        assertFailsWith<TransactionTimeout> { db.transaction(timeoutMillis = 5) { clock += 5.milliseconds } }
        db.transaction(timeoutMillis = 100) {
            val outer = this
            delay(50)
            db.withSession { assertSame(outer, this) }
        }
        db.close()
        assertEquals(listOf("DEFAULT", "rollback", "DEFAULT", "rollback", "DEFAULT", "commit", "close"), events)
    }

    @Test
    fun firstCallbackCanComeFromASavepointAndOnlyRunsOnOuterCommit() = runTest {
        val db = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { open() }
        val calls = mutableListOf<String>()
        try {
            db.transaction {
                db.transaction(Propagation.NESTED) { afterCommit { calls.add("first") } }
                db.transaction(Propagation.NESTED) { afterCommit { calls.add("second") } }
                afterCommit { calls.add("last") }
                assertTrue(calls.isEmpty())
            }
            db.transaction { query("next") }
            assertEquals(listOf("first", "second", "last"), calls)
        } finally {
            db.close()
        }
    }

    @Test
    fun afterCommitCallbacksRunAfterCommitAndNestedRollbackDiscardsOwnCallbacks() = runTest {
        val db = ConnectionPool(2, StandardTestDispatcher(testScheduler)) { open() }
        val callbacks = mutableListOf<String>()
        db.transaction {
            afterCommit { callbacks.add("outer-first") }
            db.transaction(Propagation.NESTED) {
                afterCommit { callbacks.add("nested") }
                db.transaction(Propagation.NESTED) {
                    afterCommit { callbacks.add("deep-nested") }
                }
            }
            assertFailsWith<IllegalArgumentException> {
                db.transaction(Propagation.NESTED) {
                    afterCommit { callbacks.add("rolled-back-nested") }
                    throw IllegalArgumentException("abort nested")
                }
            }
            db.transaction(Propagation.REQUIRES_NEW) {
                afterCommit { callbacks.add("inner-commit") }
            }
            afterCommit { callbacks.add("outer-last") }
        }
        assertEquals(listOf("inner-commit", "outer-first", "nested", "deep-nested", "outer-last"), callbacks)
        assertTrue(events.lastIndexOf("commit") < events.size)
        db.close()
    }

    @Test
    fun afterCommitIsDiscardedOnRollbackAndFailureDoesNotRollBackCommittedWork() = runTest {
        val db = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { open() }
        try {
            var discarded = false
            assertFailsWith<IllegalArgumentException> {
                db.transaction {
                    afterCommit { discarded = true }
                    throw IllegalArgumentException("rollback")
                }
            }
            assertFalse(discarded)
            var second = false
            val failure = assertFailsWith<AfterCommitFailed> {
                db.transaction {
                    afterCommit { error("after commit") }
                    afterCommit { second = true }
                    42
                }
            }
            assertTrue(second)
            assertEquals("After-commit callback failed", failure.message)
            assertEquals(1, events.count { it == "commit" })
            assertEquals(1, events.count { it == "rollback" })
        } finally {
            db.close()
        }
    }

    @Test
    fun afterCommitRunsAfterContextReleaseAndCanOpenANewTransaction() = runTest {
        val db = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { open() }
        try {
            var nested = 0
            db.transaction {
                afterCommit {
                    nested = db.transaction {
                        query("SELECT after_commit")
                        7
                    }
                }
            }
            assertEquals(7, nested)
            assertTrue("SELECT after_commit" in events)
        } finally {
            db.close()
        }
    }
}
