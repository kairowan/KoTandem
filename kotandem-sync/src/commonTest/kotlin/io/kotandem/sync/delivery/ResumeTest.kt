package io.kotandem.sync.delivery

import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: ResumeTest
 * Description: 验证独立游标、重连续传、去重、快照重置和重试边界。
 */
class ResumeTest {
    @Test
    fun reconnectsFromLastDeliveryAndEachCollectorStartsFresh() = runTest {
        val cursors = mutableListOf<Long?>()
        val values = resumeChanges({ it is IllegalArgumentException }) { after ->
            cursors.add(after)
            flow {
                if (after == null) {
                    emit(Change(4, "first", snapshot = true))
                    throw IllegalArgumentException()
                }
                emit(Change(4, "duplicate"))
                emit(Change(5, "next"))
                emit(Change(0, "reset", snapshot = true))
                emit(Change(1, "last"))
            }
        }
        repeat(2) { assertEquals(listOf("first", "next", "reset", "last"), values.toList()) }
        assertEquals(listOf(null, 4L, null, 4L), cursors)
    }

    @Test
    fun persistedCursorRetainsRevisionsAcrossReconnectionAndReset() = runTest {
        val positions = mutableListOf<Long?>()
        val changes = resumeVersionedChanges<String>(7, { true }) { after, _ ->
            positions += after
            flow {
                if (after == 7L) {
                    emit(Change(7, "duplicate"))
                    emit(Change(8, "next"))
                    throw IllegalStateException()
                }
                emit(Change(1, "reset", true))
            }
        }
        assertEquals(listOf(Change(8, "next"), Change(1, "reset", true)), changes.toList())
        assertEquals(listOf<Long?>(7, 8), positions)
        assertFailsWith<IllegalArgumentException> {
            resumeVersionedChanges<String>(-1, { false }) { _, _ -> error("unexpected connection") }.collect()
        }
    }

    @Test
    fun heartbeatsRestoreRetryBudgetWithoutMovingCursor() = runTest {
        var connections = 0
        val values = resumeWithHeartbeat<String>({ it is IllegalArgumentException }) { after, confirmed ->
            flow {
                connections++
                if (connections == 1) {
                    assertEquals(null, after)
                    emit(Change(7, "initial", true))
                } else {
                    assertEquals(7L, after)
                    if (connections == 8) {
                        emit(Change(8, "next"))
                        return@flow
                    }
                    confirmed()
                }
                throw IllegalArgumentException()
            }
        }
        assertEquals(listOf("initial", "next"), values.toList())
        assertEquals(8, connections)
    }

    @Test
    fun rejectsGapsAndMissingSnapshots() = runTest {
        for (events in listOf(listOf(Change(1, "one")), listOf(Change(1, "one", true), Change(3, "three")))) {
            assertFailsWith<IllegalStateException> {
                resumeChanges({ false }) { flowOf(*events.toTypedArray()) }.collect()
            }
        }
    }

    @Test
    fun limitsConsecutiveFailuresAndNeverRetriesCollectorFailures() = runTest {
        var attempts = 0
        assertFailsWith<IllegalArgumentException> {
            resumeChanges<String>({ true }) {
                attempts++
                throw IllegalArgumentException()
            }.collect()
        }
        assertEquals(6, attempts)
        attempts = 0
        assertFailsWith<CancellationException> {
            resumeChanges<String>({ true }) {
                attempts++
                throw CancellationException("stop")
            }.collect()
        }
        assertEquals(1, attempts)
        attempts = 0
        assertFailsWith<IllegalArgumentException> {
            resumeChanges({ true }) {
                attempts++
                flowOf(Change(0, "initial", true))
            }.collect { throw IllegalArgumentException() }
        }
        assertEquals(1, attempts)
    }
}
