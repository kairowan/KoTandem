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
): OfflineProfiles {
    val connection = this
    return OfflineProfiles(
        store, endpoint, accounts, subject,
        fetch = { RemoteUserApi(connection).snapshotUser(subject) },
        rename = { request, key, version ->
            RemoteUserApi(IdempotentRpcClient(connection, updateVersionedMethod, key)).updateVersioned(subject, request, version)
        },
        subscribe = { cursor -> connection.observeChanges(observeUserMethod, ObserveUser(subject), cursor) },
    )
}
