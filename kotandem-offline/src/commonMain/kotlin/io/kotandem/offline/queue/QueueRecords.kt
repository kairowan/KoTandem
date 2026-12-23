package io.kotandem.offline.queue

import io.kotandem.offline.store.encodeHex
import io.kotandem.offline.store.requireLong
import io.kotandem.offline.store.requireString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random

/** 生成账户专属写队列命名空间，账户之间不共享键或锁。 */
internal fun queueNamespace(account: String): String = "offline.queue:$account"

/** 生成 128 位随机 mutation 标识；只用于本地去重和存储键，不作为凭证或安全令牌。 */
internal fun newMutationId(): String = encodeHex(Random.nextBytes(16))

/** 将 mutation 完整编码为带格式版本的 JSON，所有调用方字段保持原文。 */
internal fun encodeMutation(mutation: OfflineMutation): String = buildJsonObject {
    put("format", 1)
    put("id", mutation.id)
    put("account", mutation.account)
    put("operation", mutation.operation)
    put("payload", mutation.payload)
    put("idempotencyKey", mutation.idempotencyKey)
    put("createdAt", mutation.createdAt)
    mutation.firstAttemptAt?.let { put("firstAttemptAt", it) }
    put("attempts", mutation.attempts)
    put("state", mutation.state.name)
    mutation.expectedVersion?.let { put("expectedVersion", it) }
    put("sequence", mutation.sequence)
}.toString()

/** 严格解码队列 JSON，字段缺失、类型不符或未知状态都作为持久化损坏抛出。 */
internal fun decodeMutation(raw: String): OfflineMutation {
    val root = Json.parseToJsonElement(raw) as? JsonObject ?: throw IllegalArgumentException("Invalid mutation record")
    if (root.requireLong("format") != 1L) throw IllegalArgumentException("Invalid mutation record")
    val stateName = root.requireString("state")
    val state = MutationState.entries.firstOrNull { it.name == stateName }
        ?: throw IllegalArgumentException("Invalid mutation record")
    val attempts = root.requireLong("attempts")
    if (attempts !in 0..Int.MAX_VALUE) throw IllegalArgumentException("Invalid mutation record")
    return OfflineMutation(
        id = root.requireString("id"),
        account = root.requireString("account"),
        operation = root.requireString("operation"),
        payload = root.requireString("payload"),
        idempotencyKey = root.requireString("idempotencyKey"),
        createdAt = root.requireLong("createdAt"),
        attempts = attempts.toInt(),
        firstAttemptAt = when {
            "firstAttemptAt" in root -> root.requireLong("firstAttemptAt")
            attempts > 0 -> root.requireLong("createdAt") // 旧记录没有首次提交时间，保守处理。
            else -> null
        },
        state = state,
        expectedVersion = if ("expectedVersion" in root) root.requireLong("expectedVersion") else null,
        sequence = root.requireLong("sequence"),
    )
}
