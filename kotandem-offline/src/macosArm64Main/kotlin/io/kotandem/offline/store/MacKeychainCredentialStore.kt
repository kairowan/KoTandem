@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.offline.store

import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.CoreFoundation.CFArrayAppendValue
import platform.CoreFoundation.CFArrayCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFTypeArrayCallBacks
import platform.Security.SecKeychainCopyDefault
import platform.Security.SecKeychainOpen
import platform.Security.SecKeychainRef
import platform.Security.SecKeychainRefVar
import platform.Security.kSecMatchSearchList
import platform.Security.kSecUseKeychain

/**
 * Project Name: KoTandem
 * Class Name: MacKeychainCredentialStore
 * Description: 将桌面应用的 UTF-8 凭证以服务和账号为键保存在 macOS 默认钥匙串。
 *
 * 默认选择当前用户的默认钥匙串。[keychainPath] 可指定已存在的独立钥匙串绝对路径。
 * 只把条目不存在视为未保存。系统拒绝访问或存储失败时抛出固定错误，禁止回退到明文文件。
 */
class MacKeychainCredentialStore(
    service: String,
    keychainPath: String? = null,
) : SecureCredentialStore by DesktopItems(service, keychainPath)

/** 在显式选择的同一个钥匙串内添加和查找。 */
private class DesktopItems(service: String, private val keychainPath: String?) : AppleKeychainItems<SecKeychainRef>(service) {
    init {
        require(keychainPath == null || (keychainPath.startsWith('/') && '\u0000' !in keychainPath))
    }

    override suspend fun <T> select(action: (SecKeychainRef) -> T): T = memScoped {
        val selected = alloc<SecKeychainRefVar>()
        val status = if (keychainPath == null) SecKeychainCopyDefault(selected.ptr)
        else SecKeychainOpen(keychainPath, selected.ptr)
        checkKeychainStatus(status)
        val chain = selected.value ?: error(KEYCHAIN_FAILED)
        try {
            action(chain)
        } finally {
            CFRelease(chain)
        }
    }

    override fun configure(query: CFMutableDictionaryRef, chain: SecKeychainRef, adding: Boolean) {
        if (adding) {
            CFDictionarySetValue(query, kSecUseKeychain, chain)
            return
        }
        val list = CFArrayCreateMutable(null, 1, kCFTypeArrayCallBacks.ptr) ?: error(KEYCHAIN_FAILED)
        try {
            CFArrayAppendValue(list, chain)
            CFDictionarySetValue(query, kSecMatchSearchList, list)
        } finally {
            CFRelease(list)
        }
    }
}
