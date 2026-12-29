package @pkg@.client.sdk

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertNotNull

/**
 * Project Name: KoTandem
 * Class Name: GreetingClientTest
 * Description: 验证 KMP 共享客户端门面可在公共测试源集中构造并安全关闭。
 */
class GreetingClientTest {
    @Test
    fun createsAndClosesClient() = runTest {
        val client = GreetingClient("http://127.0.0.1:@port@") { null }
        assertNotNull(client)
        client.close()
    }
}
