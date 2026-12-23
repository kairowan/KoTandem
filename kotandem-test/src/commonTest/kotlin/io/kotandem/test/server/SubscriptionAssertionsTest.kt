package io.kotandem.test.server

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: SubscriptionAssertionsTest
 * Description: 验证收够数据时取消订阅，短流和错误内容都导致断言失败且不泄露值。
 */
class SubscriptionAssertionsTest {
    @Test
    fun checksDeliveryAndCancels() = runTest {
        var closed = false
        flow {
            try {
                emit(1)
                awaitCancellation()
            } finally {
                closed = true
            }
        }.assertStreamPrefix(listOf(1))
        assertTrue(closed)
        assertFailsWith<AssertionError> { flowOf(1).assertStreamPrefix(listOf(1, 2)) }
        val error = assertFailsWith<AssertionError> { flowOf("private").assertStreamPrefix(listOf("other")) }
        assertFalse(error.toString().contains("private"))
    }
}
