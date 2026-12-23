package io.kotandem.offline.store

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 按账户保存原始凭证的端口，不把凭证写入普通 LocalStore、日志或错误消息。
 * 按平台显式注入 Keychain、Secret Service 或 Android Keystore 适配器，禁止隐式降级为内存或文件。
 */
interface SecureCredentialStore {
    /** 返回账户的凭证原文；未保存时返回 null。 */
    suspend fun get(account: String): String?

    /** 覆盖账户凭证，空账户或空凭证被拒绝。 */
    suspend fun put(account: String, credential: String)

    /** 删除账户凭证，返回删除前是否存在。 */
    suspend fun remove(account: String): Boolean
}

/** 仅用于测试的内存凭证实现；明文保存在进程内、不加密且重启丢失，不是平台安全存储。 */
class InMemorySecureCredentialStore : SecureCredentialStore {
    private val mutex = Mutex()
    private val values = mutableMapOf<String, String>()

    override suspend fun get(account: String): String? {
        requireOfflineIdentifier(account, "account")
        return mutex.withLock { values[account] }
    }

    override suspend fun put(account: String, credential: String) {
        requireOfflineIdentifier(account, "account")
        require(credential.isNotBlank()) { "Missing credential" }
        mutex.withLock { values[account] = credential }
    }

    override suspend fun remove(account: String): Boolean {
        requireOfflineIdentifier(account, "account")
        return mutex.withLock { values.remove(account) != null }
    }
}
