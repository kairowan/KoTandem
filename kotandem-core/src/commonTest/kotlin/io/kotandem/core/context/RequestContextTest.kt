package io.kotandem.core.context

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: RequestContextTest
 * Description: 验证请求上下文在协程中的传播、身份换绑及统一期限的缩短语义。
 */
class RequestContextTest {
    @Test
    fun contextPropagatesAcrossChildCoroutinesAndRestoresAfterScope() = runTest {
        val context = RequestContext("request-1", "trace-1", Principal("subject"), "v1.test.read")
        val child = withRequestContext(context) {
            async {
                val current = currentRequestContext()
                assertEquals("request-1", current.requestId)
                assertEquals("trace-1", current.traceId)
                assertEquals("subject", current.principal?.subject)
                assertEquals("v1.test.read", current.procedure)
                current
            }.await()
        }
        assertSame(context, child)
        assertNull(requestContextOrNull())
        assertFailsWith<IllegalStateException> { currentRequestContext() }
    }

    @Test
    fun timerCoversOnlyDescendantsWithTheSameDeadline() = runTest {
        val deadline = Deadline.after(50.milliseconds, testScheduler.timeSource)
        assertFalse(deadline.hasActiveTimer())
        val result = deadline.runTimedOrNull {
            assertTrue(deadline.hasActiveTimer())
            assertTrue(async { deadline.hasActiveTimer() }.await())
            assertFalse(this@runTest.async { deadline.hasActiveTimer() }.await())
            assertFalse(deadline.cappedBy(10.milliseconds).hasActiveTimer())
            withContext(NonCancellable) { assertFalse(deadline.hasActiveTimer()) }
            "ok"
        }
        assertEquals("ok", result)
        assertFalse(deadline.hasActiveTimer())
    }

    @Test
    fun identifiersAndProcedureAreValidatedBeforeUse() {
        assertFailsWith<IllegalArgumentException> {
            RequestContext("bad id", "trace", null, "v1.test.read")
        }
        assertFailsWith<IllegalArgumentException> {
            RequestContext("request", "trace", null, "v1.test.read\n")
        }
        assertTrue(RequestIds.isValid("request_1:2-3"))
        assertTrue(RequestIds.isValid("Z._:-0az".repeat(8)))
        assertFalse(RequestIds.isValid(""))
        assertFalse(RequestIds.isValid("a".repeat(65)))
        assertFalse(RequestIds.isValid("abc\n"))
        assertFalse(RequestIds.isValid("请求"))
        assertFalse(RequestIds.isValid("id/1"))
        val generated = List(64) { listOf(RequestIds.next(), RequestIds.nextTrace()) }.flatten()
        val uuid = Regex("[0-9a-f]{12}4[0-9a-f]{3}[89ab][0-9a-f]{15}")
        assertTrue(generated.all(uuid::matches))
        assertEquals(generated.size, generated.toSet().size)
    }

    @Test
    fun deadlineShortensButNeverExtendsAnOuterBudget() {
        val clock = TestTimeSource()
        val deadline = Deadline.after(200.milliseconds, clock)
        clock += 100.milliseconds
        assertEquals(100.milliseconds, deadline.remaining)
        val capped = deadline.cappedBy(50.milliseconds)
        assertEquals(50.milliseconds, capped.remaining)
        val longer = deadline.cappedBy(5.seconds)
        assertSame(deadline, longer)
        clock += 50.milliseconds
        assertTrue(capped.expired)
        assertEquals(0.milliseconds, capped.remaining)
    }

    @Test
    fun contextTimeoutCreatesANewDeadlineForStandaloneWork() = runTest {
        val plain = RequestContext("request", "trace", null, "v1.test.read")
        val bounded = plain.withTimeout(250.milliseconds)
        assertTrue(bounded.deadline != null && !bounded.deadline.expired)
        val nested = bounded.withTimeout(2.seconds)
        assertTrue(nested.deadline != null)
        assertEquals("request", nested.requestId)
        val actor = Principal("subject")
        assertSame(actor, nested.withPrincipal(actor).principal)
    }
}
