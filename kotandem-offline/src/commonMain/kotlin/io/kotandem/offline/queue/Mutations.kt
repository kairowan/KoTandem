package io.kotandem.offline.queue

/** 持久 mutation 的调度状态；Applied 的 mutation 会直接从队列移除，不保留终态记录。 */
enum class MutationState {
    /** 新建或由显式 retry/reapply 恢复，下一次 flush 会按入队顺序提交。 */
    PENDING,

    /** 最近一次提交返回 Retryable；记录保留，下一次 flush 会在所属账户的队列中再次尝试。 */
    RETRY,

    /** 与服务器状态冲突；必须由调用方显式选择 ConflictResolution，flush 不会自动重试或覆盖。 */
    CONFLICT,

    /** 服务端永久拒绝；记录保留供核查，flush 跳过，只有显式 retry 或 discard 才会改变。 */
    REJECTED,
}

/**
 * 一条可持久化的离线写入意图，保留调用方提供的原始幂等键、payload 和账户归属。
 *
 * [attempts] 统计已经开始提交的次数，在调用 submit 前先持久化；取消或抛异常的提交也计入尝试次数，
 * 且记录保持 PENDING。[sequence] 是同一账户内的入队顺序，flush 按它升序处理。负载是可选的文本，
 * 队列不解释内容，调用方负责序列化、校验和避免把凭证写入记录。
 */
data class OfflineMutation(
    val id: String,
    val account: String,
    val operation: String,
    val payload: String,
    val idempotencyKey: String,
    val createdAt: Long,
    val attempts: Int = 0,
    val state: MutationState = MutationState.PENDING,
    val sequence: Long = 0,
    val firstAttemptAt: Long? = null,
    val expectedVersion: Long? = null,
) {
    init {
        require(id.isNotBlank() && account.isNotBlank() && operation.isNotBlank()) { "Invalid offline mutation" }
        require(idempotencyKey.isNotBlank()) { "Invalid offline mutation" }
        require(attempts >= 0 && sequence >= 0) { "Invalid offline mutation" }
    }
}

/** flush 对单条 mutation 的提交结果；只描述结果类别，不携带或记录服务端原始响应。 */
sealed interface MutationResult {
    /**
     * Project Name: KoTandem
     * Class Name: Applied
     * Description: 服务端确认写入已生效，队列永久移除对应的离线 mutation。
     */
    data object Applied : MutationResult

    /**
     * Project Name: KoTandem
     * Class Name: Conflict
     * Description: 服务端版本或状态与本地意图冲突，队列保留记录为 CONFLICT 并等待显式处理。
     */
    data object Conflict : MutationResult

    /**
     * Project Name: KoTandem
     * Class Name: Retryable
     * Description: 暂时性失败，队列保留记录为 RETRY 并在后续 flush 中用原幂等键重试。
     */
    data object Retryable : MutationResult

    /**
     * Project Name: KoTandem
     * Class Name: Rejected
     * Description: 服务端永久拒绝该写入，队列保留记录为 REJECTED 且不再自动提交。
     */
    data object Rejected : MutationResult
}

/** 调用方对冲突的显式决定；选择不会自动写回服务端，也不会隐式修改缓存中的乐观值。 */
enum class ConflictResolution {
    /** 接受服务器状态：移除本地 mutation，调用方应回滚相应乐观更新并刷新/读取服务端值。 */
    KEEP_SERVER,

    /** 使用当前或调用方替换后的 payload 重新排队：保留原幂等键和 attempts，状态改为 PENDING。 */
    REAPPLY,

    /** 放弃本地写入：移除 mutation，不采用也不重试；调用方按业务决定如何处理缓存。 */
    DISCARD,
}

/** 新写入超出该账号允许的记录数或 UTF-8 载荷总量，已有记录保持不变。 */
class QueueCapacityExceeded : IllegalStateException("Offline queue full")
