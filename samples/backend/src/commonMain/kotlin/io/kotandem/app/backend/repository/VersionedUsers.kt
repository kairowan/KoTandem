package io.kotandem.app.backend.repository

import io.kotandem.app.backend.query.lockProfileMysql
import io.kotandem.app.backend.query.readProfile
import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.app.backend.query.readProfileChange
import io.kotandem.app.backend.query.readProfileVersion
import io.kotandem.app.backend.query.recordProfileChange
import io.kotandem.app.backend.query.renameProfile
import io.kotandem.app.backend.query.trimProfileChanges
import io.kotandem.data.transaction.Database
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.service.repository.checkProfileVersion
import io.kotandem.feature.user.service.repository.UserRepository
import io.kotandem.sync.subscription.Change

/** 向缓存和订阅入口提供已提交版本以及数据库实际支持的订阅方式。 */
internal interface VersionedUsers : UserRepository {
    suspend fun supportsUpdates(): Boolean
    suspend fun supportsNotifications(): Boolean
    suspend fun version(id: String): String?
    suspend fun versionedUser(id: String): Pair<String, UserDto>?
}

/** MySQL 与 SQLite 在资料写入事务内显式维护变更历史，由订阅端轮询补读。 */
internal class PollingUsers(private val database: Database) : VersionedUsers {
    override suspend fun supportsUpdates(): Boolean = true

    override suspend fun supportsNotifications(): Boolean = false

    override suspend fun find(id: String): UserDto? = versionedUser(id)?.second

    override suspend fun version(id: String): String? = database.transaction {
        readProfileVersion(id)?.let { "${it.revision}:${it.generation}" }
    }

    override suspend fun versionedUser(id: String): Pair<String, UserDto>? = database.transaction {
        readProfile(id)?.let { "${it.revision}:${it.generation}" to UserDto(id, it.username, it.avatar) }
    }

    override suspend fun rename(id: String, username: String, expectedVersion: Long?): UserDto? = database.transaction {
        if (expectedVersion != null) {
            if (dialect == MySqlDialect) lockProfileMysql(id)
            val current = readProfile(id) ?: return@transaction null
            checkProfileVersion(expectedVersion, current.revision)
        }
        renameProfile(id, username)
        val updated = readProfile(id) ?: return@transaction null
        recordProfileChange(id)
        if (updated.revision > 128) trimProfileChanges(id, updated.revision - 128)
        UserDto(id, updated.username, updated.avatar)
    }

    override suspend fun next(id: String, after: Long?): Change<UserDto>? = database.transaction {
        val latest = readProfile(id) ?: return@transaction null
        if (after == latest.revision) return@transaction null
        if (after != null && after < latest.revision) {
            readProfileChange(id, after + 1)?.let {
                return@transaction Change(after + 1, UserDto(id, it.username, it.avatar))
            }
        }
        Change(latest.revision, UserDto(id, latest.username, latest.avatar), snapshot = true)
    }
}
