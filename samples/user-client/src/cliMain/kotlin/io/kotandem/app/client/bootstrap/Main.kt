package io.kotandem.app.client.bootstrap

import io.kotandem.app.client.proxy.RemoteAccountApi
import io.kotandem.app.client.proxy.RemoteSessionApi
import io.kotandem.app.client.proxy.RemoteUserApi
import io.kotandem.app.client.proxy.RemoteUserUpdates
import io.kotandem.client.session.ClientSession
import io.kotandem.client.session.SessionCredentials
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.config.source.clientEndpoint
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.KoTandemException
import io.kotandem.feature.user.contract.dto.SessionTokens
import io.kotandem.feature.user.contract.request.Credentials
import io.kotandem.feature.user.contract.request.RefreshGrant
import io.kotandem.feature.user.contract.request.UpdateUserRequest
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.io.IOException
import kotlin.system.exitProcess
import platform.posix.fflush
import platform.posix.getenv
import platform.posix.isatty
import platform.posix.umask

/** 注册账号或读取、更新自身资料。账号模式从管道取得一行密码，响应不输出令牌。 */
@OptIn(ExperimentalForeignApi::class)
fun main(args: Array<String>) {
    val keychain = args.firstOrNull() == "--keychain"
    val offline = keychain || args.firstOrNull() == "--offline"
    if (offline) {
        if (args.size !in 4..5 || args[1].isBlank()) {
            println("invalid_request")
            exitProcess(1)
        }
        // 桌面 CLI 独占进程，限制新文件及同目录临时文件的访问权限。
        umask(63.convert())
    }
    val register = args.firstOrNull() == "--register"
    val watch = args.firstOrNull() == "--watch"
    require(offline || args.size <= if (watch) 3 else 2) {
        "Usage: [port] [new-name] or --register [port] or --watch [port] [count] or (--offline | --keychain) file port command [arg]"
    }
    val portIndex = when {
        offline -> 2
        register || watch -> 1
        else -> 0
    }
    val endpoint = clientEndpoint(args.getOrNull(portIndex))
    val count = if (watch && args.size == 3) args[2].toInt() else Int.MAX_VALUE
    require(count > 0)
    val demoToken = getenv("KOTANDEM_TOKEN")?.toKString()
    val login = getenv("KOTANDEM_LOGIN")?.toKString()
    if (keychain && (login == null || demoToken != null || !args[1].startsWith('/'))) {
        println("invalid_request")
        exitProcess(1)
    }
    require((login == null) != (demoToken == null)) { "Set exactly one of KOTANDEM_LOGIN and KOTANDEM_TOKEN" }
    require(!register || login != null) { "Registration requires KOTANDEM_LOGIN" }
    suspend fun runCommand(connection: KoTandemClient, subject: String) {
        if (offline) executeOffline(connection, endpoint, login != null, subject, args)
        else execute(connection, subject, watch, count, args.getOrNull(1))
    }
    try {
        val lock = if (offline) lockOfflineFile(args[1]) else null
        lock.use {
            runBlocking {
                if (keychain) return@runBlocking executeKeychain(endpoint, checkNotNull(login), args)
                KoTandemClient(endpoint) { demoToken }.use { connection ->
                    if (login == null) {
                        runCommand(connection, "10001")
                        return@use
                    }
                    require(isatty(0) == 0) { "Read the password from a pipe" }
                    val credentials = Credentials(login, readln())
                    val accounts = RemoteAccountApi(connection)
                    if (register) {
                        accounts.register(credentials)
                        println("accepted")
                        return@use
                    }
                    val initial = accounts.login(credentials).credentials()
                    val session = ClientSession(initial) { accounts.refresh(RefreshGrant(it)).credentials() }
                    KoTandemClient(endpoint, session).use { authenticated ->
                        var failure: Throwable? = null
                        try {
                            runCommand(authenticated, initial.subject)
                        } catch (error: Throwable) {
                            failure = error
                            throw error
                        } finally {
                            try {
                                RemoteSessionApi(authenticated).logout()
                            } catch (error: Throwable) {
                                if (failure == null) throw error
                                failure.addSuppressed(error)
                            } finally {
                                session.clear()
                            }
                        }
                    }
                }
            }
        }
    } catch (failure: KoTandemException) {
        println(failure.code)
        exitProcess(1)
    } catch (error: io.kotandem.offline.queue.QueueCapacityExceeded) {
        println("queue_full")
        exitProcess(1)
    } catch (error: UnsupportedOperationException) {
        if (!keychain) throw error
        println("keychain_unavailable")
        exitProcess(1)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        when {
            offline -> println("offline_error")
            error is IOException -> println("network_error")
            else -> throw error
        }
        exitProcess(1)
    }
}

private fun SessionTokens.credentials(): SessionCredentials = SessionCredentials(userId, accessToken, refreshToken)

@OptIn(ExperimentalForeignApi::class)
private suspend fun execute(connection: KoTandemClient, subject: String, watch: Boolean, count: Int, name: String?) {
    if (watch) {
        RemoteUserUpdates(connection).observeUser(subject).take(count).collect { user ->
            println(responseJson.encodeToString(user))
            fflush(null)
        }
        return
    }
    val api = RemoteUserApi(connection)
    val result = if (name != null) api.updateUser(subject, UpdateUserRequest(name)) else api.getUser(subject)
    println(responseJson.encodeToString(result))
}
