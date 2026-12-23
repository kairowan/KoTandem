package io.kotandem.app.client.repository

import io.kotandem.app.client.proxy.RemoteAccountApi
import io.kotandem.app.client.proxy.RemoteSessionApi
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.feature.user.contract.request.Credentials
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.feature.user.contract.dto.SessionTokens
import io.kotandem.offline.store.SecureCredentialStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.time.Clock

// 比示例服务的 15 分钟访问期限少一分钟，从发起登录时开始计时。
private const val ACCESS_MILLIS = 14 * 60_000L
private val tokenPattern = Regex("[0-9a-f]{64}")

/**
 * Project Name: KoTandem
 * Class Name: RememberedAccess
 * Description: 为显式选择钥匙串的桌面客户端保留短期访问身份，按服务、账号和离线文件隔离。
 *
 * 与资料文件共用单进程顺序访问约束。刷新令牌不落盘，不在多个进程之间重放。
 */
class RememberedAccess(
    private val store: SecureCredentialStore,
    private val endpoint: String,
    private val login: String,
    file: String,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    /**
     * Project Name: KoTandem
     * Class Name: Access
     * Description: 持有已恢复的身份和访问令牌，避免默认字符串表示泄露内容。
     */
    private class Access(val subject: String, val token: String)

    private val key = "v1:${endpoint.length}:$endpoint:$login:$file"

    init {
        if (!login.matches(Regex("[a-z][a-z0-9_]{2,31}")) || !file.startsWith('/')) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
    }

    /** 密码只用于一次匿名登录请求，持久层不接触密码或刷新令牌。 */
    suspend fun login(password: String) = login(
        authenticate = {
            KoTandemClient(endpoint) { null }.use { RemoteAccountApi(it).login(Credentials(login, password)) }
        },
        revoke = ::revoke,
    )

    private suspend fun revoke(token: String) {
        KoTandemClient(endpoint) { token }.use { RemoteSessionApi(it).logout() }
    }

    suspend fun logout() = run { _, token ->
        revoke(token)
        withContext(NonCancellable) { forget() }
    }

    /** 先确认没有活动记录，再登录。保存失败时尽力撤销刚签发的会话。 */
    suspend fun login(authenticate: suspend () -> SessionTokens, revoke: suspend (String) -> Unit) {
        if (load() != null) throw RpcFailure(RpcError.CONFLICT)
        val started = clock()
        val tokens = authenticate()
        check(tokens.userId.matches(tokenPattern) && tokens.accessToken.matches(tokenPattern))
        val record = buildJsonObject {
            put("scope", key)
            put("issued", started)
            put("subject", tokens.userId)
            put("access", tokens.accessToken)
        }.toString()
        try {
            store.put(key, record)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                // 系统写入成功后返回协程时仍可能收到取消。
                runCatching { if (store.get(key) == record) store.remove(key) }
                runCatching { revoke(tokens.accessToken) }
            }
            throw error
        }
    }

    /** 只在命令开始时恢复有效身份。服务端拒绝身份后清除本地访问权，暂时断网不清除。 */
    suspend fun <T> run(action: suspend (subject: String, access: String) -> T): T {
        val saved = load() ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        try {
            return action(saved.subject, saved.token)
        } catch (failure: RpcFailure) {
            if (failure.error == RpcError.UNAUTHENTICATED) withContext(NonCancellable) {
                try {
                    forget()
                } catch (error: Exception) {
                    failure.addSuppressed(error)
                }
            }
            throw failure
        }
    }

    /** 移除本地访问凭证，资料文件和待提交写入保留。 */
    suspend fun forget() {
        store.remove(key)
    }

    private suspend fun load(): Access? {
        val raw = store.get(key) ?: return null
        val record = Json.parseToJsonElement(raw).jsonObject
        check(record.getValue("scope").jsonPrimitive.content == key)
        val issued = record.getValue("issued").jsonPrimitive.content.toLong()
        val now = clock()
        if (issued < 0 || now < issued || now - issued >= ACCESS_MILLIS) {
            forget()
            return null
        }
        val subject = record.getValue("subject").jsonPrimitive.content
        val access = record.getValue("access").jsonPrimitive.content
        check(subject.matches(tokenPattern) && access.matches(tokenPattern))
        return Access(subject, access)
    }
}
