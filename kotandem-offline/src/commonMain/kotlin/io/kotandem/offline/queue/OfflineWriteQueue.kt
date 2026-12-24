package io.kotandem.offline.queue

import io.kotandem.offline.store.LocalStore
import io.kotandem.offline.store.requireOfflineIdentifier
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/**
 * Project Name: KoTandem
 * Class Name: OfflineWriteQueue
 * Description: 按账户把离线写入意图持久化到 LocalStore，按入队顺序提交并保留失败或冲突记录等待显式处理。
 *
 * 每个账户使用独立命名空间与互斥锁，同一账户上的 enqueue、查询、flush 和显式处理串行执行，不同账户互不
 * 阻塞。所有可变记录在操作前落盘；实例重建后从同一 LocalStore 恢复原 ID、幂等键、attempts、状态与顺序。
 *
 * [flush] 在持有账户锁时调用提交回调，因此回调不得再调用本队列中同一账户的方法。提交前先持久化
 * `attempts + 1` 且状态为 PENDING：若回调抛取消或普通异常，mutation 原样保留为 PENDING 供下次重试。
 * 返回 Retryable 时状态为 RETRY，后续 flush 会再次提交；Conflict 进入 CONFLICT、Rejected 进入 REJECTED，
 * 二者不会再被自动提交，直到调用方显式选择冲突处理或调用 [retry]。Applied 的 mutation 会立即从存储删除。
 * 同一轮 flush 只处理开始时处于 PENDING/RETRY 的快照，每条最多提交一次。失败结果不会阻塞同一快照中的
 * 后续项，提交顺序仍与入队顺序一致。
 *
 * 这是至少一次提交队列：如果在服务端已处理但本地尚未持久化结果时被取消或崩溃，下一次 flush 会用原始
 * idempotencyKey 重发，因此服务端必须按该键去重。对同一账户的并发 flush 被锁串行化，不会同时提交同一条。
 */
