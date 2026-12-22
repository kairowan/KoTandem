package io.kotandem.client.transport

import io.kotandem.contract.error.BusinessFailure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.validation.FieldViolation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Project Name: KoTandem
 * Class Name: ServerFailureTest
 * Description: 验证客户端从服务端错误体恢复框架错误或自定义业务错误的规则。
 */
class ServerFailureTest {
    @Test
    fun mapsKnownFrameworkCodesWithValidationFields() {
        val fields = listOf(FieldViolation("email", "invalid"))
        val failure = assertIs<RpcFailure>(serverFailure("invalid_request", 400, fields))
        assertEquals(RpcError.INVALID_REQUEST, failure.error)
        assertEquals(fields, failure.fields)
        assertEquals(RpcError.UNKNOWN, assertIs<RpcFailure>(serverFailure("invalid_request", 500)).error)
    }

    @Test
    fun preservesUnknownBusinessErrorCodeAndFields() {
        val fields = listOf(FieldViolation("id", "missing"))
        val failure = assertIs<BusinessFailure>(serverFailure("order_not_found", 404, fields))
        assertEquals("order_not_found", failure.code)
        assertEquals(404, failure.status)
        assertEquals(fields, failure.fields)
        assertEquals(RpcError.UNKNOWN, assertIs<RpcFailure>(serverFailure("Not Valid!", 500)).error)
    }
}
