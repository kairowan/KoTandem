package io.kotandem.app.client.repository

import io.kotandem.app.client.proxy.RemoteAccountApi
import io.kotandem.app.client.proxy.RemoteSessionApi
import io.kotandem.client.transport.ClientError
import io.kotandem.client.transport.ClientFailure
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.RequestIds
import io.kotandem.feature.user.contract.dto.SessionTokens
import io.kotandem.feature.user.contract.request.Credentials
import io.kotandem.feature.user.contract.request.RefreshGrant
import io.kotandem.offline.store.LocalStore
import io.kotandem.offline.store.SecureCredentialStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.time.Clock

// 比示例服务的 15 分钟访问期限少一分钟，从发起登录或刷新时开始计时。
private const val ACCESS_MILLIS = 14 * 60_000L
// 比示例服务的 168 小时刷新期限少一小时，从首次登录签发会话时开始计时。
private const val REFRESH_MILLIS = 167 * 3_600_000L
// 前台和后台可以分别打开同一账号。锁只保护本地凭证读改写，不跨网络请求。
private val sessionLock = Mutex()
// 每个账号/存储作用域独立的单飞刷新锁，避免并发请求重放同一个刷新令牌。
private val refreshLocksGuard = Mutex()
private val refreshLocks = mutableMapOf<String, Pair<Mutex, Int>>()
private val tokenPattern = Regex("[0-9a-f]{64}")

/**
 * Project Name: KoTandem
 * Class Name: RememberedAccess
 * Description: 用平台凭证存储保留访问身份，按服务、账号和离线文件隔离，可选启用刷新令牌持久化与单飞自动续期。
 *
 * 与资料文件共用单进程顺序访问约束。默认 [allowRefresh] 为 false，只保存短期访问令牌，刷新令牌不落盘；
 * 启用 [allowRefresh] 后在加密凭证存储中持久化刷新令牌，访问过期或服务端返回未认证时通过单飞锁自动轮换令牌。
 */
