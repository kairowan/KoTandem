package io.kotandem.rpc.call

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.validation.FieldViolation
import io.kotandem.contract.validation.RequestValidator
import io.kotandem.core.context.Principal
import io.kotandem.core.context.RequestContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: InterceptorTest
 * Description: 验证请求拦截器顺序、结果传递、短路响应、共享策略授权及生成校验器错误的公开传递。
 */
class InterceptorTest {
    @Test
    fun interceptorsRunInOrderAndUnwindInReverse() = runTest {
        val events = mutableListOf<String>()
        val context = RequestContext("request", "trace", null, "v1.test")
        fun interceptor(name: String) = RpcInterceptor { _, next ->
            events.add("before.$name")
            try {
                next()
            } finally {
                events.add("after.$name")
            }
        }
        val response = runInterceptors(listOf(interceptor("a"), interceptor("b")), context) {
            events.add("dispatch")
            RpcResponse("ok")
        }
        assertEquals("ok", response.body)
        assertEquals(
            listOf("before.a", "before.b", "dispatch", "after.b", "after.a"),
            events,
        )
    }

    @Test
    fun shortCircuitSkipsDispatchAndWrapsTheChosenBody() = runTest {
        val events = mutableListOf<String>()
        val outer = RpcInterceptor { _, next ->
            events.add("outer")
            RpcResponse("<${next().body}>")
        }
        val short = RpcInterceptor { _, _ ->
            events.add("short")
            RpcResponse("\"cached\"")
        }
        val context = RequestContext("request", "trace", null, "v1.test")
        val response = runInterceptors(listOf(outer, short), context) {
            events.add("dispatch")
            RpcResponse("inner")
        }
        assertEquals(RpcResponse("<\"cached\">"), response)
        assertEquals(listOf("outer", "short"), events)
    }

    @Test
    fun routerDispatchUsesInterceptorResponseAfterCallableChecks() = runTest {
        val method = procedure<Int, Int>(
            "v1.test.guarded",
            RpcMethodPolicy(permissions = setOf("read")),
        )
        var called = false
        val router = RpcRouter { bind(method) { _, value -> called = true; value } }
        val actor = Principal("caller", permissions = setOf("read"))
        val context = RequestContext("request", "trace", actor, method.name)
        val wrapping = RpcInterceptor { _, next -> RpcResponse("[${next().body}]") }
        assertEquals("[1]", router.dispatch(method.name, actor, "1", listOf(wrapping), context))

        val short = RpcInterceptor { _, _ -> RpcResponse("\"blocked\"") }
        assertEquals("\"blocked\"", router.dispatch(method.name, actor, "1", listOf(short), context))
        assertTrue(called)

        var interceptionCalls = 0
        val counted = RpcInterceptor { _, next -> interceptionCalls++; next() }
        assertEquals(
            RpcError.UNAUTHENTICATED,
            assertFailsWith<RpcFailure> { router.dispatch(method.name, null, "1", listOf(counted), context) }.error,
        )
        assertEquals(
            RpcError.NOT_FOUND,
            assertFailsWith<RpcFailure> {
                router.dispatch("v1.test.unknown", actor, "1", listOf(counted), context)
            }.error,
        )
        assertEquals(0, interceptionCalls)
        assertEquals(
            RpcError.FORBIDDEN,
            assertFailsWith<RpcFailure> {
                router.dispatch(method.name, Principal("caller"), "1", listOf(counted), context)
            }.error,
        )
        assertEquals(1, interceptionCalls)
        assertTrue(called)
    }

    @Test
    fun routerAuthorizeChecksTheLatestRolesAndPermissions() = runTest {
        val method = procedure<Int, Int>(
            "v1.test.replay",
            RpcMethodPolicy(roles = setOf("admin"), permissions = setOf("reports:read")),
        )
        val stream = procedure<Int, Int>(
            "v1.test.watch",
            RpcMethodPolicy(permissions = setOf("reports:read")),
        )
        val router = RpcRouter {
            bind(method) { _, value -> value }
            bindStream(stream) { _, _, _ -> null }
        }
        val admin = Principal("caller", roles = setOf("admin"), permissions = setOf("reports:read"))
        router.authorize(method.name, admin)
        router.authorize(stream.name, admin)
        for (actor in listOf(
            Principal("caller", roles = setOf("admin")),
            Principal("caller", permissions = setOf("reports:read")),
            Principal("caller"),
        )) {
            assertEquals(RpcError.FORBIDDEN, assertFailsWith<RpcFailure> { router.authorize(method.name, actor) }.error)
        }
        assertEquals(
            RpcError.FORBIDDEN,
            assertFailsWith<RpcFailure> { router.authorize(stream.name, Principal("caller")) }.error,
        )
        assertEquals(
            RpcError.UNAUTHENTICATED,
            assertFailsWith<RpcFailure> { router.authorize(method.name, null) }.error,
        )
        assertEquals(
            RpcError.NOT_FOUND,
            assertFailsWith<RpcFailure> { router.authorize("v1.test.unknown", admin) }.error,
        )
    }

    @Test
    fun roleAndPermissionRequirementsAreEnforcedByTheBinding() = runTest {
        val method = procedure<Int, Int>(
            "v1.test.secure",
            RpcMethodPolicy(roles = setOf("admin"), permissions = setOf("reports:read")),
        )
        val router = RpcRouter { bind(method) { _, value -> value } }
        val admin = Principal("caller", roles = setOf("admin"), permissions = setOf("reports:read"))
        assertEquals("7", router.dispatch(method.name, admin, "7"))
        for (actor in listOf(
            Principal("caller", roles = setOf("admin")),
            Principal("caller", permissions = setOf("reports:read")),
            Principal("caller"),
        )) {
            assertEquals(RpcError.FORBIDDEN, assertFailsWith<RpcFailure> { router.dispatch(method.name, actor, "7") }.error)
        }
        assertEquals(RpcError.UNAUTHENTICATED, assertFailsWith<RpcFailure> { router.dispatch(method.name, null, "7") }.error)
    }

    @Test
    fun generatorValidatorRejectsWithStableFieldCodesBeforeHandler() = runTest {
        val validator = RequestValidator { value ->
            if (value == 0) listOf(FieldViolation("value", "range")) else emptyList()
        }
        val method = procedure<Int, Int>("v1.test.checked", RpcMethodPolicy(validator = validator))
        var called = false
        val router = RpcRouter { bind(method) { _, _ -> called = true; 1 } }
        val failure = assertFailsWith<RpcFailure> { router.dispatch(method.name, Principal("caller"), "0") }
        assertEquals(RpcError.INVALID_REQUEST, failure.error)
        assertEquals(listOf(FieldViolation("value", "range")), failure.fields)
        assertEquals(false, called)
        assertEquals("1", router.dispatch(method.name, Principal("caller"), "1"))
    }
}
