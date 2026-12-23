package io.kotandem.app.client.bootstrap

import io.kotandem.offline.store.LinuxSecretStore
import io.kotandem.offline.store.SecureCredentialStore

/** Linux 桌面凭证依赖用户会话中的 Secret Service。 */
internal fun desktopCredentials(): SecureCredentialStore = LinuxSecretStore("io.kotandem.sample.user-client")
