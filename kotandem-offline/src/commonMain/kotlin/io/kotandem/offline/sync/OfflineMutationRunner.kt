package io.kotandem.offline.sync

import io.kotandem.contract.error.BusinessFailure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.queue.MutationResult
import io.kotandem.offline.queue.OfflineMutation
import io.kotandem.offline.queue.OfflineWriteQueue
import kotlinx.coroutines.CancellationException

/** 一次离线写队列重放的结果统计。 */
data class OfflineMutationReport(
    val applied: Int = 0,
    val retrying: Int = 0,
    val conflicts: Int = 0,
    val rejected: Int = 0,
)

/** 一次乐观提交执行后的最终状态：立即成功、已入队待重放、或已被服务端拒绝并自动回滚本地缓存。 */
sealed interface OptimisticSubmitOutcome<out T> {
    /**
     * Project Name: KoTandem
     * Class Name: Applied
     * Description: 服务端已确认本次写入，本地缓存已写入服务端权威返回值并提交乐观句柄。
     */
    data class Applied<T>(val value: T) : OptimisticSubmitOutcome<T>

    /**
     * Project Name: KoTandem
     * Class Name: Queued
     * Description: 网络不可达或服务暂时不可用；乐观值保留在本地缓存中，写意图已持久化进离线队列待后续重放。
     */
    data class Queued(val mutation: OfflineMutation) : OptimisticSubmitOutcome<Nothing>

    /**
     * Project Name: KoTandem
     * Class Name: Rejected
     * Description: 服务端明确拒绝（校验失败、业务错误或版本冲突），已自动回滚本次乐观缓存写入。
     */
    data class Rejected(val reason: Throwable) : OptimisticSubmitOutcome<Nothing>
}

/**
 * 组合 [OfflineRepository] 乐观更新与 [OfflineWriteQueue] 幂等重放的执行器：
 * 写操作先以 0ms 乐观更新本地缓存，网络成功则写穿权威值，弱网/暂时不可用则持久化入队等待联网重放，
 * 遇到业务错误或参数校验拒绝则自动回滚乐观缓存，避免移动端手写复杂状态机。
 */
class OfflineMutationRunner(
    private val queue: OfflineWriteQueue,
) {
    /**
     * 先在 [repository] 立即写入 [optimisticValue]（或按 `null` 乐观删除），再尝试用 [idempotencyKey] 提交到服务端。
     * - 成功：提交乐观句柄并写穿权威值，返回 [OptimisticSubmitOutcome.Applied]；
     * - 临时网络/服务故障（[classifyFailure] 判定为 `Retryable`）：保留乐观展示并将写意图入队，返回 [OptimisticSubmitOutcome.Queued]；
     * - 校验/业务/冲突拒绝：回滚乐观句柄并返回 [OptimisticSubmitOutcome.Rejected]；
     * - 协程取消：回滚乐观句柄并原样传播 [CancellationException]。
     */
    suspend fun <T> executeOptimistic(
        account: String,
        key: String,
        repository: OfflineRepository<T>,
        optimisticValue: T?,
        operation: String,
        payload: String,
        idempotencyKey: String,
        expectedVersion: Long? = null,
        classifyFailure: (Throwable) -> MutationResult = ::classifyMutationFailure,
        submit: suspend (idempotencyKey: String) -> T,
    ): OptimisticSubmitOutcome<T> {
        val handle = repository.optimisticUpdate(account, key) { optimisticValue }
        return try {
            val authoritative = submit(idempotencyKey)
            handle.commit()
            repository.writeThrough(account, key, authoritative)
            OptimisticSubmitOutcome.Applied(authoritative)
        } catch (cancel: CancellationException) {
            handle.rollback()
            throw cancel
        } catch (error: Throwable) {
            when (classifyFailure(error)) {
                MutationResult.Retryable -> {
                    val mutation = queue.enqueue(account, operation, payload, idempotencyKey, expectedVersion)
                    OptimisticSubmitOutcome.Queued(mutation)
                }
                MutationResult.Conflict, MutationResult.Rejected -> {
                    handle.rollback()
                    OptimisticSubmitOutcome.Rejected(error)
                }
                MutationResult.Applied -> {
                    handle.commit()
                    OptimisticSubmitOutcome.Rejected(error)
                }
            }
        }
    }

    /** 按入队顺序重放 [account] 下待提交的离线写队列并返回本次重放统计。 */
    suspend fun replay(
        account: String,
        ordered: Boolean = true,
        submit: suspend (OfflineMutation) -> MutationResult,
    ): OfflineMutationReport {
        var applied = 0
        var retrying = 0
        var conflicts = 0
        var rejected = 0
        val runner: suspend (OfflineMutation) -> MutationResult = { mutation ->
            val outcome = submit(mutation)
            when (outcome) {
                MutationResult.Applied -> applied++
                MutationResult.Retryable -> retrying++
                MutationResult.Conflict -> conflicts++
                MutationResult.Rejected -> rejected++
            }
            outcome
        }
        if (ordered) queue.flushInOrder(account, runner) else queue.flush(account, runner)
        return OfflineMutationReport(
            applied = applied,
            retrying = retrying,
            conflicts = conflicts,
            rejected = rejected,
        )
    }

    /** 便捷重放：直接执行网络提交回调 [send]，自动将常见 KoTandem 异常分类为重试、冲突或拒绝。 */
    suspend fun replayWith(
        account: String,
        ordered: Boolean = true,
        classifyFailure: (Throwable) -> MutationResult = ::classifyMutationFailure,
        send: suspend (OfflineMutation) -> Unit,
    ): OfflineMutationReport = replay(account, ordered) { mutation ->
        try {
            send(mutation)
            MutationResult.Applied
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            classifyFailure(error)
        }
    }
}

/** 按 KoTandem 稳定错误语义把异常分类为可重试、冲突或永久拒绝；协程取消原样向上抛出。 */
fun classifyMutationFailure(error: Throwable): MutationResult = when (error) {
    is CancellationException -> throw error
    is BusinessFailure -> MutationResult.Rejected
    is RpcFailure -> when (error.error) {
        RpcError.CONFLICT -> MutationResult.Conflict
        RpcError.UNAVAILABLE,
        RpcError.OVERLOADED,
        RpcError.RATE_LIMITED,
        RpcError.DEADLINE_EXCEEDED,
        RpcError.OUTCOME_UNKNOWN,
        RpcError.INTERNAL,
        RpcError.UNKNOWN -> MutationResult.Retryable
        RpcError.INVALID_REQUEST,
        RpcError.UNAUTHENTICATED,
        RpcError.FORBIDDEN,
        RpcError.NOT_FOUND,
        RpcError.TOO_LARGE,
        RpcError.UNSUPPORTED_MEDIA -> MutationResult.Rejected
    }
    else -> MutationResult.Retryable
}