class RememberedAccess(
    private val store: SecureCredentialStore,
    private val endpoint: String,
    private val login: String,
    file: String,
    private val allowRefresh: Boolean = false,
    private val refreshSession: (suspend (String) -> SessionTokens)? = null,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    /**
     * Project Name: KoTandem
     * Class Name: Access
     * Description: 持有已恢复的身份、会话标识及令牌信息，避免默认字符串表示泄露内容。
     */
    private class Access(
        val sessionId: String,
        val subject: String,
        val token: String,
        val issued: Long,
        val refreshToken: String?,
        val refreshIssued: Long?,
        val rotating: Boolean = false,
    ) {
        fun isAccessValid(now: Long): Boolean = issued >= 0 && now >= issued && now - issued < ACCESS_MILLIS

        fun isRefreshValid(now: Long): Boolean {
            val refresh = refreshToken ?: return false
            val started = refreshIssued ?: return false
            return refresh.isNotEmpty() && started >= 0 && now >= started && now - started < REFRESH_MILLIS
        }
    }

    private val key = "v1:${endpoint.length}:$endpoint:$login:$file"

    init {
        if (!login.matches(Regex("[a-z][a-z0-9_]{2,31}")) || !file.startsWith('/')) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
    }

    /** 密码只用于一次匿名登录请求，持久层不接触密码。 */
    suspend fun login(password: String) = login(
        authenticate = {
            KoTandemClient(endpoint) { null }.use { RemoteAccountApi(it).login(Credentials(login, password)) }
        },
        revoke = ::revoke,
    )

    private suspend fun revoke(token: String) {
        KoTandemClient(endpoint) { token }.use { RemoteSessionApi(it).logout() }
    }

    private suspend fun requestRefresh(refreshToken: String): SessionTokens {
        val custom = refreshSession
        if (custom != null) return custom(refreshToken)
        return KoTandemClient(endpoint) { null }.use { RemoteAccountApi(it).refresh(RefreshGrant(refreshToken)) }
    }

    /** 只移除本次成功注销的会话凭证。 */
    suspend fun logout() = runRetryable { _, token ->
        revoke(token)
        withContext(NonCancellable) { forgetIfCurrentToken(token) }
    }

    /** 返回当前本地仍有效的登录会话标识（刷新令牌轮换期间保持不变），不触发网络请求。 */
    suspend fun sessionId(): String? = sessionLock.withLock {
        readUsableLocked()?.sessionId
    }

    /** 返回当前本地仍有效的用户标识，不触发网络请求。 */
    suspend fun subject(): String? = loadUsable()?.subject

    /** 清理资料期间若已重新登录，保留新会话的凭证。 */
    suspend fun forgetSession(sessionId: String) {
        sessionLock.withLock {
            if (parseLocked()?.sessionId == sessionId) store.remove(key)
        }
    }

    /** 先确认没有活动记录，再登录。保存失败时尽力撤销刚签发的会话。 */
    suspend fun login(authenticate: suspend () -> SessionTokens, revoke: suspend (String) -> Unit) {
        if (loadUsable() != null) throw RpcFailure(RpcError.CONFLICT)
        val started = clock()
        val tokens = authenticate()
        check(tokens.userId.matches(tokenPattern) && tokens.accessToken.matches(tokenPattern))
        if (allowRefresh) check(tokens.refreshToken.matches(tokenPattern))
        val sessionId = RequestIds.next()
        val record = encodeRecord(
            sessionId = sessionId,
            subject = tokens.userId,
            access = tokens.accessToken,
            issued = started,
            refresh = if (allowRefresh) tokens.refreshToken else null,
            refreshIssued = if (allowRefresh) started else null,
        )
        try {
            sessionLock.withLock {
                if (readUsableLocked() != null) throw RpcFailure(RpcError.CONFLICT)
                store.put(key, record)
            }
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                // 系统写入成功后返回协程时仍可能收到取消。
                runCatching { sessionLock.withLock { if (store.get(key) == record) store.remove(key) } }
                runCatching { revoke(tokens.accessToken) }
            }
            throw error
        }
    }

    /** 在本地身份有效时打开资料仓储，不为读取缓存或离线排队发起网络请求。 */
    suspend fun <T> withOfflineProfiles(
        store: LocalStore,
        expectedSession: String? = null,
        block: suspend (OfflineProfiles) -> T,
    ): T {
        val identity = loadUsable() ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        if (expectedSession != null && identity.sessionId != expectedSession) throw RpcFailure(RpcError.UNAUTHENTICATED)
        return KoTandemClient(endpoint) { tokenFor(identity.sessionId) }.use { connection ->
            block(connection.boundProfiles(store, endpoint, true, identity.subject, this, identity.sessionId))
        }
    }

    /** 只在网络请求前续期，禁止已打开的连接切换到其他会话。 */
    private suspend fun tokenFor(session: String): String =
        resolveValidAccess(session)?.token ?: throw RpcFailure(RpcError.UNAUTHENTICATED)

    /** 执行任意业务回调至多一次。回调可能已经修改本地状态，拒绝身份后不重跑回调。 */
    suspend fun <T> run(action: suspend (subject: String, access: String) -> T): T =
        execute(null, false, action)

    /** 仅允许单个可安全重试的请求使用，不得包裹包含本地写入的业务回调。 */
    internal suspend fun <T> runRetryable(
        expectedSession: String? = null,
        action: suspend (subject: String, access: String) -> T,
    ): T = execute(expectedSession, true, action)

    private suspend fun <T> execute(
        expectedSession: String?,
        retry: Boolean,
        action: suspend (String, String) -> T,
    ): T {
        val initial = resolveValidAccess(expectedSession) ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        try {
            return action(initial.subject, initial.token)
        } catch (failure: RpcFailure) {
            if (failure.error != RpcError.UNAUTHENTICATED) throw failure
            if (!allowRefresh) {
                withContext(NonCancellable) {
                    try {
                        forgetIfCurrentToken(initial.token)
                    } catch (error: Exception) {
                        failure.addSuppressed(error)
                    }
                }
                throw failure
            }
            val refreshed = refreshSingleFlight(failedAccess = initial.token, expectedSession = initial.sessionId)
                ?: throw failure
            if (!retry) throw failure
            try {
                return action(refreshed.subject, refreshed.token)
            } catch (retryFailure: RpcFailure) {
                if (retryFailure.error == RpcError.UNAUTHENTICATED) {
                    withContext(NonCancellable) {
                        try {
                            forgetIfCurrentToken(refreshed.token)
                        } catch (error: Exception) {
                            retryFailure.addSuppressed(error)
                        }
                    }
                }
                throw retryFailure
            }
        }
    }

    /** 移除本地访问凭证，资料文件和待提交写入保留。 */
    suspend fun forget() {
        sessionLock.withLock { store.remove(key) }
    }

    private suspend fun resolveValidAccess(expected: String?): Access? {
        val stored = loadUsable() ?: return null
        if (expected != null && expected != stored.sessionId) return null
        if (stored.isAccessValid(clock())) return stored
        return refreshSingleFlight(failedAccess = stored.token, expectedSession = stored.sessionId)
    }

    private suspend fun refreshSingleFlight(failedAccess: String, expectedSession: String): Access? {
        val lock = refreshLocksGuard.withLock {
            val (mutex, users) = refreshLocks[key] ?: (Mutex() to 0)
            refreshLocks[key] = mutex to (users + 1)
            mutex
        }
        try {
            return lock.withLock { rotateIfCurrent(failedAccess, expectedSession) }
        } finally {
            withContext(NonCancellable) {
                refreshLocksGuard.withLock {
                    val users = refreshLocks.getValue(key).second
                    if (users == 1) refreshLocks.remove(key) else refreshLocks[key] = lock to (users - 1)
                }
            }
        }
    }

    private suspend fun rotateIfCurrent(failedAccess: String, expectedSession: String): Access? {
        currentCoroutineContext().ensureActive()
        val now = clock()
        val current = sessionLock.withLock { parseLocked() } ?: return null
        if (current.sessionId != expectedSession) return null
        if (current.token != failedAccess && current.isAccessValid(now)) return current
        val grant = current.refreshToken
        if (!allowRefresh || grant == null || !current.isRefreshValid(now) || now < current.issued || current.rotating) {
            forgetIfSameSession(current.sessionId, current.token)
            return null
        }
        // 先持久化轮换中状态。响应丢失、进程退出或新令牌写入失败后，禁止重放已可能被消费的旧令牌。
        if (!replaceRefresh(current, current.record(rotating = true))) return null
        val rotated = try {
            requestRefresh(grant)
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try {
                    if (failure is ClientFailure && failure.error == ClientError.CONNECT_TIMEOUT) {
                        replaceRefresh(current, current.record())
                    } else {
                        forgetIfSameRefresh(current.sessionId, grant)
                    }
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
            }
            if (failure is RpcFailure && failure.error in setOf(
                    RpcError.UNAUTHENTICATED, RpcError.FORBIDDEN, RpcError.INVALID_REQUEST,
                )
            ) return null
            throw failure
        }
        if (rotated.userId != current.subject || !rotated.accessToken.matches(tokenPattern) ||
            !rotated.refreshToken.matches(tokenPattern) || rotated.accessToken == current.token ||
            rotated.refreshToken == grant
        ) {
            withContext(NonCancellable) { forgetIfSameRefresh(current.sessionId, grant) }
            return null
        }
        val next = Access(current.sessionId, current.subject, rotated.accessToken, now, rotated.refreshToken, current.refreshIssued)
        return withContext(NonCancellable) {
            val saved = try {
                replaceRefresh(current, next.record())
            } catch (error: Throwable) {
                runCatching { forgetIfSameRefresh(current.sessionId, grant) }
                runCatching { revoke(next.token) }
                throw error
            }
            if (saved) next else {
                runCatching { revoke(next.token) }
                null
            }
        }
    }

    private suspend fun replaceRefresh(current: Access, record: String): Boolean = sessionLock.withLock {
        val latest = parseLocked()
        if (latest?.sessionId != current.sessionId || latest.refreshToken != current.refreshToken) return@withLock false
        store.put(key, record)
        true
    }

    private fun Access.record(rotating: Boolean = false): String =
        encodeRecord(sessionId, subject, token, issued, refreshToken, refreshIssued, rotating)

    private fun encodeRecord(
        sessionId: String,
        subject: String,
        access: String,
        issued: Long,
        refresh: String?,
        refreshIssued: Long?,
        rotating: Boolean = false,
    ): String = buildJsonObject {
        put("scope", key)
        if (rotating) put("rotating", true)
        put("session", sessionId)
        put("issued", issued)
        put("subject", subject)
        put("access", access)
        if (refresh != null && refreshIssued != null) {
            put("refresh", refresh)
            put("refreshIssued", refreshIssued)
        }
    }.toString()

    private suspend fun forgetIfCurrentToken(token: String) = sessionLock.withLock {
        if (parseLocked()?.token == token) store.remove(key)
    }

    private suspend fun forgetIfSameSession(sessionId: String, token: String) = sessionLock.withLock {
        val latest = parseLocked()
        if (latest != null && latest.sessionId == sessionId && latest.token == token) {
            store.remove(key)
        }
    }

    private suspend fun forgetIfSameRefresh(sessionId: String, refreshToken: String) = sessionLock.withLock {
        val latest = parseLocked()
        if (latest != null && latest.sessionId == sessionId && latest.refreshToken == refreshToken) {
            store.remove(key)
        }
    }

    private suspend fun loadUsable(): Access? = sessionLock.withLock { readUsableLocked() }

    private suspend fun readUsableLocked(): Access? {
        val parsed = parseLocked() ?: return null
        val now = clock()
        if (parsed.isAccessValid(now)) return parsed
        if (allowRefresh && now >= parsed.issued && parsed.isRefreshValid(now)) return parsed
        store.remove(key)
        return null
    }

    private suspend fun parseLocked(): Access? {
        val raw = store.get(key) ?: return null
        val record = Json.parseToJsonElement(raw).jsonObject
        check(record.getValue("scope").jsonPrimitive.content == key)
        val issued = record.getValue("issued").jsonPrimitive.content.toLong()
        val subject = record.getValue("subject").jsonPrimitive.content
        val access = record.getValue("access").jsonPrimitive.content
        check(subject.matches(tokenPattern) && access.matches(tokenPattern))
        val existingSession = record["session"]?.jsonPrimitive?.content
        val sessionId = existingSession ?: RequestIds.next()
        val refresh = record["refresh"]?.jsonPrimitive?.content
        val refreshIssued = record["refreshIssued"]?.jsonPrimitive?.content?.toLong()
        if (refresh != null) {
            check(refresh.matches(tokenPattern) && refreshIssued != null)
        }
        val parsed = Access(
            sessionId = sessionId,
            subject = subject,
            token = access,
            issued = issued,
            refreshToken = refresh,
            refreshIssued = refreshIssued,
            rotating = record["rotating"]?.jsonPrimitive?.content == "true",
        )
        // 旧版短期凭证没有会话 ID，迁移时不得把访问令牌作为公开标识返回。
        if (existingSession == null) store.put(key, parsed.record(parsed.rotating))
        return parsed
    }
}
