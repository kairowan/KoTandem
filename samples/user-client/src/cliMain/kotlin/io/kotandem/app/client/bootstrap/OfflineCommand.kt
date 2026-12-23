package io.kotandem.app.client.bootstrap

import io.kotandem.app.client.repository.offlineProfiles
import io.kotandem.app.client.repository.ProfileSync
import io.kotandem.app.client.repository.SqliteLocalStore
import io.kotandem.offline.store.LocalStore
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.offline.store.JsonFileLocalStore
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.flow.take
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.posix.fflush

/** --offline <file> <port> <command> [argument] 显式启用本机持久化，凭证只经连接传递。 */
@OptIn(ExperimentalForeignApi::class)
internal suspend fun executeOffline(
    connection: KoTandemClient,
    endpoint: String,
    accounts: Boolean,
    subject: String,
    args: Array<String>,
) {
    val store = if (args[1].endsWith(".sqlite")) SqliteLocalStore(args[1]) else null
    try {
        store?.initialize()
        executeProfiles(store ?: JsonFileLocalStore(args[1]), connection, endpoint, accounts, subject, args)
    } finally {
        store?.close()
    }
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun executeProfiles(
    store: LocalStore,
    connection: KoTandemClient,
    endpoint: String,
    accounts: Boolean,
    subject: String,
    args: Array<String>,
) {
    val profiles = connection.offlineProfiles(store, endpoint, accounts, subject)
    val argument = args.getOrNull(4)
    fun invalid(): Nothing = throw RpcFailure(RpcError.INVALID_REQUEST)
    when (args[3]) {
        "cached" -> {
            if (argument != null) invalid()
            val user = profiles.cached() ?: throw RpcFailure(RpcError.NOT_FOUND)
            println(responseJson.encodeToString(user))
        }
        "get", "flush" -> {
            if (argument != null) invalid()
            val user = if (args[3] == "get") profiles.get() else profiles.flush()
            println(responseJson.encodeToString(user))
        }
        "queue" -> {
            profiles.enqueue(argument ?: invalid())
            println("queued")
        }
        "status" -> {
            if (argument != null) invalid()
            val pending = profiles.outstanding()
            println(buildJsonArray {
                for (item in pending) add(buildJsonObject {
                    put("id", item.id)
                    put("attempts", item.attempts)
                    put("state", item.state.name)
                })
            })
        }
        "sync" -> {
            if (argument != null) invalid()
            val completed = kotlinx.coroutines.withTimeoutOrNull(120_000L) { ProfileSync(profiles).drain() }
            if (completed == null) throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
            println("synced")
        }
        "latest" -> {
            if (argument != null) invalid()
            println(responseJson.encodeToString(profiles.latest()))
        }
        "reapply" -> {
            val parts = argument?.split('@') ?: invalid()
            if (parts.size != 2 || parts[0].isBlank()) invalid()
            val version = parts[1].toLongOrNull()?.takeIf { it >= 0 } ?: invalid()
            if (!profiles.reapply(parts[0], version)) invalid()
            println("queued")
        }
        "discard" -> {
            if (!profiles.discardBlocked(argument ?: invalid())) invalid()
            println("discarded")
        }
        "watch" -> {
            val count = if (argument == null) Int.MAX_VALUE else argument.toIntOrNull()?.takeIf { it > 0 } ?: invalid()
            profiles.watch().take(count).collect {
                println(responseJson.encodeToString(it))
                fflush(null)
            }
        }
        else -> invalid()
    }
}
