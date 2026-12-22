package io.kotandem.app.backend.persistence

import io.kotandem.data.annotation.Repository

/**
 * Project Name: KoTandem
 * Class Name: UserRecords
 * Description: 限定资料仓储对用户表的访问范围，仅开放按主键读取和修改用户名。
 */
@Repository(UserEntity::class)
internal interface UserRecords {
    /** 读取当前资料，不存在时返回空值。 */
    suspend fun findById(id: String): UserEntity?

    /** 返回同一次更新取得的资料，不改动头像及其他列。 */
    suspend fun updateById(id: String, username: String): UserEntity?
}
