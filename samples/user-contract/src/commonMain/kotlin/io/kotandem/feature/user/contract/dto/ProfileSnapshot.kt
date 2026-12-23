package io.kotandem.feature.user.contract.dto

import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: ProfileSnapshot
 * Description: 在同一份资料快照中返回内容和可用于条件写入的版本。
 */
@Serializable
data class ProfileSnapshot(val user: UserDto, val revision: Long)
