package io.kotandem.data.outbox

import io.kotandem.data.transaction.SqlSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 在业务事务内排队的事件；ID 在主题内唯一，投递方须按 ID 去重，载荷不进入日志。 */
data class OutboxMessage(
    val id: String,
    val topic: String,
    val payload: String,
    val attempts: Int = 0,
    val availableAtMillis: Long = 0,
) {
    init {
        require(id.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) { "Invalid outbox ID" }
        require(topic.matches(Regex("[a-zA-Z0-9_.:-]{1,128}"))) { "Invalid outbox topic" }
    }
}

/**
 * 一次领取或续期签发的租约。[version] 随每次签发单调递增，[leaseId] 区分不同租约；
 * 存储只在消息 ID、[leaseId]、[version] 全部匹配且租约未过期时执行状态变更。
 */
data class OutboxLease(
    val message: OutboxMessage,
    val leaseId: String,
    val leaseUntilMillis: Long,
    val version: Long,
) {
    init {
        require(leaseId.matches(Regex("[A-Za-z0-9_.:-]{1,64}"))) { "Invalid outbox lease ID" }
        require(version >= 0) { "Invalid outbox lease version" }
    }
}

/**
 * 持久化实现必须让 [enqueue] 复用调用方事务，并以租约围栏确保崩溃或过期后消息可再次投递。
 * 所有状态变更都同时核对消息 ID、[OutboxLease.leaseId]、[OutboxLease.version] 与当前租约是否过期，
 * 失败时返回 false 或 null 且不得产生副作用。
 */
interface OutboxStore {
    /** 把消息写入调用方当前事务，提交前不得对外可见。 */
    suspend fun enqueue(session: SqlSession, message: OutboxMessage)

    /** 取得已到期的消息并签发新租约；每次领取都生成新的 leaseId 并递增 version。 */
    suspend fun claim(nowMillis: Long, leaseUntilMillis: Long, limit: Int): List<OutboxLease>

    /** 只有围栏有效且租约未过期才确认消息并返回 true；成功后可删除消息或保留去重记录。 */
    suspend fun acknowledge(lease: OutboxLease, nowMillis: Long): Boolean

    /**
     * 只有围栏有效时更新重试字段并清空租约：使用 [message] 的 attempts 与 availableAtMillis，
     * 消息 ID 必须与租约一致，主题和载荷不变；成功返回 true 并递增 version。
     */
    suspend fun reschedule(lease: OutboxLease, message: OutboxMessage, nowMillis: Long): Boolean

    /** 只有围栏有效时才把消息移入死信，attempts 加一、清空租约、递增 version 并返回 true。 */
    suspend fun deadLetter(lease: OutboxLease, nowMillis: Long): Boolean

    /**
     * 只有围栏有效且新截止时间晚于 [nowMillis] 时才续期，生成新的 leaseId 和 version 并返回新租约；
     * 过期或已被回收的旧租约返回 null 且无副作用，旧租约在续期后立即失效。
     */
    suspend fun renew(lease: OutboxLease, leaseUntilMillis: Long, nowMillis: Long): OutboxLease?

    /**
     * 显式重新投递死信：清除死信标记和租约、attempts 归零、availableAtMillis 设为 [nowMillis]。
     * version 继续递增而不回退，历史租约保持失效；消息不存在或不在死信状态时返回 false。
     */
    suspend fun requeueDeadLetter(messageId: String, nowMillis: Long): Boolean
}

/**
 * 调度一轮领取的结果计数，用于测试和指标，不含消息内容。
 * [duplicates] 是 Inbox 已处理而跳过投递并确认的条数；[leaseLost] 是确认或失败处置因围栏失效未生效的条数，
 * 后者可能与 [failed] 重叠。
 */
data class OutboxDispatch(
    val claimed: Int,
    val delivered: Int,
    val failed: Int,
    val duplicates: Int = 0,
    val leaseLost: Int = 0,
)

