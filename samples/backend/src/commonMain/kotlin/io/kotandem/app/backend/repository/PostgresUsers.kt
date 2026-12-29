package io.kotandem.app.backend.repository

import io.kotandem.app.backend.persistence.UserEntity
import io.kotandem.app.backend.persistence.UserRecords
import io.kotandem.app.backend.query.findNextChange
import io.kotandem.app.backend.query.lockProfileVersion
import io.kotandem.app.backend.query.notificationsEnabled
import io.kotandem.app.backend.query.renameAtVersion
import io.kotandem.app.backend.query.updatesEnabled
import io.kotandem.app.backend.query.userSnapshot
import io.kotandem.app.backend.query.userVersion
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.SqlSession
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.service.repository.checkProfileVersion
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.currentCoroutineContext

private fun UserEntity.toDto(): UserDto = UserDto(id, username, avatar)

/**
 * Project Name: KoTandem
 * Class Name: PostgresUsers
 * Description: 通过类型化仓储读写用户资料，并按数据库已提交的版本恢复订阅。
 */
internal class PostgresUsers(
    private val database: Database,
    private val records: UserRecords,
    private val invalidate: (suspend SqlSession.(eventId: String, key: String) -> Unit)? = null,
) : VersionedUsers {
    /** 旧库仍可提供单次调用。 */
    override suspend fun supportsUpdates(): Boolean = database.transaction { updatesEnabled().enabled }

    /** 未安装通知触发器时回退到轮询。 */
    override suspend fun supportsNotifications(): Boolean = database.transaction { notificationsEnabled().enabled }

    override suspend fun find(id: String): UserDto? = records.findById(id)?.toDto()

    override suspend fun rename(id: String, username: String, expectedVersion: Long?): UserDto? {
        if (invalidate == null) {
            if (expectedVersion == null) {
                val rename = currentCoroutineContext()[ProfileRename]
                if (rename == null) return records.updateById(id, username)?.toDto()
                return database.transaction {
                    if (rename.matches(this, id)) rename.rename(username) else records.updateById(id, username)?.toDto()
                }
            }
            return database.transaction {
                // PostgreSQL 等待并发写入后会复核版本条件。只有未命中才需区分用户缺失和版本冲突。
                val updated = renameAtVersion(id, username, expectedVersion)
                if (updated != null) return@transaction UserDto(updated.id, updated.username, updated.avatar)
                if (userVersion(id) == null) return@transaction null
                throw RpcFailure(RpcError.CONFLICT)
            }
        }
        return database.transaction {
            // 锁定即将被替换的版本，避免两个并发写入都清理同一个旧键。
            val previous = lockProfileVersion(id) ?: return@transaction null
            checkProfileVersion(expectedVersion, previous.revision)
            val updated = records.updateById(id, username) ?: return@transaction null
            invalidate.invoke(this, previous.eventId, profileKey(id, "${previous.revision}:${previous.transactionId}"))
            updated.toDto()
        }
    }

    /** 同时校验行版本和事务标识，避免删除重建后复用旧缓存键。 */
    override suspend fun version(id: String): String? = database.transaction {
        userVersion(id)?.let { "${it.revision}:${it.transactionId}" }
    }

    /** 在同一条语句中获取版本与公开内容。 */
    override suspend fun versionedUser(id: String): Pair<String, UserDto>? = database.transaction {
        userSnapshot(id)?.let { "${it.revision}:${it.transactionId}" to UserDto(id, it.username, it.avatar) }
    }

    override suspend fun next(id: String, after: Long?): Change<UserDto>? = database.transaction {
        val row = findNextChange(id, after) ?: return@transaction null
        when {
            after == row.latestRevision -> null
            row.eventRevision != null -> Change(row.eventRevision, UserDto(id, checkNotNull(row.eventUsername), row.eventAvatar))
            else -> Change(row.latestRevision, UserDto(id, row.latestUsername, row.latestAvatar), snapshot = true)
        }
    }
}
