package io.kotandem.offline.room.store

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.kotandem.offline.store.SecureCredentialStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Project Name: KoTandem
 * Class Name: AndroidCredentialStore
 * Description: 使用 Android Keystore 中的应用密钥保护独立凭证文件，绑定服务和账号，拒绝损坏的密文。
 */
class AndroidCredentialStore(context: Context, service: String) : SecureCredentialStore {
    private val alias = "io.kotandem.offline." + service.also { require(it.isNotBlank()) }
    private val prefs = context.applicationContext.getSharedPreferences("kotandem_credentials", Context.MODE_PRIVATE)

    private fun key(create: Boolean): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keys.getKey(alias, null)?.let { return it as SecretKey }
        check(create) { "Credential key unavailable" }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private suspend fun <T> access(account: String, block: (String) -> T): T = withContext(Dispatchers.IO) {
        require(account.isNotBlank())
        val name = Base64.encodeToString("${alias.length}:$alias:$account".encodeToByteArray(), Base64.NO_WRAP)
        credentialLock.withLock { block(name) }
    }

    override suspend fun put(account: String, credential: String) = access(account) { name ->
        require(credential.isNotBlank())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(name.encodeToByteArray())
        check(cipher.iv.size == 12)
        val bytes = credential.encodeToByteArray()
        try {
            val value = Base64.encodeToString(cipher.iv + cipher.doFinal(bytes), Base64.NO_WRAP)
            check(prefs.edit().putString(name, value).commit())
        } finally {
            bytes.fill(0)
        }
    }

    override suspend fun get(account: String): String? = access(account) { name ->
        val stored = prefs.getString(name, null) ?: return@access null
        val data = Base64.decode(stored, Base64.NO_WRAP)
        check(data.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(name.encodeToByteArray())
        val bytes = cipher.doFinal(data, 12, data.size - 12)
        try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } finally {
            bytes.fill(0)
        }
    }

    override suspend fun remove(account: String): Boolean = access(account) { name ->
        val present = prefs.contains(name)
        check(prefs.edit().remove(name).commit())
        present
    }
}

private val credentialLock = Mutex()
