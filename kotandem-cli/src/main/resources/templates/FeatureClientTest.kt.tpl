package @pkg@.client.sdk

import @pkg@.contract.dto.@Name@Dto
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Project Name: KoTandem
 * Class Name: @Name@ClientTest
 * Description: 验证 @name@ 共享客户端门面的创建、释放与 DTO 数据结构。
 */
class @Name@ClientTest {
    @Test
    fun clientConstructsAndClosesCleanly() {
        val client = @Name@Client("http://127.0.0.1:1") { null }
        val sample = @Name@Dto(id = "sample-1", name = "Sample")
        assertEquals("sample-1", sample.id)
        client.close()
    }
}
