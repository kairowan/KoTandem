package io.kotandem.auth.authentication

import io.kotandem.auth.authorization.requireRole
import io.kotandem.cache.policy.LocalWindow
import io.kotandem.cache.policy.WindowCounter
import io.kotandem.cache.policy.WindowPolicy
import io.kotandem.cache.store.CacheUnavailable
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import kotlinx.coroutines.sync.Semaphore

/**
 * Project Name: KoTandem
 * Class Name: AuthService
 * Description: 约束密码处理并发和请求频率，签发独立的访问与刷新凭证，委托存储层保证原子性。
 */
class AuthService(
    private val store: AuthStore,
    private val crypto: AuthCrypto,
    private val attempts: WindowCounter = LocalWindow(),
) {
    private val loginPattern = Regex("[a-z][a-z0-9_]{2,31}")
    private val tokenPattern = Regex("[0-9a-f]{64}")
    private val hashing = Semaphore(2)
    private val policy = WindowPolicy(seconds = 60, total = 60, perSubject = 8)

    /** 只注册普通用户，重名不修改已存在账户。 */
    suspend fun register(login: String, password: String): Unit = credentials(login, password) {
        val hash = crypto.hash(password)
        store.register(login, Account(crypto.random(), hash))
    }

    /** 每次登录创建独立会话，未知账号与错误密码使用同一错误。 */
    suspend fun login(login: String, password: String): IssuedSession = credentials(login, password) {
        val account = store.account(login)
        if (!crypto.verify(password, account?.passwordHash) || account == null) denied()
        issue { hashes ->
            store.create(account.subject, hashes)
            account.subject
        }
    }

    /** 刷新凭证仅允许消费一次，提交撤销后再返回身份错误。 */
    suspend fun refresh(token: String): IssuedSession {
        if (!tokenPattern.matches(token)) denied()
        return issue { hashes -> store.rotate(crypto.digest(token), hashes) ?: denied() }
    }

    /** 每次访问重新检查会话及其当前角色。 */
    suspend fun authenticate(token: String): Principal? =
        if (tokenPattern.matches(token)) store.resolve(crypto.digest(token)) else null

    /** 注销当前会话，其他设备不受影响。 */
    suspend fun logout(actor: Principal): Unit = store.logout(actor.subject, actor.sessionId ?: denied())

    /** 仅管理员可撤销目标账号的全部会话。 */
    suspend fun revokeSessions(actor: Principal, subject: String): Int {
        actor.requireRole("admin")
        if (!tokenPattern.matches(subject)) throw RpcFailure(RpcError.INVALID_REQUEST)
        return store.revokeAll(subject)
    }

    private suspend fun issue(save: suspend (SessionHashes) -> String): IssuedSession {
        val access = crypto.random()
        val refresh = crypto.random()
        val subject = save(SessionHashes(crypto.digest(access), crypto.digest(refresh)))
        return IssuedSession(subject, access, refresh)
    }

    private suspend fun <T> credentials(login: String, password: String, action: suspend () -> T): T {
        if (!loginPattern.matches(login) || password.length !in 15..256 ||
            password.count { !it.isLowSurrogate() } < 15 || password.encodeToByteArray().decodeToString() != password) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
        // 共享限流器不可用时拒绝密码操作，不能切回各进程的独立额度。
        val allowed = try {
            attempts.acquire(crypto.digest("credentials:$login"), policy)
        } catch (_: CacheUnavailable) {
            throw RpcFailure(RpcError.UNAVAILABLE)
        }
        if (!allowed) throw RpcFailure(RpcError.RATE_LIMITED)
        if (!hashing.tryAcquire()) throw RpcFailure(RpcError.RATE_LIMITED)
        try {
            return action()
        } finally {
            hashing.release()
        }
    }

    private fun denied(): Nothing = throw RpcFailure(RpcError.UNAUTHENTICATED)
}
