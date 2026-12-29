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
 * Description: 验证 @name@ 服务端基于仓储接口的增删改查流转与非法输入拒绝行为。
 */
class @Name@ServiceTest {
    @Test
    fun savesUpdatesAndDeletesRecords() = runTest {
        val service = @Name@Service()
        assertEquals(RpcError.NOT_FOUND, assertFailsWith<RpcFailure> { service.get@Name@("item-1") }.error)
        assertEquals(@Name@Dto(id = "item-1", name = "First"), service.save@Name@("item-1", "First"))
        assertEquals(@Name@Dto(id = "item-1", name = "First"), service.get@Name@("item-1"))
        assertEquals(@Name@Dto(id = "item-1", name = "Updated"), service.save@Name@("item-1", "Updated"))
        assertEquals(@Name@Dto(id = "item-1", name = "Updated"), service.delete@Name@("item-1"))
        assertEquals(RpcError.NOT_FOUND, assertFailsWith<RpcFailure> { service.get@Name@("item-1") }.error)
    }

    @Test
    fun invalidWritesDoNotReplaceExistingRecords() = runTest {
        val service = @Name@Service()
        val original = service.save@Name@("item-1", "First")
        for (name in listOf(" ", "a\nb", "a".repeat(129))) {
            val failure = assertFailsWith<RpcFailure> { service.save@Name@(original.id, name) }
            assertEquals(RpcError.INVALID_REQUEST, failure.error)
            assertEquals(listOf("name"), failure.fields.map { it.field })
        }
        assertEquals(original, service.get@Name@(original.id))
        assertEquals(RpcError.INVALID_REQUEST, assertFailsWith<RpcFailure> { service.get@Name@(" ") }.error)
    }
}
