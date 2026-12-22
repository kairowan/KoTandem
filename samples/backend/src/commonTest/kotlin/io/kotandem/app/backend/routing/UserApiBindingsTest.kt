package io.kotandem.app.backend.routing

import io.kotandem.app.client.proxy.RemoteUserApi
import io.kotandem.contract.codec.Procedure
import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.contract.request.UpdateUserRequest
import io.kotandem.feature.user.service.repository.InMemoryUsers
import io.kotandem.feature.user.service.usecase.UserService
import io.kotandem.rpc.call.RpcClient
import io.kotandem.rpc.call.RpcRouter
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: UserApiBindingsTest
 * Description: 通过内存传输核对自动生成的双端代码与既有路由、字段及请求身份的兼容性。
 */
class UserApiBindingsTest {
    private val users = InMemoryUsers(listOf(UserDto("1", "Ada"), UserDto("2", "Bob")))
    private val subjects = mutableListOf<String>()
    private val router = RpcRouter {
        bindUserApi { actor ->
            subjects.add(actor.subject)
            UserService(actor.subject, users)
        }
    }

    @Test
    fun proxyPreservesV1Payloads() = runTest {
        val calls = mutableListOf<Pair<String, String>>()
        val api = RemoteUserApi(object : RpcClient {
            override suspend fun <I, O> call(method: Procedure<I, O>, request: I): O {
                val body = requestJson.encodeToString(method.input, request)
                calls.add(method.name to body)
                val response = router.dispatch(method.name, Principal("1"), body)
                return responseJson.decodeFromString(method.output, response)
            }
        })
        assertEquals("Ada", api.getUser("1").username)
        assertEquals("林音", api.updateUser("1", UpdateUserRequest("林音")).username)
        assertEquals(
            listOf(
                "v1.user.get" to """{"id":"1"}""",
                "v1.user.update" to """{"id":"1","request":{"username":"林音"}}""",
            ),
            calls,
        )
    }

    @Test
    fun factoryReceivesCurrentPrincipalOnlyAfterDecoding() = runTest {
        val query = """{"id":"1"}"""
        assertFailsWith<RpcFailure> { router.dispatch("v1.user.get", Principal("3"), "{}") }
        router.dispatch("v1.user.get", Principal("1"), query)
        val error = assertFailsWith<RpcFailure> { router.dispatch("v1.user.get", Principal("2"), query) }
        assertEquals(RpcError.FORBIDDEN, error.error)
        assertEquals(listOf("1", "2"), subjects)
    }
}
