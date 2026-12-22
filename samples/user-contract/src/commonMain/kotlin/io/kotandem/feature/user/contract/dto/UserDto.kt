package io.kotandem.feature.user.contract.dto

import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: UserDto
 * Description: 携带可向用户公开的资料，兼容尚未提供头像的服务端。
 */
@Serializable
data class UserDto(
    val id: String,
    val username: String,
    val avatar: String? = null,
)
