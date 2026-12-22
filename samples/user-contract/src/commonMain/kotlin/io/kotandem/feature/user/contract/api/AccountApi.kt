package io.kotandem.feature.user.contract.api

import io.kotandem.contract.codec.RpcMethod
import io.kotandem.contract.codec.Anonymous
import io.kotandem.feature.user.contract.dto.SessionTokens
import io.kotandem.feature.user.contract.request.Credentials
import io.kotandem.feature.user.contract.request.RefreshGrant

/**
 * Project Name: KoTandem
 * Class Name: AccountApi
 * Description: 公开账号入口，只接收凭证，身份和角色由服务端决定。
 */
interface AccountApi {
    /** 已存在和新建账号统一返回已受理，重复注册不替换密码。 */
    @RpcMethod("v1.auth.register")
    @Anonymous
    suspend fun register(credentials: Credentials): Boolean

    /** 校验密码并签发独立会话。 */
    @RpcMethod("v1.auth.login")
    @Anonymous
    suspend fun login(credentials: Credentials): SessionTokens

    /** 轮换两种令牌，重复提交已用刷新令牌会撤销该会话。 */
    @RpcMethod("v1.auth.refresh")
    @Anonymous
    suspend fun refresh(grant: RefreshGrant): SessionTokens
}
