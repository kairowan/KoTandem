package io.kotandem.app.client.bootstrap

import io.kotandem.config.source.environmentValue
import io.kotandem.offline.store.MacKeychainCredentialStore
import io.kotandem.offline.store.SecureCredentialStore

/** 固定应用服务名，只有显式启用钥匙串的命令会访问此存储。 */
internal fun desktopCredentials(): SecureCredentialStore = MacKeychainCredentialStore(
    "io.kotandem.sample.user-client",
    environmentValue("KOTANDEM_CLIENT_KEYCHAIN"),
)
