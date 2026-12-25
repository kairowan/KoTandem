package io.kotandem.data.transaction

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: CommitEffectsTest
 * Description: 验证 afterCommitValue 与 afterCommitAll 仅在物理事务提交后触发，回滚时严格丢弃副作用。
 */
class CommitEffectsTest {
    /**
     * Project Name: KoTandem
     * Class Name: RecordingCommitSession
     * Description: 最小内存事务会话桩，记录提交/回滚后的回调行为。
     */
    private class RecordingCommitSession : SqlSession {
        private val hooks = mutableListOf<suspend () -> Unit>()

        override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> = emptyList()

        override suspend fun afterCommit(action: suspend () -> Unit) {
            hooks.add(action)
        }

        suspend fun commit() {
            val snapshot = hooks.toList()
            hooks.clear()
            for (hook in snapshot) hook()
        }

        fun rollback() {
            hooks.clear()
        }
    }

    @Test
    fun runsAfterCommitValueOnlyWhenTransactionCommits() = runTest {
        val published = mutableListOf<String>()

        val committed = RecordingCommitSession()
        val returned = committed.afterCommitValue("order-1") { value -> published.add("pub:$value") }
        committed.afterCommitAll({ published.add("evict:order-1") }, { published.add("audit:order-1") })
        assertEquals("order-1", returned)
        assertTrue(published.isEmpty())
        committed.commit()
        assertEquals(listOf("pub:order-1", "evict:order-1", "audit:order-1"), published)

        published.clear()
        val rolledBack = RecordingCommitSession()
        assertFailsWith<IllegalStateException> {
            try {
                rolledBack.afterCommitValue("order-2") { published.add("pub:$it") }
                error("sql failure")
            } catch (error: Throwable) {
                rolledBack.rollback()
                throw error
            }
        }
        assertTrue(published.isEmpty())
    }
}
