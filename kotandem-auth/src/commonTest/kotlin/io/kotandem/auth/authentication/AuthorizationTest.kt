package io.kotandem.auth.authentication

import io.kotandem.auth.authorization.requireRole
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: AuthorizationTest
 * Description: 验证服务端角色快照不可被后续集合修改影响，缺少授权的请求默认拒绝。
 */
class AuthorizationTest {
    @Test
    fun rolesAreCopiedAndRequiredExplicitly() {
        val roles = mutableSetOf("user")
        val principal = Principal("1", roles = roles)
        roles.add("admin")
        principal.requireRole("user")
        val error = assertFailsWith<RpcFailure> { principal.requireRole("admin") }
        assertEquals(RpcError.FORBIDDEN, error.error)
        assertFailsWith<RpcFailure> { Principal("admin").requireRole("admin") }
    }
}