/** 从存储领取已提交事件并至少一次投递，失败退避重试，超过上限后转死信，可选经 [Inbox] 去重。 */
class OutboxRelay(
    private val store: OutboxStore,
    private val dispatch: suspend (OutboxMessage) -> Unit,
    private val leaseMillis: Long = 30_000,
    private val retryBaseMillis: Long = 500,
    private val retryMaxMillis: Long = 30_000,
    private val maxAttempts: Int = 10,
    private val nowMillis: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
    private val inbox: Inbox? = null,
    private val renewalMillis: Long = leaseMillis / 2,
) {
    init {
        require(leaseMillis > 0 && retryBaseMillis > 0 && retryMaxMillis >= retryBaseMillis)
        require(maxAttempts in 1..1_000 && (renewalMillis <= 0 || renewalMillis < leaseMillis))
    }

    /**
     * 领取并顺序投递至多 [limit] 条消息；单条失败不会阻止同批其它消息。
     *
     * 投递期间按 [renewalMillis] 续期以保持租约（传非正值关闭），随后的确认、重试和死信只对当前租约生效。
     * 若租约已过期并被其它消费者领取，迟到的操作返回 false 并被计入 leaseLost，不会改动新租约。
     */
    suspend fun dispatchOnce(limit: Int = 100): OutboxDispatch {
        require(limit in 1..1_000)
        val now = nowMillis()
        val leases = store.claim(now, now + leaseMillis, limit)
        var delivered = 0
        var failed = 0
        var duplicates = 0
        var leaseLost = 0
        for (lease in leases) {
            var active = lease
            var firstDelivery = true
            try {
                if (renewalMillis > 0) {
                    coroutineScope {
                        val heartbeat = launch {
                            while (isActive) {
                                delay(renewalMillis)
                                val at = nowMillis()
                                val renewed = store.renew(active, at + leaseMillis, at)
                                if (renewed == null) break
                                active = renewed
                            }
                        }
                        try {
                            firstDelivery = deliver(active.message)
                        } finally {
                            heartbeat.cancel()
                        }
                    }
                } else {
                    firstDelivery = deliver(active.message)
                }
                val confirmed = store.acknowledge(active, nowMillis())
                when {
                    !confirmed -> leaseLost++
                    firstDelivery -> delivered++
                    else -> duplicates++
                }
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    val message = active.message
                    runCatching {
                        store.reschedule(
                            active,
                            message.copy(attempts = message.attempts + 1),
                            nowMillis(),
                        )
                    }
                }
                throw cancel
            } catch (_: Throwable) {
                failed++
                val message = active.message
                val attempts = message.attempts + 1
                val at = nowMillis()
                val settled = if (attempts >= maxAttempts) {
                    store.deadLetter(active, at)
                } else {
                    val shift = (attempts - 1).coerceAtMost(30)
                    val backoff = (retryBaseMillis shl shift).coerceAtMost(retryMaxMillis)
                    store.reschedule(
                        active,
                        message.copy(attempts = attempts, availableAtMillis = at + backoff),
                        at,
                    )
                }
                if (!settled) leaseLost++
            }
        }
        return OutboxDispatch(leases.size, delivered, failed, duplicates, leaseLost)
    }

    /** 有 Inbox 时先按其幂等处理并返回 true；已处理过返回 false，由调用方直接确认。 */
    private suspend fun deliver(message: OutboxMessage): Boolean {
        val current = inbox
        if (current == null) {
            dispatch(message)
            return true
        }
        return current.process(message) { dispatch(message) }
    }
}

/** 单进程测试替身，不提供持久性；事务崩溃或重启后的恢复必须由数据库适配器保证。 */
class InMemoryOutboxStore : OutboxStore {
    /**
     * Project Name: KoTandem
     * Class Name: Pending
     * Description: 保存测试存储中的消息快照、当前租约围栏和死信标记。
     */
    private class Pending(
        var message: OutboxMessage,
        var leaseId: String? = null,
        var leaseUntilMillis: Long = 0,
        var version: Long = 0,
        var deadLettered: Boolean = false,
    )

    private val lock = Mutex()
    private val messages = linkedMapOf<String, Pending>()
    private val deadLetterOrder = mutableListOf<String>()
    private var leaseSequence = 0L

    private fun nextLeaseId(): String = "lease-${++leaseSequence}"

