package io.kotandem.app.client.repository

import io.kotandem.app.client.proxy.RemoteUserApi
import io.kotandem.client.transport.IdempotentRpcClient
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.feature.user.contract.api.observeUserMethod
import io.kotandem.feature.user.contract.api.updateVersionedMethod
import io.kotandem.feature.user.contract.request.ObserveUser
import io.kotandem.offline.store.LocalStore

/** 客户端连接与本地数据库的生命周期由宿主管理，每个账号只创建一个仓储。 */
fun KoTandemClient.offlineProfiles(
    store: LocalStore,
    endpoint: String,
    accounts: Boolean,
    subject: String,
): OfflineProfiles = boundProfiles(store, endpoint, accounts, subject, null, null)

internal fun KoTandemClient.boundProfiles(
    store: LocalStore,
    endpoint: String,
    accounts: Boolean,
    subject: String,
    access: RememberedAccess?,
    sessionId: String?,
): OfflineProfiles {
    val connection = this
    // 仅重试只读快照或携带原始幂等键的单次写入。UI 回调、队列操作和订阅收集均不重放。
    suspend fun <T> request(call: suspend () -> T): T =
        if (access == null) call() else access.runRetryable(sessionId) { _, _ -> call() }

    return OfflineProfiles(
        store, endpoint, accounts, subject,
        fetch = { request { RemoteUserApi(connection).snapshotUser(subject) } },
        rename = { input, key, version ->
            request {
                val client = IdempotentRpcClient(connection, updateVersionedMethod, key)
                RemoteUserApi(client).updateVersioned(subject, input, version)
            }
        },
        subscribe = { cursor -> connection.observeChanges(observeUserMethod, ObserveUser(subject), cursor) },
    )
}
