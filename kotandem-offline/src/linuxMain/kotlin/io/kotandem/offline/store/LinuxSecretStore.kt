@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.offline.store

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.posix.RTLD_LOCAL
import platform.posix.RTLD_NOW
import platform.posix.dlopen
import platform.posix.dlsym

private typealias Pointer = COpaquePointer?
private val secrets by lazy { SecretFunctions() }

/** 动态加载 libsecret 和其 GLib 依赖，未启用时不要求安装桌面库。 */
private class SecretFunctions {
    private val lib = dlopen("libsecret-1.so.0", RTLD_LOCAL or RTLD_NOW)
        ?: throw UnsupportedOperationException("Secret Service unavailable")

    fun symbol(name: String): COpaquePointer = dlsym(lib, name)
        ?: throw UnsupportedOperationException("Secret Service unavailable")

    val table = symbol("g_hash_table_new").reinterpret<CFunction<(Pointer, Pointer) -> Pointer>>()
    val insert = symbol("g_hash_table_insert").reinterpret<CFunction<(Pointer, Pointer, Pointer) -> Int>>()
    val release = symbol("g_hash_table_unref").reinterpret<CFunction<(Pointer) -> Unit>>()
    val freeError = symbol("g_error_free").reinterpret<CFunction<(Pointer) -> Unit>>()
    val free = symbol("secret_password_free").reinterpret<CFunction<(Pointer) -> Unit>>()
    val get = symbol("secret_password_lookupv_sync")
        .reinterpret<CFunction<(Pointer, Pointer, Pointer, Pointer) -> CPointer<ByteVar>?>>()
    val put = symbol("secret_password_storev_sync")
        .reinterpret<CFunction<(Pointer, Pointer, Pointer, Pointer, Pointer, Pointer, Pointer) -> Int>>()
    val remove = symbol("secret_password_clearv_sync")
        .reinterpret<CFunction<(Pointer, Pointer, Pointer, Pointer) -> Int>>()
}

/** 通过 Secret Service 管理桌面凭证，秘密不进入命令参数和文件。 */
class LinuxSecretStore(private val service: String) : SecureCredentialStore {
    init {
        require(service.isNotBlank() && '\u0000' !in service)
    }

    private suspend fun <T> access(account: String, action: (COpaquePointer, COpaquePointer) -> T): T =
        withContext(Dispatchers.IO) {
            require(account.isNotBlank() && '\u0000' !in account)
            memScoped {
                val error = alloc<COpaquePointerVar>()
                error.value = null
                val table = checkNotNull(secrets.table(secrets.symbol("g_str_hash"), secrets.symbol("g_str_equal")))
                try {
                    secrets.insert(table, "kotandem-service".cstr.ptr, service.cstr.ptr)
                    secrets.insert(table, "kotandem-account".cstr.ptr, account.cstr.ptr)
                    val result = action(table, error.ptr)
                    check(error.value == null) { "Secret Service error" }
                    result
                } finally {
                    error.value?.let { secrets.freeError(it) }
                    secrets.release(table)
                }
            }
        }

    override suspend fun get(account: String): String? = access(account) { table, error ->
        val value = secrets.get(null, table, null, error) ?: return@access null
        try {
            value.toKString().hexToByteArray().decodeToString(throwOnInvalidSequence = true)
        } finally {
            secrets.free(value)
        }
    }

    override suspend fun put(account: String, credential: String) {
        require(credential.isNotBlank())
        val stored = access(account) { table, error ->
            memScoped {
                val value = credential.encodeToByteArray().toHexString()
                secrets.put(null, table, null, service.cstr.ptr, value.cstr.ptr, null, error)
            }
        }
        check(stored != 0) { "Secret Service error" }
    }

    override suspend fun remove(account: String): Boolean = access(account) { table, error ->
        secrets.remove(null, table, null, error) != 0
    }
}
