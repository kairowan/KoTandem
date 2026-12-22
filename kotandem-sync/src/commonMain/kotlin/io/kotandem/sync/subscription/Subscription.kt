package io.kotandem.sync.subscription

import io.kotandem.contract.codec.Procedure
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** 单个资源的一次提交。快照可替换已失效的游标，增量必须连续。 */
data class Change<T>(val revision: Long, val value: T, val snapshot: Boolean = false)

/** 每次收集新建一个独立订阅，取消收集时释放网络资源。 */
interface SubscriptionClient {
    /** 首次从快照开始，重连后仅续传成功交付以后的版本。 */
    fun <I, O> observe(method: Procedure<I, O>, request: I): Flow<O>
}

/** 连接首帧，凭证只在受保护的传输中发送，禁止记录原文。 */
@Serializable
class Subscribe(
    val token: String,
    val input: JsonElement,
    val after: Long? = null,
    val id: String? = null,
    val procedure: String? = null,
)

/** 数据帧带版本和内容，终止帧带公开错误码，空对象为保活探测。 */
@Serializable
class Delivery(
    val revision: Long? = null,
    val value: JsonElement? = null,
    val snapshot: Boolean = false,
    val error: String? = null,
    val id: String? = null,
)

/** 消费完成后确认对应版本，空版本仅确认保活探测。 */
@Serializable
class Ack(val revision: Long? = null, val id: String? = null)

/**
 * 共享连接注销指定订阅的帧。id 使用独立的 `unsubscribe` 字段，
 * 避免与只带 id 的保活确认混淆；旧连接不会收到这一帧。
 */
@Serializable
class Unsubscribe(@SerialName("unsubscribe") val id: String)

/** 共享连接订阅标识的有界字符规则，解析不可信帧的两端共同使用。 */
object SubscriptionIds {
    private val pattern = Regex("[A-Za-z0-9_.:-]{1,64}")

    /** 判断外部传入的订阅标识能否安全用于帧路由和日志。 */
    fun isValid(value: String): Boolean = pattern.matches(value)
}
