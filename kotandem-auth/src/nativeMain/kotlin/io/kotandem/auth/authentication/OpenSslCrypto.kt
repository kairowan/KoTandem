@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package io.kotandem.auth.authentication

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.invoke
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.posix.RTLD_LOCAL
import platform.posix.RTLD_NOW
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.getenv
import kotlin.native.OsFamily
import kotlin.native.Platform

private typealias Bytes = CPointer<ByteVar>
private const val FORMAT = "scrypt-32768-8-3"
private val encoding = Regex("$FORMAT:([0-9a-f]{32}):([0-9a-f]{64})")

/**
 * Project Name: KoTandem
 * Class Name: OpenSslCrypto
 * Description: 通过 OpenSSL 3 的 libcrypto 生成随机令牌、派生密码散列并执行恒定时间比较。
 */
object OpenSslCrypto : AuthCrypto {
    private val library = run {
        val path = getenv("KOTANDEM_LIBCRYPTO")?.toKString()
        require(path == null || path.startsWith('/')) { "KOTANDEM_LIBCRYPTO must be absolute" }
        val default = if (Platform.osFamily == OsFamily.MACOSX) {
            "/opt/homebrew/opt/openssl@3/lib/libcrypto.3.dylib"
        } else "libcrypto.so.3"
        dlopen(path ?: default, RTLD_NOW or RTLD_LOCAL) ?: error("Cannot load libcrypto 3")
    }

    private fun symbol(name: String) = dlsym(library, name) ?: error("Missing libcrypto symbol: $name")
    private val rand = symbol("RAND_bytes").reinterpret<CFunction<(Bytes, Int) -> Int>>()
    private val sha256 = symbol("SHA256").reinterpret<CFunction<(Bytes, ULong, Bytes) -> Bytes?>>()
    private val compare = symbol("CRYPTO_memcmp").reinterpret<CFunction<(Bytes, Bytes, ULong) -> Int>>()
    private val scrypt = symbol("EVP_PBE_scrypt").reinterpret<CFunction<(
        Bytes, ULong, Bytes, ULong, ULong, ULong, ULong, ULong, Bytes, ULong,
    ) -> Int>>()

    private fun randomBytes(length: Int): ByteArray = ByteArray(length).also { bytes ->
        bytes.usePinned { check(rand(it.addressOf(0), length) == 1) { "Random source unavailable" } }
    }

    override fun random(): String = randomBytes(32).toHexString()

    override fun digest(token: String): String {
        val input = token.encodeToByteArray()
        val result = ByteArray(32)
        input.usePinned { src ->
            result.usePinned { dst ->
                checkNotNull(sha256(src.addressOf(0), input.size.toULong(), dst.addressOf(0)))
            }
        }
        return result.toHexString()
    }

    override suspend fun hash(password: String): String = withContext(Dispatchers.Default) {
        val salt = randomBytes(16)
        "$FORMAT:${salt.toHexString()}:${derive(password, salt).toHexString()}"
    }

    override suspend fun verify(password: String, encoded: String?): Boolean = withContext(Dispatchers.Default) {
        val parts = encoded?.let { encoding.matchEntire(it)?.groupValues }
        val salt = parts?.get(1)?.hexToByteArray() ?: ByteArray(16)
        val expected = parts?.get(2)?.hexToByteArray() ?: ByteArray(32)
        val actual = derive(password, salt)
        val same = actual.usePinned { a ->
            expected.usePinned { b -> compare(a.addressOf(0), b.addressOf(0), 32uL) == 0 }
        }
        same && parts != null
    }

    private fun derive(password: String, salt: ByteArray): ByteArray {
        val input = password.encodeToByteArray(throwOnInvalidSequence = true)
        val output = ByteArray(32)
        try {
            input.usePinned { pass ->
                salt.usePinned { nonce ->
                    output.usePinned { key ->
                        val ok = scrypt(
                            pass.addressOf(0), input.size.toULong(), nonce.addressOf(0), salt.size.toULong(),
                            32768uL, 8uL, 3uL, 67108864uL, key.addressOf(0), 32uL,
                        )
                        check(ok == 1) { "Password derivation failed" }
                    }
                }
            }
            return output
        } finally {
            input.fill(0)
        }
    }
}
