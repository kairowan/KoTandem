package io.kotandem.offline.store

import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/**
 * Project Name: KoTandem
 * Class Name: IosKeychainCredentialStoreTest
 * Description: 在 iOS 钥匙串中验证独立服务与账号的凭证读写、覆盖和删除。
 */
class IosKeychainCredentialStoreTest {
    @Test
    fun isolatedItems(): Unit = runBlocking {
        checkCredentialStore(::IosKeychainCredentialStore)
    }
}
