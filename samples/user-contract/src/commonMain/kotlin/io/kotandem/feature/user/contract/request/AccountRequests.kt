package io.kotandem.feature.user.contract.request

import io.kotandem.contract.validation.Length
import io.kotandem.contract.validation.Matches
import io.kotandem.contract.validation.NotBlank
import kotlinx.serialization.Serializable

/** 登录名独立于公开显示名，普通类避免自动生成携带密码的字符串表示。 */
@Serializable
class Credentials(
    @NotBlank
    @Matches("[a-z][a-z0-9_]{2,31}")
    val login: String,
    val password: String,
)

/** 只向刷新接口提交一次性刷新凭证。 */
@Serializable
class RefreshGrant(
    @Length(min = 64, max = 64)
    @Matches("[0-9a-f]{64}")
    val refreshToken: String,
)
