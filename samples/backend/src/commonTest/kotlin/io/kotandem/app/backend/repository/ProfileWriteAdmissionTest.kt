package io.kotandem.app.backend.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * Project Name: KoTandem
 * Class Name: ProfileWriteAdmissionTest
 * Description: 验证同一用户写入限流不会阻塞其他用户，取消和异常都能归还名额。
 */
class ProfileWriteAdmissionTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onlySameSubjectQueuesAndWaitersCanLeave() = runTest {
        val admission = ProfileWriteAdmission()
        val release = CompletableDeferred<Unit>()
        val writers = List(3) { async { admission.execute("hot") { release.await() } } }
        runCurrent()
        val queued = async { admission.execute("hot") { 1 } }
        runCurrent()
        assertFalse(queued.isCompleted)
        assertEquals(2, admission.execute("cold") { 2 })
        queued.cancelAndJoin()
        val next = async { admission.execute("hot") { 3 } }
        runCurrent()
        assertFalse(next.isCompleted)
        writers.first().cancelAndJoin()
        assertEquals(3, next.await())
        assertFailsWith<IllegalStateException> { admission.execute("hot") { error("failed") } }
        assertEquals(4, admission.execute("hot") { 4 })
        release.complete(Unit)
        writers.drop(1).forEach { it.await() }
    }
}
