package io.kotandem.client.session

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

// HTTP 请求头和订阅首帧共用同一份访问令牌，长度与订阅协议对齐。
internal fun String.isValidAccessToken(): Boolean = length in 1..1024 && all { it in '!'..'~' }

/** 同一次签发的身份与令牌对，避免在字符串表示中包含凭证。 */
class SessionCredentials(val subject: String, internal val access: String, internal val refresh: String) {
    init {
        require(subject.isNotBlank())
        require(access.isValidAccessToken())
        require(refresh.isNotEmpty() && refresh.none { it.isWhitespace() || it.isISOControl() })
    }
}

/**
 * 单次登录的内存会话。按需轮换，等待同一轮刷新的请求共用结果。
 * [refresh] 只能使用不依赖本会话的匿名客户端。失败或取消后需重新登录，禁止重放旧刷新令牌。
 */
class ClientSession(
    initial: SessionCredentials,
    private val refreshAfter: Duration = 14.minutes,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val refresh: suspend (String) -> SessionCredentials,
) {
    init {
        require(refreshAfter.isPositive())
    }

    private val mutex = Mutex()
    private var credentials: SessionCredentials? = initial
    private var issued = clock.markNow()

    /** 仅当被拒绝的令牌仍是当前令牌时才额外刷新，合并并发的身份过期响应。 */
    internal suspend fun accessToken(rejected: String? = null): String = mutex.withLock {
        currentCoroutineContext().ensureActive()
        val current = credentials ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        if (current.access != rejected && issued.elapsedNow() < refreshAfter) return@withLock current.access

        // 请求发出后即使响应丢失，服务端也可能已消费这枚刷新令牌。
        credentials = null
        val started = clock.markNow()
        val next = refresh(current.refresh)
        currentCoroutineContext().ensureActive()
        if (next.subject != current.subject || next.refresh == current.refresh || next.access == current.access) {
            throw RpcFailure(RpcError.UNAUTHENTICATED)
        }
        issued = started
        credentials = next
        next.access
    }

    /** 等待进行中的轮换结束并清空本地凭证。服务端注销由应用负责。 */
    suspend fun clear(): Unit = mutex.withLock { credentials = null }
}
