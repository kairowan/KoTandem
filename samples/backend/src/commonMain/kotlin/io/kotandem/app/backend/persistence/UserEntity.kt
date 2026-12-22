package io.kotandem.app.backend.persistence

import io.kotandem.data.annotation.Entity
import io.kotandem.data.annotation.Id
import io.kotandem.data.annotation.Writable

/**
 * Project Name: KoTandem
 * Class Name: UserEntity
 * Description: 映射用户表的基础资料，允许改名，保留旧版数据库尚无版本列时的读取能力。
 */
@Entity(table = "users", schema = "kotandem")
internal class UserEntity(
    @Id val id: String,
    @Writable val username: String,
    val avatar: String?,
)
