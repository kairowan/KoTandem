package io.kotandem.test.database

import io.kotandem.data.dialect.SqliteDialect
import io.kotandem.data.error.ConstraintKind
import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.transaction.Propagation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: TestDatabaseHelpersTest
 * Description: 验证内存仓储替身的约束、版本锁与回滚快照，以及临时记录数据库的事务传播与提交后回调。
 */
class TestDatabaseHelpersTest {
    /**
     * Project Name: KoTandem
     * Class Name: SampleRecord
     * Description: 用于验证内存仓储替身主键、唯一邮箱、乐观锁版本与逻辑删除的最小测试实体。
     */
    private data class SampleRecord(
        val id: String,
        val email: String,
        val name: String,
        val version: Long = 1L,
        val deleted: Boolean = false,
    )

    @Test
    fun inMemoryEntityStoreEnforcesUniqueKeysOptimisticLockingAndRollback() = runTest {
        val store = InMemoryEntityStore<String, SampleRecord>(
            idOf = { it.id },
            versionOf = { it.version },
            deletedOf = { it.deleted },
            uniqueKeys = listOf { it.email },
        )
        store.seed(SampleRecord("1", "ada@example.com", "Ada"))
        val duplicate = assertFailsWith<ConstraintViolation> {
            store.insert(SampleRecord("2", "ada@example.com", "Clone"))
        }
        assertEquals(ConstraintKind.UNIQUE, duplicate.kind)

        assertNull(store.updateById("1", expectedVersion = 99L) { it.copy(name = "Wrong") })
        val updated = store.updateById("1", expectedVersion = 1L) { it.copy(name = "Ada L.", version = 2L) }
        assertEquals("Ada L.", updated?.name)
        assertEquals(listOf("Ada L."), store.findByIds(listOf("1", "1", "missing")).map { it.name })

        assertFailsWith<IllegalStateException> {
            store.transaction {
                store.insert(SampleRecord("2", "grace@example.com", "Grace"))
                throw IllegalStateException("abort")
            }
        }
        assertNull(store.findById("2"))
        assertEquals(1, store.findAll().size)

        store.upsert(SampleRecord("1", "ada@example.com", "Ada L.", version = 3L, deleted = true))
        assertNull(store.findById("1"))
    }

    @Test
    fun recordingDatabaseTracksPropagationSavepointsAndAfterCommit() = runTest {
        val afterCommitLog = mutableListOf<String>()
        withRecordingDatabase(
            dialect = SqliteDialect,
            responder = { _, _ -> SqlResult(listOf("id"), listOf(listOf("1"))) },
        ) { db ->
            db.transaction {
                query("SELECT id FROM items WHERE id = ?", "1")
                afterCommit { afterCommitLog.add("outer") }
                runCatching {
                    db.transaction(Propagation.NESTED) {
                        query("INSERT INTO items VALUES (?)", "2")
                        afterCommit { afterCommitLog.add("discarded-nested") }
                        throw IllegalArgumentException("rollback nested")
                    }
                }
                db.transaction(Propagation.NESTED) {
                    afterCommit { afterCommitLog.add("committed-nested") }
                }
            }
            assertEquals(1, db.committedCount)
            assertEquals(0, db.rolledBackCount)
            assertEquals(2, db.statements.size)
            assertEquals(listOf("outer", "committed-nested"), afterCommitLog)
            assertEquals(
                listOf(
                    RecordedTransactionEvent.BEGIN,
                    RecordedTransactionEvent.SAVEPOINT,
                    RecordedTransactionEvent.ROLLBACK_TO_SAVEPOINT,
                    RecordedTransactionEvent.SAVEPOINT,
                    RecordedTransactionEvent.RELEASE_SAVEPOINT,
                    RecordedTransactionEvent.COMMIT,
                ),
                db.events,
            )

            assertFailsWith<IllegalStateException> {
                db.transaction {
                    afterCommit { afterCommitLog.add("never") }
                    throw IllegalStateException("fail")
                }
            }
            assertEquals(1, db.rolledBackCount)
            assertEquals(listOf("outer", "committed-nested"), afterCommitLog)
        }
    }
}
