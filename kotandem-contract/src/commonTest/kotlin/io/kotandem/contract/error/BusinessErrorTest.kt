package io.kotandem.contract.error

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Project Name: KoTandem
 * Class Name: BusinessErrorTest
 * Description: 验证业务错误登记时的重复、冲突、状态和非法编码校验。
 */
class BusinessErrorTest {
    /**
     * Project Name: KoTandem
     * Class Name: OrderError
     * Description: 测试用订单业务错误枚举。
     */
    private enum class OrderError(override val code: String, override val status: Int) : BusinessError {
        MISSING("order_missing", 404),
        STOCK("stock_insufficient", 409),
    }

    @Test
    fun registryIndexesCodesAndRejectsConflicts() {
        val registry = BusinessErrorRegistry(OrderError.entries)
        assertEquals(OrderError.MISSING, registry.errorFor("order_missing"))
        assertNull(registry.errorFor("unknown"))
        assertEquals(listOf("order_missing", "stock_insufficient"), registry.codes())
        assertFailsWith<IllegalArgumentException> { BusinessErrorRegistry(listOf(OrderError.MISSING, OrderError.MISSING)) }
        assertFailsWith<IllegalArgumentException> {
            BusinessErrorRegistry(listOf(object : BusinessError {
                override val code: String = RpcError.CONFLICT.code
            }))
        }
        assertFailsWith<IllegalArgumentException> {
            BusinessErrorRegistry(listOf(object : BusinessError {
                override val code: String = "Bad Code"
            }))
        }
        assertFailsWith<IllegalArgumentException> {
            BusinessErrorRegistry(listOf(object : BusinessError {
                override val code: String = "bad_status"
                override val status: Int = 200
            }))
        }
    }

    @Test
    fun exceptionAndRemoteFailureValidateTheirPublicShape() {
        assertEquals("order_missing", BusinessException(OrderError.MISSING).code)
        assertEquals(404, BusinessException(OrderError.MISSING).businessError.status)
        assertEquals(404, BusinessFailure("order_missing", 404).status)
        assertFailsWith<IllegalArgumentException> { BusinessException(object : BusinessError {
            override val code: String = "Bad Code"
        }) }
    }
}
