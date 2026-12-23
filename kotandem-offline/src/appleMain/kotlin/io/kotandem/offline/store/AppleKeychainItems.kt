@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.offline.store

import kotlinx.cinterop.CPointerVarOf
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRetain
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecDuplicateItem
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecReturnData
import platform.Security.kSecValueData

/**
 * Project Name: KoTandem
 * Class Name: AppleKeychainItems
 * Description: 共享通用密码条目的匹配、读写与引用释放，由平台限定钥匙串范围和可访问性。
 */
internal abstract class AppleKeychainItems<C>(private val service: String) : SecureCredentialStore {
    init {
        requireOfflineIdentifier(service, "service")
    }

    abstract suspend fun <T> select(action: (C) -> T): T
    abstract fun configure(query: CFMutableDictionaryRef, chain: C, adding: Boolean)

    private suspend fun <T> withKeychain(account: String, action: (C) -> T): T {
        requireOfflineIdentifier(account, "account")
        return withContext(Dispatchers.Default) { select(action) }
    }

    private fun <T> attributes(account: String, chain: C, action: (CFMutableDictionaryRef) -> T): T =
        dictionary { query ->
            identify(query, account)
            configure(query, chain, false)
            action(query)
        }

    override suspend fun get(account: String): String? = withKeychain(account) { chain ->
        attributes(account, chain) { query ->
            CFDictionarySetValue(query, kSecReturnData, kCFBooleanTrue)
            memScoped {
                val result = alloc<CPointerVarOf<CFTypeRef>>()
                val status = SecItemCopyMatching(query, result.ptr)
                if (status == errSecItemNotFound) return@memScoped null
                checkKeychainStatus(status)
                val data: CFDataRef = result.value?.reinterpret() ?: error(KEYCHAIN_FAILED)
                try {
                    val size = CFDataGetLength(data)
                    check(size in 1..Int.MAX_VALUE.toLong()) { KEYCHAIN_FAILED }
                    val bytes = checkNotNull(CFDataGetBytePtr(data)).readBytes(size.toInt())
                    try {
                        bytes.decodeToString(throwOnInvalidSequence = true)
                    } finally {
                        bytes.fill(0)
                    }
                } finally {
                    CFRelease(data)
                }
            }
        }
    }

    override suspend fun put(account: String, credential: String) {
        require(credential.isNotBlank()) { "Missing credential" }
        withKeychain(account) { chain ->
            val bytes = credential.encodeToByteArray(throwOnInvalidSequence = true)
            val data = try {
                bytes.usePinned { CFDataCreate(null, it.addressOf(0).reinterpret(), bytes.size.toLong()) } ?: error(KEYCHAIN_FAILED)
            } finally {
                bytes.fill(0)
            }
            try {
                val status = dictionary { add ->
                    identify(add, account)
                    configure(add, chain, true)
                    CFDictionarySetValue(add, kSecValueData, data)
                    SecItemAdd(add, null)
                }
                if (status == errSecDuplicateItem) {
                    attributes(account, chain) { query ->
                        dictionary { changes ->
                            CFDictionarySetValue(changes, kSecValueData, data)
                            checkKeychainStatus(SecItemUpdate(query, changes))
                        }
                    }
                } else checkKeychainStatus(status)
            } finally {
                CFRelease(data)
            }
        }
    }

    override suspend fun remove(account: String): Boolean = withKeychain(account) { chain ->
        val status = attributes(account, chain) { SecItemDelete(it) }
        if (status == errSecItemNotFound) false else {
            checkKeychainStatus(status)
            true
        }
    }

    private fun identify(query: CFMutableDictionaryRef, account: String) {
        CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword)
        for ((key, value) in listOf(kSecAttrService to service, kSecAttrAccount to account)) {
            val text = CFBridgingRetain(value) ?: error(KEYCHAIN_FAILED)
            CFDictionarySetValue(query, key, text)
            CFRelease(text)
        }
    }
}

internal const val KEYCHAIN_FAILED = "Keychain operation failed"

internal fun checkKeychainStatus(status: Int) {
    check(status == errSecSuccess) { KEYCHAIN_FAILED }
}

private fun <T> dictionary(action: (CFMutableDictionaryRef) -> T): T {
    val values = CFDictionaryCreateMutable(
        null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr,
    ) ?: error(KEYCHAIN_FAILED)
    try {
        return action(values)
    } finally {
        CFRelease(values)
    }
}
