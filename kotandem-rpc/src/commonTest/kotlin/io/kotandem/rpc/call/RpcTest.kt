package io.kotandem.rpc.call

import io.kotandem.contract.codec.procedure
import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail

/**
 * Project Name: KoTandem
 * Class Name: RpcTest
 * Description: 检查路由标识、类型解析、身份传递和协程取消边界。
 */
class RpcTest {
    private val method = procedure<Int, String>("v1.test.echo")
    private val actor = Principal("caller")

    @Test
    fun invalidAndDuplicateNamesFailAtSetup() {
        assertFailsWith<IllegalArgumentException> { procedure<Int, String>("../users") }
        assertFailsWith<IllegalArgumentException> {
            RpcRouter {
                bind(method) { _, _ -> "one" }
                bind(method) { _, _ -> "two" }
            }
        }
    }

    @Test
    fun anonymousAccessRequiresAnExplicitBinding() = runTest {
        val publicMethod = procedure<Int, Int>("v1.test.public", RpcMethodPolicy(anonymous = true))
        val router = RpcRouter {
            bindPublic(publicMethod) { it }
            bind(method) { _, _ -> fail() }
        }
        assertEquals("7", router.dispatch(publicMethod.name, null, "7"))
        for (name in listOf(method.name, "v1.test.unknown")) {
            val denied = assertFailsWith<RpcFailure> { router.dispatch(name, null, "{}") }
            assertEquals(RpcError.UNAUTHENTICATED, denied.error)
        }
        assertFailsWith<IllegalArgumentException> {
            RpcRouter {
                bindPublic(method) { "open" }
                bind(method) { _, _ -> "private" }
            }
        }
    }

    @Test
    fun roundTripUsesAuthenticatedSubject() = runTest {
        val router = RpcRouter { bind(method) { principal, value -> "${principal.subject}:$value" } }
        assertEquals("\"caller:7\"", router.dispatch(method.name, actor, "7"))
    }

    @Test
    fun badPayloadNeverReachesService() = runTest {
        val router = RpcRouter { bind(method) { _, _ -> fail() } }
        val error = assertFailsWith<RpcFailure> { router.dispatch(method.name, actor, "{}") }
        assertEquals(RpcError.INVALID_REQUEST, error.error)
    }

    @Test
    fun cancellationIsNotAnInputError() = runTest {
        val router = RpcRouter { bind(method) { _, _ -> throw CancellationException("cancel") } }
        assertFailsWith<CancellationException> { router.dispatch(method.name, actor, "1") }
    }
}
