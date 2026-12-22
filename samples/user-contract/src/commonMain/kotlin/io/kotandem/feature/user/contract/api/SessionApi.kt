package io.kotandem.feature.user.contract.api

import io.kotandem.contract.codec.RpcMethod
import io.kotandem.contract.authorization.RequireRole

/**
 * Project Name: KoTandem
 * Class Name: SessionApi
 * Description: 通过已认证的访问令牌结束当前会话，或由管理员撤销指定用户的全部会话。
 */
interface SessionApi {
    /** 结束发起请求的当前会话。 */
    @RpcMethod("v1.auth.logout")
    suspend fun logout(): Boolean

    /** 仅管理员可调用，返回撤销的会话数量。 */
    @RpcMethod("v1.auth.revoke")
    @RequireRole("admin")
    suspend fun revokeSessions(userId: String): Int
}
