package io.kotandem.app.client.bootstrap

import io.kotandem.app.client.repository.RememberedAccess
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.isatty

/** --keychain <绝对文件路径> <端口> <命令> [参数] 仅登录时从管道读取密码。 */
@OptIn(ExperimentalForeignApi::class)
internal suspend fun executeKeychain(endpoint: String, login: String, args: Array<String>) {
    val access = RememberedAccess(desktopCredentials(), endpoint, login, args[1])
    val command = args[3]
    if (command in setOf("login", "logout", "forget") && args.size != 4) throw RpcFailure(RpcError.INVALID_REQUEST)
    when (command) {
        "login" -> {
            if (isatty(0) != 0) throw RpcFailure(RpcError.INVALID_REQUEST)
            access.login(readln())
            println("authenticated")
        }
        "forget" -> {
            access.forget()
            println("forgotten")
        }
        "logout" -> {
            access.logout()
            println("logged_out")
        }
        else -> access.run { subject, token ->
            KoTandemClient(endpoint) { token }.use { connection ->
                executeOffline(connection, endpoint, true, subject, args)
            }
        }
    }
}
