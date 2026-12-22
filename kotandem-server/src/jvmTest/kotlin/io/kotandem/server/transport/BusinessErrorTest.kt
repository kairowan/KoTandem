package io.kotandem.server.transport

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.BusinessError
import io.kotandem.contract.error.BusinessException
import io.kotandem.contract.error.ErrorBody
import io.kotandem.contract.response.StandardResponseCodec
import io.kotandem.contract.validation.FieldViolation
import io.kotandem.core.context.Principal
import io.kotandem.rpc.protocol.RpcBatchResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Project Name: KoTandem
 * Class Name: BusinessErrorTest
 * Description: 验证自定义业务错误在单次、批量和标准响应格式下的公开状态与错误码。
 */
class BusinessErrorTest {
    @Test
    fun businessErrorCodeStatusAndFieldsSurviveUnaryAndBatch() = runBlocking {
        val error = object : BusinessError {
            override val code: String = "order_not_found"
            override val status: Int = 404
        }
        val fields = listOf(FieldViolation("id", "missing"))
        val method = procedure<Int, Int>("v1.order.get")
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("caller") else null },
            configure = {
                bind(method) { _, _ -> throw BusinessException(error, fields) }
            },
        ) { port ->
            val response = postRpc(port, method.name, "1")
            assertEquals(404, response.statusCode())
            assertEquals(
                ErrorBody("order_not_found", fields),
                responseJson.decodeFromString(ErrorBody.serializer(), response.body()),
            )
            val batch = postRpc(
                port, "batch", """[{"procedure":"v1.order.get","body":1,"id":"first"}]""",
            )
            assertEquals(200, batch.statusCode())
            val item = responseJson.decodeFromString(RpcBatchResponse.serializer(), batch.body()).results.single()
            assertEquals(404, item.status)
            assertEquals("order_not_found", item.error?.code)
            assertEquals(fields, item.error?.fields)
        }
    }

    @Test
    fun standardResponseKeepsCustomCodeInMessage() = runBlocking {
        val error = object : BusinessError {
            override val code: String = "stock_insufficient"
            override val status: Int = 409
        }
        val method = procedure<Int, Int>(
            "v1.stock.reserve",
            RpcMethodPolicy(responseCodec = StandardResponseCodec),
        )
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("caller") else null },
            configure = { bind(method) { _, _ -> throw BusinessException(error) } },
        ) { port ->
            val response = postRpc(port, method.name, "1")
            assertEquals(409, response.statusCode())
            assertEquals("stock_insufficient", responseJson.parseToJsonElement(response.body()).let { it as kotlinx.serialization.json.JsonObject }
                .getValue("message").let { it as kotlinx.serialization.json.JsonPrimitive }.content)
        }
    }
}