class OfflineWriteQueue(
    private val store: LocalStore,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val idGenerator: () -> String = ::newMutationId,
    private val maxEntries: Int = 1024,
    private val maxPayloadBytes: Long = 8L * 1024 * 1024,
) {
    init {
        require(maxEntries > 0 && maxPayloadBytes > 0)
    }

    private fun checkCapacity(existing: List<OfflineMutation>, payload: String) {
        val used = existing.sumOf { it.payload.encodeToByteArray().size.toLong() }
        if (existing.size >= maxEntries || payload.encodeToByteArray().size > maxPayloadBytes - used) {
            throw QueueCapacityExceeded()
        }
    }

    private val lockGuard = Mutex()
    private val accountLocks = mutableMapOf<String, Mutex>()

    /**
     * 持久化一条新的离线写入，返回保存的记录。
     *
     * 同一账户、同一 operation 和同一 idempotencyKey 已有记录时直接返回原记录，不覆盖原 payload、幂等键
     * 或 attempts；因此重复调用 enqueue 不会产生重复任务。账户、operation 和幂等键不能为空白；payload
     * 可为任意文本并原样保存。新记录的 attempts 为 0、状态为 PENDING，sequence 在该账户内递增。
     */
    suspend fun enqueue(
        account: String,
        operation: String,
        payload: String,
        idempotencyKey: String,
        expectedVersion: Long? = null,
    ): OfflineMutation {
        requireOfflineIdentifier(account, "account")
        requireOfflineIdentifier(operation, "operation")
        requireOfflineIdentifier(idempotencyKey, "idempotency key")
        return withAccountLock(account) {
            val existing = readAll(account)
            existing.firstOrNull { it.operation == operation && it.idempotencyKey == idempotencyKey }
                ?.let { return@withAccountLock it }
            checkCapacity(existing, payload)
            val id = idGenerator()
            requireOfflineIdentifier(id, "mutation ID")
            require(existing.none { it.id == id }) { "Duplicate mutation ID" }
            val mutation = OfflineMutation(
                id = id,
                account = account,
                operation = operation,
                payload = payload,
                idempotencyKey = idempotencyKey,
                createdAt = clock(),
                expectedVersion = expectedVersion,
                attempts = 0,
                state = MutationState.PENDING,
                sequence = (existing.maxOfOrNull { it.sequence } ?: 0L) + 1L,
            )
            store.putString(queueNamespace(account), id, encodeMutation(mutation))
            mutation
        }
    }

    /** 返回该账户按 sequence 升序排列的全部未完成记录，包含 PENDING、RETRY、CONFLICT 和 REJECTED。 */
    suspend fun all(account: String): List<OfflineMutation> {
        validateAccount(account)
        return withAccountLock(account) { readAll(account) }
    }

    /** 返回等待初次提交（PENDING）的记录；可重试失败在 [retrying] 中。 */
    suspend fun pending(account: String): List<OfflineMutation> = filter(account, MutationState.PENDING)

    /** 返回最近一次提交为 Retryable（RETRY）的记录，下一次 flush 会再次尝试。 */
    suspend fun retrying(account: String): List<OfflineMutation> = filter(account, MutationState.RETRY)

    /** 返回等待显式冲突处理（CONFLICT）的记录；这些记录不会被自动重试或覆盖。 */
    suspend fun conflicts(account: String): List<OfflineMutation> = filter(account, MutationState.CONFLICT)

    /** 返回被服务端永久拒绝（REJECTED）的记录；只有显式 retry 或 discard 会改变它们。 */
    suspend fun rejected(account: String): List<OfflineMutation> = filter(account, MutationState.REJECTED)

    /**
     * 按 sequence 顺序提交当前快照中的 PENDING 与 RETRY 记录，每次提交前先持久化 PENDING 和递增后的 attempts。
     *
     * Applied 记录删除；Conflict 保留为 CONFLICT；Retryable 保留为 RETRY；Rejected 保留为 REJECTED。
     * submit 返回结果前若协程被取消，或抛出任何异常，当前记录仍保留为 PENDING 和已经持久化的 attempts，
     * 异常向调用方传播且本轮不再提交后续记录；再次 flush 会复用原 idempotencyKey 重试。回调已经返回
     * 明确结果后的本地状态更新在不可取消上下文中完成，避免取消把已知结果丢掉。回调在同一账户互斥锁内
     * 运行，禁止回调本队列的同账户方法，否则会死锁。
     */
    suspend fun flush(account: String, submit: suspend (OfflineMutation) -> MutationResult) {
        drain(account, false, submit)
    }

    /** 依赖顺序的写入遇到首个未成功项即停止。已保留的冲突或拒绝也会阻止后续写入越过它。 */
    suspend fun flushInOrder(account: String, submit: suspend (OfflineMutation) -> MutationResult) {
        drain(account, true, submit)
    }

    private suspend fun drain(account: String, ordered: Boolean, submit: suspend (OfflineMutation) -> MutationResult) {
        validateAccount(account)
        currentCoroutineContext().ensureActive()
        withAccountLock(account) {
            val namespace = queueNamespace(account)
            for (candidate in readAll(account)) {
                if (candidate.state != MutationState.PENDING && candidate.state != MutationState.RETRY) {
                    if (ordered) break
                    continue
                }
                currentCoroutineContext().ensureActive()
                require(candidate.attempts < Int.MAX_VALUE) { "Mutation attempt limit reached" }
                val attempted = candidate.copy(
                    firstAttemptAt = candidate.firstAttemptAt ?: clock(),
                    attempts = candidate.attempts + 1,
                    state = MutationState.PENDING,
                )
                store.putString(namespace, candidate.id, encodeMutation(attempted))
                val result = submit(attempted)
                withContext(NonCancellable) {
                    val updated: OfflineMutation? = when (result) {
                        MutationResult.Applied -> null
                        MutationResult.Conflict -> attempted.copy(state = MutationState.CONFLICT)
                        MutationResult.Retryable -> attempted.copy(state = MutationState.RETRY)
                        MutationResult.Rejected -> attempted.copy(state = MutationState.REJECTED)
                    }
                    if (updated == null) {
                        store.delete(namespace, candidate.id)
                    } else {
                        store.putString(namespace, candidate.id, encodeMutation(updated))
                    }
                }
                if (ordered && result != MutationResult.Applied) break
            }
        }
    }

    /**
     * 把指定账户中任意非 PENDING 的保留记录恢复为 PENDING，供后续 flush 显式重试，返回是否发生状态变更。
     *
     * 幂等键、payload、sequence 与 attempts 都保持不变。已删除或不存在的记录返回 false；已经是 PENDING 的
     * 记录也返回 false。对 CONFLICT 记录优先使用 [resolveConflict] 明确选择处理方式。
     */
    suspend fun retry(account: String, id: String): Boolean {
        validateRecordIdentity(account, id)
        return withAccountLock(account) {
            val mutation = readAll(account).firstOrNull { it.id == id } ?: return@withAccountLock false
            if (mutation.state == MutationState.PENDING) return@withAccountLock false
            store.putString(
                queueNamespace(account),
                id,
                encodeMutation(mutation.copy(state = MutationState.PENDING)),
            )
            true
        }
    }

    /**
     * 从队列永久删除指定记录（任意状态），返回删除前是否存在；不提交网络，也不修改其他账户或缓存。
     * 对已 Applied 的记录返回 false。调用方负责在适当时机清理对应的乐观缓存。
     */
    suspend fun discard(account: String, id: String): Boolean {
        validateRecordIdentity(account, id)
        return withAccountLock(account) {
            store.delete(queueNamespace(account), id)
        }
    }

    /** 有序版本写入放弃队首前，先阻止依赖该版本的后继意外命中其他设备的版本。 */
    suspend fun discardBlockedHead(account: String, id: String): Boolean {
        validateRecordIdentity(account, id)
        return withAccountLock(account) {
            val records = readAll(account)
            val head = records.firstOrNull() ?: return@withAccountLock false
            if (head.id != id || head.state !in setOf(MutationState.CONFLICT, MutationState.REJECTED)) {
                return@withAccountLock false
            }
            val namespace = queueNamespace(account)
            records.getOrNull(1)?.let { next ->
                store.putString(namespace, next.id, encodeMutation(next.copy(state = MutationState.CONFLICT)))
            }
            store.delete(namespace, id)
        }
    }

    /**
     * 对 CONFLICT 记录应用显式决定并返回是否处理成功；记录不存在或不是 CONFLICT 时返回 false 且不修改。
     *
     * KEEP_SERVER 与 DISCARD 都从队列移除记录：前者表示采用服务器状态，后者表示放弃本地意图，调用方
     * 据此决定回滚乐观缓存或刷新服务端值；队列本身不访问缓存或网络。REAPPLY 将记录恢复为 PENDING，
     * 保持原 idempotencyKey、attempts 与 sequence，可用 [payload] 替换负载以基于服务器状态重放；不传
     * payload 时沿用原值。任何选择都不会自动覆盖服务器数据，也不会自动重写缓存。下一次 flush 才提交重放。
     */
    suspend fun resolveConflict(
        account: String,
        id: String,
        resolution: ConflictResolution,
        payload: String? = null,
    ): Boolean {
        validateRecordIdentity(account, id)
        return withAccountLock(account) {
            val mutation = readAll(account).firstOrNull { it.id == id } ?: return@withAccountLock false
            if (mutation.state != MutationState.CONFLICT) return@withAccountLock false
            when (resolution) {
                ConflictResolution.KEEP_SERVER, ConflictResolution.DISCARD ->
                    store.delete(queueNamespace(account), id)
                ConflictResolution.REAPPLY -> {
                    if (payload != null) checkCapacity(readAll(account).filterNot { it.id == id }, payload)
                    val updated = mutation.copy(
                        payload = payload ?: mutation.payload,
                        state = MutationState.PENDING,
                    )
                    store.putString(queueNamespace(account), id, encodeMutation(updated))
                    true
                }
            }
        }
    }

    /** 仅允许为队首冲突绑定用户确认的新版本和新幂等键。 */
    suspend fun rebase(account: String, id: String, version: Long, newKey: String): Boolean {
        validateRecordIdentity(account, id)
        require(version >= 0 && newKey.isNotBlank())
        return withAccountLock(account) {
            val items = readAll(account)
            val item = items.firstOrNull() ?: return@withAccountLock false
            if (item.id != id || item.state != MutationState.CONFLICT) return@withAccountLock false
            require(items.none { it.idempotencyKey == newKey })
            val updated = item.copy(
                state = MutationState.PENDING, attempts = 0, firstAttemptAt = null,
                expectedVersion = version, idempotencyKey = newKey,
            )
            store.putString(queueNamespace(account), id, encodeMutation(updated))
            true
        }
    }

    /** 清除指定账户下的全部排队记录，返回删除的记录数量；仅应在账号移除或显式重置时调用。 */
    suspend fun clear(account: String): Int {
        validateAccount(account)
        return withAccountLock(account) {
            store.deleteNamespace(queueNamespace(account))
        }
    }

    private suspend fun filter(account: String, state: MutationState): List<OfflineMutation> {
        validateAccount(account)
        return withAccountLock(account) { readAll(account).filter { it.state == state } }
    }

    private suspend fun readAll(account: String): List<OfflineMutation> {
        val namespace = queueNamespace(account)
        return store.readTextNamespace(namespace).map { (key, raw) ->
            val mutation = try {
                decodeMutation(raw)
            } catch (_: IllegalArgumentException) {
                throw IllegalStateException("Corrupt offline mutation")
            }
            if (mutation.id != key || mutation.account != account) {
                throw IllegalStateException("Corrupt offline mutation")
            }
            mutation
        }.sortedWith(compareBy<OfflineMutation> { it.sequence }.thenBy { it.id })
    }

    private suspend fun <T> withAccountLock(account: String, block: suspend () -> T): T {
        val mutex = lockGuard.withLock { accountLocks.getOrPut(account) { Mutex() } }
        return mutex.withLock { block() }
    }

    private fun validateAccount(account: String) {
        requireOfflineIdentifier(account, "account")
    }

    private fun validateRecordIdentity(account: String, id: String) {
        validateAccount(account)
        requireOfflineIdentifier(id, "mutation ID")
    }
}
