package io.kotandem.sync.delivery

import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlin.random.Random

/**
 * 为每个收集者维护已交付的游标。只重试上游传输故障，取消及下游异常原样传播。
 * 同一连接按顺序交付，重连时去除重复增量。服务端标记的新快照可以重置游标。
 */
fun <T> resumeChanges(
    recoverable: (Throwable) -> Boolean,
    connect: (Long?) -> Flow<Change<T>>,
): Flow<T> = resumeWithHeartbeat(recoverable) { after, _ -> connect(after) }

/**
 * 空闲订阅在确认有效心跳后恢复重试额度，保留上次交付的游标。
 * 传输层只在当前收集协程内调用回调，握手成功本身不代表订阅可用。
 */
fun <T> resumeWithHeartbeat(
    recoverable: (Throwable) -> Boolean,
    connect: (after: Long?, heartbeatConfirmed: () -> Unit) -> Flow<Change<T>>,
): Flow<T> = resumeWithHeartbeat(recoverable, {}, connect)

/** 仅在确认还有重试额度时、退避开始前通知 [onRetry]，取消和下游异常不会触发通知。 */
fun <T> resumeWithHeartbeat(
    recoverable: (Throwable) -> Boolean,
    onRetry: () -> Unit,
    connect: (after: Long?, heartbeatConfirmed: () -> Unit) -> Flow<Change<T>>,
): Flow<T> = resumeVersionedChanges(null, recoverable, onRetry, connect).map { it.value }

/**
 * 从已持久化的 [initialCursor] 继续订阅，保留版本和快照标记。每次收集独立恢复，
 * 只有下游成功处理后才推进重连位置。无游标时第一条必须是快照。
 */
fun <T> resumeVersionedChanges(
    initialCursor: Long?,
    recoverable: (Throwable) -> Boolean,
    onRetry: () -> Unit = {},
    connect: (after: Long?, heartbeatConfirmed: () -> Unit) -> Flow<Change<T>>,
): Flow<Change<T>> = flow {
    require(initialCursor == null || initialCursor >= 0) { "Invalid initial cursor" }
    var cursor = initialCursor
    var failures = 0
    flow {
        connect(cursor) { failures = 0 }.collect { change ->
            val previous = cursor
            check(change.revision >= 0) { "Negative revision" }
            if (!change.snapshot) {
                checkNotNull(previous) { "Snapshot required" }
                if (change.revision <= previous) return@collect
                check(change.revision == previous + 1) { "Missing revision" }
            }
            emit(change)
            cursor = change.revision
            failures = 0
        }
    }.retryWhen { cause, _ ->
        if (cause is CancellationException || !recoverable(cause) || failures >= 5) return@retryWhen false
        onRetry()
        val ceiling = 250L shl failures++
        delay(Random.nextLong(ceiling * 3 / 4, ceiling + 1))
        true
    }.collect { emit(it) }
}
