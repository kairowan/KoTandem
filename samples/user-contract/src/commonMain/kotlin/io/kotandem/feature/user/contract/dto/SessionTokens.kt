package io.kotandem.feature.user.contract.dto

import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: SessionTokens
 * Description: 仅在登录和刷新成功时交付当前用户标识和一对凭证，禁止写入日志。
 */
@Serializable
class SessionTokens(val userId: String, val accessToken: String, val refreshToken: String)
