@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.offline.store

import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleWhenUnlockedThisDeviceOnly

/** iOS 应用钥匙串凭证，按服务和账号隔离。 */
class IosKeychainCredentialStore(service: String) : SecureCredentialStore by MobileItems(service)

/** 仅在本机解锁时读取，不随备份迁移到其他设备。 */
private class MobileItems(service: String) : AppleKeychainItems<Unit>(service) {
    override suspend fun <T> select(action: (Unit) -> T): T = action(Unit)

    override fun configure(query: CFMutableDictionaryRef, chain: Unit, adding: Boolean) {
        if (adding) CFDictionarySetValue(query, kSecAttrAccessible, kSecAttrAccessibleWhenUnlockedThisDeviceOnly)
    }
}
