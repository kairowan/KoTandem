package io.kotandem.auth.authorization

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal

/** 在调用受限操作前核对服务端授予的角色，缺少角色时统一拒绝。 */
fun Principal.requireRole(role: String): Unit {
    if (!hasRole(role)) throw RpcFailure(RpcError.FORBIDDEN)
}
