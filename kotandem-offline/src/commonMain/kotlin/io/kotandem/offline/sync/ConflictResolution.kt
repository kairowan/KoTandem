package io.kotandem.offline.sync

import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.queue.ConflictResolution
import io.kotandem.offline.queue.MutationResult
import io.kotandem.offline.queue.MutationState
import io.kotandem.offline.queue.OfflineMutation
import io.kotandem.offline.queue.OfflineWriteQueue
import kotlinx.coroutines.CancellationException

/** 离线写队列发生乐观锁冲突时的自动解决策略。 */
enum class ConflictPolicy {
    /** 直接采用服务端最新状态，丢弃冲突的本地写入。 */
    SERVER_WINS,

    /** 以服务端最新版本号覆盖重提本地修改。 */
    CLIENT_WINS,

    /** 执行字段级三路合并（共同祖先 + 本地修改 + 服务端最新），无字段冲突则自动重提，否则转人工裁决。 */
    THREE_WAY_MERGE,

    /** 不自动合并，立即产出冲突详情交由上层业务或 UI 决定。 */
    MANUAL,
}

/** 服务端返回的带版本号权威快照，用于冲突比对与安全重提。 */
data class VersionedSnapshot<T>(
    val value: T,
    val version: Long,
)

/** 一次自动冲突处理后的结构化结果。 */
sealed interface AutoConflictOutcome<out T> {
    /**
     * Project Name: KoTandem
     * Class Name: AutoResolved
     * Description: 冲突已按策略自动收敛，本地缓存与写队列均已更新至最终状态。
     */
    data class AutoResolved<T>(
        val resolvedValue: T,
        val serverVersion: Long,
    ) : AutoConflictOutcome<T>

    /**
     * Project Name: KoTandem
     * Class Name: NeedsManualResolution
     * Description: 存在无法自动收敛的字段级冲突，携带精确三路差异供用户界面决策。
     */
    data class NeedsManualResolution<T>(
        val mutation: OfflineMutation,
        val serverValue: T,
        val serverVersion: Long,
        val conflicts: List<FieldConflict<Any?>>,
    ) : AutoConflictOutcome<T>

    /**
     * Project Name: KoTandem
     * Class Name: Deferred
     * Description: 拉取服务端状态或重提期间遇到暂时性故障，保留冲突记录等待后续重试。
     */
    data class Deferred(
        val mutation: OfflineMutation,
        val reason: Throwable,
    ) : AutoConflictOutcome<Nothing>
}

/**
 * 将 [OfflineWriteQueue]、[OfflineRepository] 与 [threeWayMerge] 串联成自动冲突闭环的执行器。
 *
 * 针对队列中处于 `CONFLICT` 状态的记录：按 [ConflictPolicy] 决定采用服务端、强制覆盖、字段级三路合并自动重提，
 * 或产出精确 [FieldConflict] 清单；自动解决成功时立即写穿缓存并清理冲突条目，避免丢失用户在不同字段上的离线编辑。
 */
