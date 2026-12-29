package @pkg@.client.sdk

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: @Name@ClientTest
 * Description: 验证 @name@ 共享客户端在发起网络请求前拒绝非法编号。
 */
class @Name@ClientTest {
    @Test
    fun rejectsInvalidIdsBeforeRequestingCredentials() = runTest {
        @Name@Client("http://127.0.0.1:1") { error("Unexpected network access") }.use { client ->
            for (id in listOf(" ", "a\nb", "a".repeat(65))) {
                val failure = assertFailsWith<RpcFailure> { client.get@Name@(id) }
                assertEquals(RpcError.INVALID_REQUEST, failure.error)
            }
        }
    }
}