    private fun Pending.hasActiveLease(lease: OutboxLease, nowMillis: Long): Boolean =
        !deadLettered && leaseId == lease.leaseId && version == lease.version &&
            leaseUntilMillis > nowMillis && lease.leaseUntilMillis > nowMillis

    override suspend fun enqueue(session: SqlSession, message: OutboxMessage) {
        lock.withLock {
            require(message.id !in messages) { "Duplicate outbox message" }
            messages[message.id] = Pending(message)
        }
    }

    override suspend fun claim(nowMillis: Long, leaseUntilMillis: Long, limit: Int): List<OutboxLease> =
        lock.withLock {
            require(leaseUntilMillis > nowMillis && limit in 1..1_000)
            messages.values.asSequence()
                .filter { !it.deadLettered && it.leaseUntilMillis <= nowMillis && it.message.availableAtMillis <= nowMillis }
                .take(limit)
                .map { pending ->
                    val leaseId = nextLeaseId()
                    pending.leaseId = leaseId
                    pending.leaseUntilMillis = leaseUntilMillis
                    pending.version += 1
                    OutboxLease(pending.message, leaseId, leaseUntilMillis, pending.version)
                }
                .toList()
        }

    override suspend fun acknowledge(lease: OutboxLease, nowMillis: Long): Boolean = lock.withLock {
        if (lease.leaseUntilMillis <= nowMillis) return@withLock false
        val pending = messages[lease.message.id] ?: return@withLock false
        if (!pending.hasActiveLease(lease, nowMillis)) return@withLock false
        messages.remove(lease.message.id)
        true
    }

    override suspend fun reschedule(lease: OutboxLease, message: OutboxMessage, nowMillis: Long): Boolean =
        lock.withLock {
            if (message.id != lease.message.id || lease.leaseUntilMillis <= nowMillis) return@withLock false
            val pending = messages[lease.message.id] ?: return@withLock false
            if (!pending.hasActiveLease(lease, nowMillis)) return@withLock false
            pending.message = pending.message.copy(
                attempts = message.attempts,
                availableAtMillis = message.availableAtMillis,
            )
            pending.leaseId = null
            pending.leaseUntilMillis = 0
            pending.version += 1
            true
        }

    override suspend fun deadLetter(lease: OutboxLease, nowMillis: Long): Boolean = lock.withLock {
        if (lease.leaseUntilMillis <= nowMillis) return@withLock false
        val pending = messages[lease.message.id] ?: return@withLock false
        if (!pending.hasActiveLease(lease, nowMillis)) return@withLock false
        pending.message = pending.message.copy(attempts = pending.message.attempts + 1)
        pending.deadLettered = true
        pending.leaseId = null
        pending.leaseUntilMillis = 0
        pending.version += 1
        deadLetterOrder.remove(lease.message.id)
        deadLetterOrder.add(lease.message.id)
        true
    }

    override suspend fun renew(lease: OutboxLease, leaseUntilMillis: Long, nowMillis: Long): OutboxLease? =
        lock.withLock {
            if (lease.leaseUntilMillis <= nowMillis || leaseUntilMillis <= nowMillis) return@withLock null
            val pending = messages[lease.message.id] ?: return@withLock null
            if (!pending.hasActiveLease(lease, nowMillis)) return@withLock null
            val leaseId = nextLeaseId()
            pending.leaseId = leaseId
            pending.leaseUntilMillis = leaseUntilMillis
            pending.version += 1
            OutboxLease(pending.message, leaseId, leaseUntilMillis, pending.version)
        }

    override suspend fun requeueDeadLetter(messageId: String, nowMillis: Long): Boolean = lock.withLock {
        val pending = messages[messageId] ?: return@withLock false
        if (!pending.deadLettered) return@withLock false
        pending.deadLettered = false
        pending.message = pending.message.copy(attempts = 0, availableAtMillis = nowMillis)
        pending.leaseId = null
        pending.leaseUntilMillis = 0
        pending.version += 1
        deadLetterOrder.remove(messageId)
        true
    }

    /** 返回已转入死信的消息副本，便于测试和运维观测。 */
    suspend fun deadLetters(): List<OutboxMessage> = lock.withLock {
        deadLetterOrder.mapNotNull { messages[it]?.message }
    }
}
