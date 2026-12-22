package io.kotandem.sync.delivery

import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
): Flow<T> = flow {
    var cursor: Long? = null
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
            emit(change.value)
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
