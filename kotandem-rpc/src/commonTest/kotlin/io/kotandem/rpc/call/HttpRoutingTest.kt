package io.kotandem.rpc.call

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.response.RawResponseCodec
import io.kotandem.contract.response.StandardResponseCodec
import io.kotandem.contract.route.HttpMethod
import io.kotandem.contract.route.ParameterLocation
import io.kotandem.contract.route.RouteParameter
import io.kotandem.contract.route.httpRoute
import io.kotandem.core.context.Principal
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 携带路径、查询参数和集合值的一次 HTTP 请求。 */
@Serializable
private data class HttpQueryRequest(
    val id: String,
    val q: String,
    val page: Int = 1,
    val tags: List<String> = emptyList(),
)

/** 通过 HTTP JSON 正文传递单个字段。 */
@Serializable
private data class HttpBodyRequest(val payload: String)

/**
 * Project Name: KoTandem
 * Class Name: HttpRoutingTest
 * Description: 检查 HTTP 路由的路径参数、查询参数、正文、组前缀和重复端点校验。
 */
class HttpRoutingTest {
    private val actor = Principal("caller")
    private val get = procedure<HttpQueryRequest, String>(
        "demo.query",
        RpcMethodPolicy(readOnly = true),
        httpRoute(
            HttpMethod.GET,
            "/items/{id}",
            RouteParameter("id", ParameterLocation.PATH, "id"),
            RouteParameter("q", ParameterLocation.QUERY),
            RouteParameter("page", ParameterLocation.QUERY),
            RouteParameter("tags", ParameterLocation.QUERY, "tag"),
        ),
    )

    @Test
    fun nestedGroupsApplyOnlyToHttpRoutesAndBindQueryValues() = runTest {
        val router = RpcRouter {
            group("/api") {
                group("/v1") {
                    bind(get) { _, input -> "${input.id}|${input.q}|${input.page}|${input.tags.joinToString(",")}" }
                }
            }
        }
        assertEquals(listOf("/api/v1/items/{id}"), router.httpRoutes.map { it.path })
        assertEquals(
            "\"42|hello|3|a,b\"",
            router.dispatchHttp(
                get.name,
                actor,
                mapOf("id" to "42"),
                mapOf("q" to listOf("hello"), "page" to listOf("3"), "tag" to listOf("a", "b")),
                null,
            ),
        )
        assertEquals(
            "\"42|hello|1|\"",
            router.dispatchHttp(get.name, actor, mapOf("id" to "42"), mapOf("q" to listOf("hello")), null),
        )
        for (query in listOf(emptyMap<String, List<String>>(), mapOf("q" to listOf("hello"), "page" to listOf("x")))) {
            assertEquals(
                RpcError.INVALID_REQUEST,
                assertFailsWith<RpcFailure> {
                    router.dispatchHttp(get.name, actor, mapOf("id" to "42"), query, null)
                }.error,
            )
        }
        assertEquals(
            RpcError.INVALID_REQUEST,
            assertFailsWith<RpcFailure> {
                router.dispatchHttp(get.name, actor, emptyMap(), mapOf("q" to listOf("hello")), null)
            }.error,
        )
    }

    @Test
    fun bodyIsDecodedThroughTheGeneratedRequestShape() = runTest {
        val post = procedure<HttpBodyRequest, String>(
            "demo.create",
            RpcMethodPolicy(),
            httpRoute(HttpMethod.POST, "/items", RouteParameter("payload", ParameterLocation.BODY)),
        )
        val router = RpcRouter { bind(post) { _, input -> input.payload } }
        assertEquals(
            "\"hello\"",
            router.dispatchHttp(post.name, actor, emptyMap(), emptyMap(), "\"hello\""),
        )
        assertEquals(
            RpcError.INVALID_REQUEST,
            assertFailsWith<RpcFailure> {
                router.dispatchHttp(post.name, actor, emptyMap(), emptyMap(), "{")
            }.error,
        )
        assertEquals(
            RpcError.INVALID_REQUEST,
            assertFailsWith<RpcFailure> {
                router.dispatchHttp(post.name, actor, emptyMap(), emptyMap(), null)
            }.error,
        )
    }

    @Test
    fun duplicateHttpEndpointsFailBeforeServingTraffic() {
        val other = procedure<HttpBodyRequest, String>(
            "demo.other",
            RpcMethodPolicy(),
            httpRoute(HttpMethod.GET, "/items/{id}", RouteParameter("payload", ParameterLocation.PATH, "id")),
        )
        assertFailsWith<IllegalArgumentException> {
            RpcRouter {
                group("/api") {
                    group("/v1") {
                        bind(get) { _, input -> input.q }
                        bind(other) { _, input -> input.payload }
                    }
                }
            }
        }
        assertFailsWith<IllegalArgumentException> {
            RpcRouter { group("relative") { bind(get) { _, input -> input.q } } }
        }
        assertTrue(get.route.kind == io.kotandem.contract.route.RouteKind.HTTP)
    }

