package io.kotandem.app.backend.authentication

import io.kotandem.auth.authentication.AuthService
import io.kotandem.auth.authentication.IssuedSession
import io.kotandem.core.context.Principal
import io.kotandem.feature.user.contract.api.AccountApi
import io.kotandem.feature.user.contract.api.SessionApi
import io.kotandem.feature.user.contract.dto.SessionTokens
import io.kotandem.feature.user.contract.request.Credentials
import io.kotandem.feature.user.contract.request.RefreshGrant

/** 公开接口仅转交登录凭证，将敏感返回值限制在成功登录和刷新响应中。 */
internal class AccountEndpoints(private val auth: AuthService) : AccountApi {
    override suspend fun register(credentials: Credentials): Boolean {
        auth.register(credentials.login, credentials.password)
        return true
    }

    override suspend fun login(credentials: Credentials): SessionTokens =
        auth.login(credentials.login, credentials.password).tokens()

    override suspend fun refresh(grant: RefreshGrant): SessionTokens = auth.refresh(grant.refreshToken).tokens()

    private fun IssuedSession.tokens(): SessionTokens = SessionTokens(subject, access, refresh)
}

/** 将认证后的请求身份传给会话操作，不接受由客户端指定的调用者。 */
internal class SessionEndpoints(private val auth: AuthService, private val actor: Principal) : SessionApi {
    override suspend fun logout(): Boolean {
        auth.logout(actor)
        return true
    }

    override suspend fun revokeSessions(userId: String): Int = auth.revokeSessions(actor, userId)
}
