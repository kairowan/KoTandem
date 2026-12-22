package io.kotandem.app.backend.repository

import io.kotandem.app.backend.query.checkAccounts
import io.kotandem.app.backend.query.checkSessions
import io.kotandem.app.backend.query.checkUsedRefresh
import io.kotandem.app.backend.query.findAccount
import io.kotandem.app.backend.query.insertAccount
import io.kotandem.app.backend.query.insertMember
import io.kotandem.app.backend.query.insertSession
import io.kotandem.app.backend.query.recordRefresh
import io.kotandem.app.backend.query.removeExpired
import io.kotandem.app.backend.query.removeSession
import io.kotandem.app.backend.query.removeSessions
import io.kotandem.app.backend.query.resolveSession
import io.kotandem.app.backend.query.revokeReplayed
import io.kotandem.app.backend.query.rotateSession
import io.kotandem.app.backend.query.useReadCommitted
import io.kotandem.auth.authentication.Account
import io.kotandem.auth.authentication.AuthStore
import io.kotandem.auth.authentication.SessionHashes
import io.kotandem.core.context.Principal
import io.kotandem.data.transaction.Database

/**
 * Project Name: KoTandem
 * Class Name: PostgresAuthStore
 * Description: 在数据库事务中创建账号、管理独立登录会话并原子消费刷新凭证。
 */
internal class PostgresAuthStore(private val db: Database) : AuthStore {
    /** 开放端口前检查账号、会话与重放记录的表结构。 */
    suspend fun checkSchema(): Unit = db.transaction {
        checkAccounts()
        checkSessions()
        checkUsedRefresh()
    }

    override suspend fun register(login: String, account: Account): Unit = db.transaction {
        // 外键推迟到提交时校验。重名时不产生多余的用户资料。
        val inserted = insertAccount(account.subject, login, account.passwordHash)
        if (inserted != null) insertMember(inserted.userId)
    }

    override suspend fun account(login: String): Account? = db.transaction {
        findAccount(login)?.let { Account(it.userId, it.passwordHash) }
    }

    override suspend fun create(subject: String, hashes: SessionHashes): Unit = db.transaction {
        removeExpired(subject)
        insertSession(subject, hashes.access, hashes.refresh)
    }

    override suspend fun resolve(accessHash: String): Principal? = db.transaction {
        resolveSession(accessHash)?.let { Principal(it.userId, it.id, setOf(it.role)) }
    }

    override suspend fun rotate(refreshHash: String, next: SessionHashes): String? = db.transaction {
        // 并发提交同一令牌时，等待更新的一方须在下一条语句看到刚提交的消费记录。
        useReadCommitted()
        val rotated = rotateSession(refreshHash, next.access, next.refresh)
        if (rotated == null) {
            revokeReplayed(refreshHash)
            null
        } else {
            recordRefresh(refreshHash, rotated.id)
            rotated.userId
        }
    }

    override suspend fun logout(subject: String, sessionId: String): Unit = db.transaction {
        removeSession(subject, sessionId)
    }

    override suspend fun revokeAll(subject: String): Int = db.transaction {
        removeSessions(subject).removedCount
    }
}
