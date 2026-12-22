package io.kotandem.feature.user.contract.request

import io.kotandem.contract.validation.Length
import io.kotandem.contract.validation.NoControlCharacters
import io.kotandem.contract.validation.NotBlank
import io.kotandem.contract.validation.Trimmed
import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: UpdateUserRequest
 * Description: 限制可写字段为用户名，排除角色和权限。
 */
@Serializable
data class UpdateUserRequest(
    @NotBlank
    @Length(min = 1, max = 40)
    @NoControlCharacters
    @Trimmed
    val username: String,
)
