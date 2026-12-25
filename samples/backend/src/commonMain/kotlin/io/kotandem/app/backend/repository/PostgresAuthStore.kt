package io.kotandem.app.backend.repository

import io.kotandem.app.backend.query.activeSessionsEnabled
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
import io.kotandem.data.repository.Column
import io.kotandem.data.repository.SqlTable
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.Database

// sessions.access_hash 唯一，accounts.user_id 为主键，联表后仍然至多一行。
private val activeSessions = run {
    val key = Column<String>("access_hash", SqlParameter::text)
    val fields = listOf(
        key,
        Column<String>("user_id", SqlParameter::text),
        Column<String>("id", SqlParameter::text),
        Column<String>("role", SqlParameter::text),
    )
    SqlTable("kotandem.active_sessions", key, fields, emptySet()) {
        Principal(text("user_id"), text("id"), setOf(text("role")))
    }
}

/**
 * Project Name: KoTandem
 * Class Name: PostgresAuthStore
 * Description: 在数据库事务中创建账号、管理独立登录会话并原子消费刷新凭证。
 */
internal class PostgresAuthStore private constructor(
    private val db: Database,
    private val useView: Boolean,
) : AuthStore {
    companion object {
        /** 开放端口前校验账号表，只在启动时选择查询路径。 */
        suspend fun open(db: Database, sessionLookup: Boolean): PostgresAuthStore = db.transaction {
            checkAccounts()
            checkSessions()
            checkUsedRefresh()
            PostgresAuthStore(db, sessionLookup && activeSessionsEnabled().enabled)
        }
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

    override suspend fun resolve(accessHash: String): Principal? {
        if (useView) return activeSessions.findById(db, accessHash)
        return db.transaction {
            resolveSession(accessHash)?.let { Principal(it.userId, it.id, setOf(it.role)) }
        }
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