class AutoConflictResolver(
    private val queue: OfflineWriteQueue,
) {
    /**
     * 尝试按 [policy] 解决 [account] 下指定 [mutationId] 的冲突记录。
     *
     * @param fetchServer 拉取服务端当前权威快照与最新版本号。
     * @param loadBase 读取离线修改前的共同祖先基线值（`THREE_WAY_MERGE` 时使用）。
     * @param decodeLocal 从队列载荷还原本地待提交值。
     * @param merge 字段级三路合并函数，仅在 `THREE_WAY_MERGE` 且 [loadBase] 非空时调用。
     * @param encodePayload 将合并后的值编码为新的提交载荷。
     * @param submitMerged 以新的幂等键和服务端最新版本号向服务端重新提交合并值。
     */
    suspend fun <T> resolve(
        account: String,
        mutationId: String,
        cacheKey: String,
        repository: OfflineRepository<T>,
        policy: ConflictPolicy,
        fetchServer: suspend () -> VersionedSnapshot<T>,
        loadBase: suspend (OfflineMutation) -> T?,
        decodeLocal: (String) -> T,
        merge: ThreeWayMergeScope.(base: T, local: T, server: T) -> T,
        encodePayload: (T) -> String,
        submitMerged: suspend (merged: T, expectedVersion: Long, idempotencyKey: String) -> VersionedSnapshot<T>,
        newIdempotencyKey: (OfflineMutation, Long) -> String = { mutation, version -> "${mutation.idempotencyKey}-m$version" },
        classifyFailure: (Throwable) -> MutationResult = ::classifyMutationFailure,
    ): AutoConflictOutcome<T> {
        val mutation = queue.all(account).firstOrNull { it.id == mutationId }
            ?: throw IllegalArgumentException("Offline mutation not found: $mutationId")
        require(mutation.state == MutationState.CONFLICT) { "Mutation is not in CONFLICT state" }

        val serverSnapshot = try {
            fetchServer()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            return AutoConflictOutcome.Deferred(mutation, error)
        }

        val localValue = decodeLocal(mutation.payload)
        return when (policy) {
            ConflictPolicy.SERVER_WINS -> {
                repository.writeThrough(account, cacheKey, serverSnapshot.value)
                queue.resolveConflict(account, mutationId, ConflictResolution.KEEP_SERVER)
                AutoConflictOutcome.AutoResolved(serverSnapshot.value, serverSnapshot.version)
            }
            ConflictPolicy.MANUAL -> {
                val base = loadBase(mutation)
                val conflicts = if (base != null) {
                    threeWayMerge(base, localValue, serverSnapshot.value, merge).conflicts
                } else {
                    emptyList()
                }
                AutoConflictOutcome.NeedsManualResolution(
                    mutation = mutation,
                    serverValue = serverSnapshot.value,
                    serverVersion = serverSnapshot.version,
                    conflicts = conflicts,
                )
            }
            ConflictPolicy.CLIENT_WINS -> submitAndFinalize(
                account = account,
                mutation = mutation,
                cacheKey = cacheKey,
                repository = repository,
                candidate = localValue,
                serverSnapshot = serverSnapshot,
                encodePayload = encodePayload,
                submitMerged = submitMerged,
                newIdempotencyKey = newIdempotencyKey,
                classifyFailure = classifyFailure,
            )
            ConflictPolicy.THREE_WAY_MERGE -> {
                val base = loadBase(mutation)
                    ?: return AutoConflictOutcome.NeedsManualResolution(
                        mutation = mutation,
                        serverValue = serverSnapshot.value,
                        serverVersion = serverSnapshot.version,
                        conflicts = emptyList(),
                    )
                val outcome = threeWayMerge(base, localValue, serverSnapshot.value, merge)
                if (outcome.hasConflicts) {
                    AutoConflictOutcome.NeedsManualResolution(
                        mutation = mutation,
                        serverValue = serverSnapshot.value,
                        serverVersion = serverSnapshot.version,
                        conflicts = outcome.conflicts,
                    )
                } else {
                    submitAndFinalize(
                        account = account,
                        mutation = mutation,
                        cacheKey = cacheKey,
                        repository = repository,
                        candidate = outcome.merged,
                        serverSnapshot = serverSnapshot,
                        encodePayload = encodePayload,
                        submitMerged = submitMerged,
                        newIdempotencyKey = newIdempotencyKey,
                        classifyFailure = classifyFailure,
                    )
                }
            }
        }
    }

    private suspend fun <T> submitAndFinalize(
        account: String,
        mutation: OfflineMutation,
        cacheKey: String,
        repository: OfflineRepository<T>,
        candidate: T,
        serverSnapshot: VersionedSnapshot<T>,
        encodePayload: (T) -> String,
        submitMerged: suspend (merged: T, expectedVersion: Long, idempotencyKey: String) -> VersionedSnapshot<T>,
        newIdempotencyKey: (OfflineMutation, Long) -> String,
        classifyFailure: (Throwable) -> MutationResult,
    ): AutoConflictOutcome<T> {
        val nextKey = newIdempotencyKey(mutation, serverSnapshot.version)
        return try {
            val saved = submitMerged(candidate, serverSnapshot.version, nextKey)
            repository.writeThrough(account, cacheKey, saved.value)
            queue.resolveConflict(account, mutation.id, ConflictResolution.DISCARD)
            AutoConflictOutcome.AutoResolved(saved.value, saved.version)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            if (classifyFailure(error) == MutationResult.Retryable) {
                // 更新队列为带合并载荷的待重提记录，下次联网即可重放完成。
                queue.resolveConflict(
                    account = account,
                    id = mutation.id,
                    resolution = ConflictResolution.REAPPLY,
                    payload = encodePayload(candidate),
                )
            }
            AutoConflictOutcome.Deferred(mutation, error)
        }
    }
}
