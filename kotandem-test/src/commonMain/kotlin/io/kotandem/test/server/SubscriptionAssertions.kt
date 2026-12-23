package io.kotandem.test.server

import io.kotandem.client.transport.KoTandemClient
import io.kotandem.contract.codec.Procedure
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout

/** 在有限时间内比较消息前缀，异常不输出载荷。成功和失败都取消上游。 */
suspend fun <T> Flow<T>.assertStreamPrefix(expected: List<T>, timeoutMillis: Long = 10_000) {
    require(expected.isNotEmpty() && timeoutMillis > 0)
    val actual = withTimeout(timeoutMillis) { take(expected.size).toList() }
    if (actual.size != expected.size) throw AssertionError("Stream ended at index ${actual.size}")
    for (index in expected.indices) {
        if (actual[index] != expected[index]) throw AssertionError("Unexpected delivery at index $index")
    }
}

/** 断言单订阅 WebSocket 的版本、快照标记和内容，可显式测试断点续传。 */
suspend fun <I, O> KoTandemClient.assertWebSocket(
    method: Procedure<I, O>,
    request: I,
    expected: List<Change<O>>,
    after: Long? = null,
    timeoutMillis: Long = 10_000,
) = observeChanges(method, request, after).assertStreamPrefix(expected, timeoutMillis)

/** 断言 SSE 数据事件序列，不对心跳计数。 */
suspend fun <I, O> KoTandemClient.assertSse(
    method: Procedure<I, O>,
    request: I,
    expected: List<O>,
    timeoutMillis: Long = 10_000,
) = observeEvents(method, request).assertStreamPrefix(expected, timeoutMillis)
