package io.kotandem.app.backend.repository

import io.kotandem.app.backend.query.consumeRefresh
import io.kotandem.app.backend.query.countSessions
import io.kotandem.app.backend.query.createAccount
import io.kotandem.app.backend.query.createMember
import io.kotandem.app.backend.query.createSession
import io.kotandem.app.backend.query.deleteSession
import io.kotandem.app.backend.query.deleteSessions
import io.kotandem.app.backend.query.invalidateReplay
import io.kotandem.app.backend.query.lockProfileMysql
import io.kotandem.app.backend.query.lockRefreshMysql
import io.kotandem.app.backend.query.purgeSessions
import io.kotandem.app.backend.query.readAccount
import io.kotandem.app.backend.query.readPrincipal
import io.kotandem.app.backend.query.readRefreshSqlite
import io.kotandem.app.backend.query.rememberRefresh
import io.kotandem.auth.authentication.Account
import io.kotandem.auth.authentication.AuthStore
import io.kotandem.auth.authentication.SessionHashes
import io.kotandem.core.context.Principal
import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.data.error.ConstraintKind
import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.SqlSession

/** 使用数据库时钟统一校验会话和幂等过期时间，不依赖不同服务实例的本机时钟。 */
internal suspend fun SqlSession.databaseMillis(): Long =
    fetch("SELECT ${dialect.currentTimestampMillis()} AS now_ms").one { long("now_ms") }

/**
 * Project Name: KoTandem
 * Class Name: PollingAuthStore
 * Description: 使用 MySQL 行锁或 SQLite 写事务串行化会话轮换并在重放时撤销会话。
 */
internal class PollingAuthStore(private val db: Database) : AuthStore {
    override suspend fun register(login: String, account: Account) {
        try {
            db.transaction {
                createMember(account.subject)
                createAccount(account.subject, login, account.passwordHash)
            }
        } catch (failure: ConstraintViolation) {
            // 重名必须在整个事务回滚之后处理，避免留下无账号的用户。
            if (failure.kind != ConstraintKind.UNIQUE || this.account(login) == null) throw failure
        }
    }

    override suspend fun account(login: String): Account? = db.transaction {
        readAccount(login)?.let { Account(it.userId, it.passwordHash) }
    }

    override suspend fun create(subject: String, hashes: SessionHashes): Unit = db.transaction {
        if (dialect == MySqlDialect) lockProfileMysql(subject)
        val now = databaseMillis()
        purgeSessions(subject, now)
        createSession(subject, hashes.access, hashes.refresh, now + 900_000, now + 604_800_000)
    }

    override suspend fun resolve(accessHash: String): Principal? = db.transaction {
        readPrincipal(accessHash, databaseMillis())?.let { Principal(it.userId, it.id, setOf(it.role)) }
    }

    override suspend fun rotate(refreshHash: String, next: SessionHashes): String? = db.transaction(
        isolation = if (db.dialect == MySqlDialect) Isolation.READ_COMMITTED else Isolation.DEFAULT,
    ) {
        val session = if (dialect == MySqlDialect) {
            lockRefreshMysql(refreshHash)?.let { Triple(it.id, it.userId, it.refreshUntil) }
        } else {
            readRefreshSqlite(refreshHash)?.let { Triple(it.id, it.userId, it.refreshUntil) }
        }
        if (session == null) {
            invalidateReplay(refreshHash)
            return@transaction null
        }
        val (id, subject, until) = session
        val now = databaseMillis()
        if (until <= now) return@transaction null
        consumeRefresh(id, next.access, next.refresh, minOf(now + 900_000, until))
        rememberRefresh(refreshHash, id)
        subject
    }

    override suspend fun logout(subject: String, sessionId: String): Unit = db.transaction {
        deleteSession(subject, sessionId)
    }

    override suspend fun revokeAll(subject: String): Int = db.transaction {
        if (dialect == MySqlDialect) {
            execute("DELETE FROM sessions WHERE user_id = ?", SqlParameter.text(subject))
        } else {
            val count = countSessions(subject).total
            deleteSessions(subject)
            count
        }
    }
}
