package @pkg@.server.service

import @pkg@.contract.dto.@Name@Dto
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: @Name@ServiceTest
 * Description: 验证 @name@ 服务端实现桩的正常响应与输入边界拒绝行为。
 */
class @Name@ServiceTest {
    @Test
    fun returnsEchoAndRejectsBlankId() = runTest {
        val service = @Name@Service()
        assertEquals(@Name@Dto(id = "item-1", name = "item-1"), service.get@Name@("item-1"))
        val failure = assertFailsWith<RpcFailure> { service.get@Name@(" ") }
        assertEquals(RpcError.INVALID_REQUEST, failure.error)
    }
}