    @Test
    fun nestedGroupPoliciesAccumulateWithoutWeakOverrides() = runTest {
        val secured = procedure<HttpBodyRequest, String>(
            "demo.secured",
            RpcMethodPolicy(roles = setOf("operator")),
            httpRoute(HttpMethod.POST, "/secured", RouteParameter("payload", ParameterLocation.BODY)),
        )
        val router = RpcRouter {
            group("/admin") {
                requireRole("admin")
                requirePermission("reports:write")
                group("/ops") {
                    requireRole("operator")
                    bind(secured) { _, input -> input.payload }
                }
            }
        }
        val admin = Principal("u", roles = setOf("admin"), permissions = setOf("reports:write"))
        assertEquals(
            RpcError.FORBIDDEN,
            assertFailsWith<RpcFailure> {
                router.dispatchHttp(secured.name, admin, emptyMap(), emptyMap(), "\"x\"")
            }.error,
        )
        val operator = Principal(
            "u", roles = setOf("admin", "operator"), permissions = setOf("reports:write"),
        )
        assertEquals("\"x\"", router.dispatchHttp(secured.name, operator, emptyMap(), emptyMap(), "\"x\""))
        val missingPermission = Principal("u", roles = setOf("admin", "operator"))
        assertEquals(
            RpcError.FORBIDDEN,
            assertFailsWith<RpcFailure> {
                router.dispatchHttp(secured.name, missingPermission, emptyMap(), emptyMap(), "\"x\"")
            }.error,
        )
    }

    @Test
    fun groupResponseFormatFillsOnlyUndeclaredCodecs() {
        val standard = procedure<HttpBodyRequest, String>(
            "demo.group.standard",
            RpcMethodPolicy(),
            httpRoute(HttpMethod.POST, "/group/standard", RouteParameter("payload", ParameterLocation.BODY)),
        )
        val raw = procedure<HttpBodyRequest, String>(
            "demo.group.raw",
            RpcMethodPolicy(responseCodec = RawResponseCodec),
            httpRoute(HttpMethod.POST, "/group/raw", RouteParameter("payload", ParameterLocation.BODY)),
        )
        val router = RpcRouter {
            group("/group") {
                responseFormat(StandardResponseCodec)
                bind(standard) { _, input -> input.payload }
                bind(raw) { _, input -> input.payload }
            }
        }
        assertEquals(StandardResponseCodec, router.responseCodec(standard.name))
        assertEquals(RawResponseCodec, router.responseCodec(raw.name))
    }

    @Test
    fun groupRateLimitIsSharedAndMiddlewareIsScoped() = runTest {
        val first = procedure<HttpBodyRequest, String>(
            "demo.rate.first",
            RpcMethodPolicy(),
            httpRoute(HttpMethod.POST, "/rate/one", RouteParameter("payload", ParameterLocation.BODY)),
        )
        val second = procedure<HttpBodyRequest, String>(
            "demo.rate.second",
            RpcMethodPolicy(),
            httpRoute(HttpMethod.POST, "/rate/two", RouteParameter("payload", ParameterLocation.BODY)),
        )
        val events = mutableListOf<String>()
        val groupMiddleware = RpcInterceptor { _, next ->
            events += "middleware"
            next()
        }
        val router = RpcRouter {
            group("/rate") {
                rateLimit(2)
                middleware(groupMiddleware)
                bind(first) { _, input -> input.payload }
                bind(second) { _, input -> input.payload }
            }
        }
        assertEquals(listOf(groupMiddleware), router.groupInterceptors(first.name))
        router.enforceRateLimits(first.name)
        router.enforceRateLimits(second.name)
        assertEquals(
            RpcError.RATE_LIMITED,
            assertFailsWith<RpcFailure> { router.enforceRateLimits(first.name) }.error,
        )
    }

    @Test
    fun authenticatedGroupRejectsAnonymousMethodsAtSetup() {
        val public = procedure<HttpBodyRequest, String>(
            "demo.group.public",
            RpcMethodPolicy(anonymous = true),
            httpRoute(HttpMethod.POST, "/group/public", RouteParameter("payload", ParameterLocation.BODY)),
        )
        assertFailsWith<IllegalArgumentException> {
            RpcRouter {
                group("/group") {
                    authenticate()
                    bindPublic(public) { it.payload }
                }
            }
        }
    }

    @Test
    fun groupAuthorizationAndRateLimitApplyToStreams() = runTest {
        val stream = procedure<Int, Int>("v1.group.watch")
        val router = RpcRouter {
            group("/watch") {
                requireRole("admin")
                requirePermission("reports:read")
                rateLimit(1)
                bindStream(stream) { _, _, _ -> null }
            }
        }
        val allowed = Principal("caller", roles = setOf("admin"), permissions = setOf("reports:read"))
        router.authorize(stream.name, allowed)
        assertEquals(
            RpcError.FORBIDDEN,
            assertFailsWith<RpcFailure> {
                router.authorize(stream.name, Principal("caller", roles = setOf("admin")))
            }.error,
        )
        router.enforceRateLimits(stream.name)
        assertEquals(
            RpcError.RATE_LIMITED,
            assertFailsWith<RpcFailure> { router.enforceRateLimits(stream.name) }.error,
        )
    }

    @Test
    fun rejectsStructuralRouteConflictsAndReservedNames() {
        val first = procedure<HttpQueryRequest, String>(
            "demo.same.one",
            RpcMethodPolicy(),
            httpRoute(HttpMethod.GET, "/same/{id}", RouteParameter("id", ParameterLocation.PATH, "id")),
        )
        val second = procedure<HttpQueryRequest, String>(
            "demo.same.two",
            RpcMethodPolicy(),
            httpRoute(HttpMethod.GET, "/same/{name}", RouteParameter("id", ParameterLocation.PATH, "name")),
        )
        assertFailsWith<IllegalArgumentException> {
            RpcRouter {
                bind(first) { _, _ -> "" }
                bind(second) { _, _ -> "" }
            }
        }
        assertFailsWith<IllegalArgumentException> {
            RpcRouter { bind(procedure<Int, Int>("batch")) { _, value -> value } }
        }
        assertFailsWith<IllegalArgumentException> {
            RpcRouter { bindStream(procedure<Int, Int>("multiplex")) { _, _, _ -> null } }
        }
    }
}
