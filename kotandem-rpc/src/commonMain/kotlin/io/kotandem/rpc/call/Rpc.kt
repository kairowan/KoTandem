package io.kotandem.rpc.call

import io.kotandem.contract.codec.Procedure
import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.response.ResponseCodec
import io.kotandem.contract.route.HttpMethod
import io.kotandem.contract.route.ParameterLocation
import io.kotandem.contract.route.ProcedureRoute
import io.kotandem.contract.route.RouteKind
import io.kotandem.contract.route.joinRoutePath
import io.kotandem.core.context.Principal
import io.kotandem.core.context.RequestContext
import io.kotandem.sync.subscription.Change
import io.kotandem.sync.subscription.Delivery
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource

private val roleValuePattern = Regex("[A-Za-z][A-Za-z0-9_.:-]{0,63}")

/** 为业务代理提供类型安全的挂起调用，不暴露传输引擎。 */
interface RpcClient {
    /** 返回契约响应。协议拒绝抛出 [RpcFailure]，取消向传输层传播。 */
    suspend fun <I, O> call(method: Procedure<I, O>, request: I): O
}

/** 将身份要求、路由描述和实际处理器一起冻结，避免传输层和路由层使用不同的公开名单。 */
internal class Route(
    val policy: RpcMethodPolicy,
    val route: ProcedureRoute,
    val input: SerialDescriptor,
    val interceptors: List<RpcInterceptor> = emptyList(),
    val rateLimits: List<RequestRateLimit> = emptyList(),
    val handle: suspend (Principal?, RpcPayload, Boolean) -> RpcPayload,
)

/** 单个作用域的固定窗口限流器；计数按进程和路由共享，窗口到点后重置。 */
internal class RequestRateLimit(val permits: Int, val windowMillis: Long) {
    private val mutex = Mutex()
    private var windowStart = TimeSource.Monotonic.markNow()
    private var used = 0

    suspend fun consume() = mutex.withLock {
        if (windowStart.elapsedNow().inWholeMilliseconds >= windowMillis) {
            windowStart = TimeSource.Monotonic.markNow()
            used = 0
        }
        if (used >= permits) throw RpcFailure(RpcError.RATE_LIMITED)
        used += 1
    }
}

/** 将订阅处理器及其共享协议策略与分组限流一起登记。 */
internal class StreamRoute(
    val policy: RpcMethodPolicy,
    val rateLimits: List<RequestRateLimit> = emptyList(),
    val handle: suspend (Principal, JsonElement, Long?) -> Delivery?,
)

/** 收集启动时的类型化绑定，在接收流量前拒绝重复路由。 */
class Bindings internal constructor() {
    internal val handlers = mutableMapOf<String, Route>()
    internal val streams = mutableMapOf<String, StreamRoute>()
    private var groupPrefix = ""
    private var groupAuthenticated = false
    private var groupRoleGroups: List<Set<String>> = emptyList()
    private var groupPermissionGroups: List<Set<String>> = emptyList()
    private var groupInterceptors: List<RpcInterceptor> = emptyList()
    private var groupRateLimits: List<RequestRateLimit> = emptyList()
    private var groupResponseCodec: ResponseCodec? = null

    /**
     * 为块内登记的所有 HTTP 路由挂载共享路径前缀。嵌套调用按声明顺序拼接，退出块后恢复外层前缀。
     * RPC 路由继续使用 `/rpc/{过程名}`，不受此路径前缀影响。
     */
    fun group(path: String, configure: Bindings.() -> Unit) {
        require(
            path.startsWith("/") && !path.contains('?') && !path.contains('#') &&
                path.none { it.isWhitespace() || it == '{' || it == '}' },
        ) { "Group path must be an absolute literal prefix" }
        val previous = groupPrefix
        val previousAuthenticated = groupAuthenticated
        val previousRoles = groupRoleGroups
        val previousPermissions = groupPermissionGroups
        val previousInterceptors = groupInterceptors
        val previousRateLimits = groupRateLimits
        val previousResponseCodec = groupResponseCodec
        groupPrefix = joinRoutePath(previous, path)
        try {
            configure()
        } finally {
            groupPrefix = previous
            groupAuthenticated = previousAuthenticated
            groupRoleGroups = previousRoles
            groupPermissionGroups = previousPermissions
            groupInterceptors = previousInterceptors
            groupRateLimits = previousRateLimits
            groupResponseCodec = previousResponseCodec
        }
    }

    /** 要求当前作用域内的方法必须认证；匿名方法不能登记到这样的作用域。 */
    fun authenticate() {
        groupAuthenticated = true
    }

    /** 要求当前作用域的身份至少拥有一个列出的角色；嵌套作用域的各组要求同时成立。 */
    fun requireRole(vararg roles: String) {
        require(roles.isNotEmpty() && roles.all { it.matches(roleValuePattern) }) { "Invalid group role" }
        groupRoleGroups = groupRoleGroups + listOf(roles.toSet())
    }

    /** 要求当前作用域的身份至少拥有一个列出的权限；不会替代业务层的资源归属检查。 */
    fun requirePermission(vararg permissions: String) {
        require(permissions.isNotEmpty() && permissions.all { it.matches(roleValuePattern) }) {
            "Invalid group permission"
        }
        groupPermissionGroups = groupPermissionGroups + listOf(permissions.toSet())
    }

    /** 给当前作用域登记一个分组中间件，按登记顺序在全局拦截器之后执行。 */
    fun middleware(interceptor: RpcInterceptor) {
        groupInterceptors = groupInterceptors + interceptor
    }

    /** 对当前作用域的所有路由共享一个进程内固定窗口限流器；默认窗口为一分钟。 */
    fun rateLimit(requests: Int, windowMillis: Long = 60_000) {
        require(requests in 1..1_000_000 && windowMillis in 1..86_400_000) { "Invalid rate limit" }
        groupRateLimits = groupRateLimits + RequestRateLimit(requests, windowMillis)
    }

    /** 为当前作用域中尚未声明响应格式的路由设置运行时编解码器；客户端必须配置相同格式。 */
    fun responseFormat(codec: ResponseCodec) {
        groupResponseCodec = codec
    }

    /** 注册受保护的订阅。每次查询只借用一次业务资源，暂时无变化时返回 null。 */
    fun <I, O> bindStream(
        method: Procedure<I, O>,
        next: suspend (Principal, I, Long?) -> Change<O>?,
    ) {
        require(method.name !in handlers && method.name !in streams) { "Duplicate procedure: ${method.name}" }
        require(!method.policy.anonymous) { "Subscriptions require authentication" }
        var policy = method.policy
        if (groupRoleGroups.isNotEmpty()) policy = policy.copy(roleGroups = policy.roleGroups + groupRoleGroups)
        if (groupPermissionGroups.isNotEmpty()) {
            policy = policy.copy(permissionGroups = policy.permissionGroups + groupPermissionGroups)
        }
        streams[method.name] = StreamRoute(policy, groupRateLimits.toList()) { actor, input, after ->
            val request = try {
                requestJson.decodeFromJsonElement(method.input, input)
            } catch (_: SerializationException) {
                throw RpcFailure(RpcError.INVALID_REQUEST)
            }
            validate(method.policy, request)
            authorize(method.policy, actor)
            next(actor, request, after)?.let {
                Delivery(it.revision, responseJson.encodeToJsonElement(method.output, it.value), it.snapshot)
            }
        }
    }

    /** 仅在请求成功解码后进入处理器，业务与响应编码错误不归为输入错误。 */
    fun <I, O> bind(method: Procedure<I, O>, handler: suspend (Principal, I) -> O) {
        require(!method.policy.anonymous) { "Anonymous method must use bindPublic" }
        register(method, false) { principal, input -> handler(checkNotNull(principal), input) }
    }

    /** 显式允许匿名调用。处理器无法获取或模拟已登录身份。 */
    fun <I, O> bindPublic(method: Procedure<I, O>, handler: suspend (I) -> O) {
        require(method.policy.anonymous) { "Method is not declared anonymous" }
        register(method, true) { _, input -> handler(input) }
    }

    private fun <I, O> register(method: Procedure<I, O>, anonymous: Boolean, handler: suspend (Principal?, I) -> O) {
        require(method.name !in handlers && method.name !in streams) { "Duplicate procedure: ${method.name}" }
        require(!groupAuthenticated || !method.policy.anonymous) {
            "Anonymous method ${method.name} cannot join an authenticated group"
        }
        var policy = method.policy
        if (groupRoleGroups.isNotEmpty()) policy = policy.copy(roleGroups = policy.roleGroups + groupRoleGroups)
        if (groupPermissionGroups.isNotEmpty()) {
            policy = policy.copy(permissionGroups = policy.permissionGroups + groupPermissionGroups)
        }
        if (groupResponseCodec != null && policy.responseCodec == null) {
            policy = policy.copy(responseCodec = groupResponseCodec)
        }
        val route = if (groupPrefix.isNotEmpty() && method.route.kind == RouteKind.HTTP) {
            method.route.copy(path = joinRoutePath(groupPrefix, method.route.path))
        } else {
            method.route
        }
        handlers[method.name] = Route(
            policy,
            route,
            method.input.descriptor,
            groupInterceptors.toList(),
            groupRateLimits.toList(),
        ) { principal, body, asElement ->
            val request = try {
                body.decode(method.input)
            } catch (_: SerializationException) {
                throw RpcFailure(RpcError.INVALID_REQUEST)
            }
            validate(policy, request)
            authorize(policy, principal)
            val result = handler(principal, request)
            if (asElement) RpcPayload(responseJson.encodeToJsonElement(method.output, result))
            else RpcPayload(responseJson.encodeToString(method.output, result))
        }
    }

    private fun validate(policy: RpcMethodPolicy, request: Any?) {
        val violations = policy.validator?.validate(request) ?: return
        if (violations.isNotEmpty()) throw RpcFailure(RpcError.INVALID_REQUEST, violations)
    }

}

/** 按契约声明的访问要求检查身份，路由与订阅共用同一套角色和权限判定。 */
internal fun authorize(policy: RpcMethodPolicy, principal: Principal?) {
    if (policy.anonymous) {
        require(principal == null) { "Anonymous request cannot carry a principal" }
        return
    }
    val actor = principal ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
    if (policy.roles.isNotEmpty() && policy.roles.none(actor::hasRole)) throw RpcFailure(RpcError.FORBIDDEN)
    if (policy.permissions.isNotEmpty() && policy.permissions.none(actor::hasPermission)) {
        throw RpcFailure(RpcError.FORBIDDEN)
    }
    for (roles in policy.roleGroups) {
        if (roles.none(actor::hasRole)) throw RpcFailure(RpcError.FORBIDDEN)
    }
    for (permissions in policy.permissionGroups) {
        if (permissions.none(actor::hasPermission)) throw RpcFailure(RpcError.FORBIDDEN)
    }
}

/** 服务端登记的一条例外可调用 HTTP 端点；路径已经拼接全部 Group 前缀。 */
data class HttpEndpoint(
    val name: String,
    val method: HttpMethod,
    val path: String,
    val hasBody: Boolean,
)

/** 持有只读路由快照，默认要求传入已验证的身份。 */
class RpcRouter(configure: Bindings.() -> Unit) {
    private val handlers: Map<String, Route>
    private val streams: Map<String, StreamRoute>
    private val endpoints: List<HttpEndpoint>

    init {
        val bindings = Bindings().apply(configure)
        handlers = bindings.handlers.toMap()
        streams = bindings.streams.toMap()
        val declared = handlers.mapNotNull { (name, route) ->
            if (route.route.kind != RouteKind.HTTP) return@mapNotNull null
            HttpEndpoint(
                name = name,
                method = route.route.method,
                path = route.route.path,
                hasBody = route.route.parameters.any { it.location == ParameterLocation.BODY },
            )
        }
        require(declared.map { it.method to it.path }.distinct().size == declared.size) { "Duplicate HTTP route" }
        val shapes = declared.map { it.method to it.path.replace(Regex("\\{[^/]+\\}"), "{}") }
        require(shapes.distinct().size == shapes.size) { "Conflicting HTTP route structure" }
        require(handlers.none { (name, route) -> route.route.kind == RouteKind.RPC && name == "batch" }) {
            "Reserved RPC procedure name: batch"
        }
        require("multiplex" !in streams) { "Reserved subscription name: multiplex" }
        endpoints = declared.sortedWith(compareBy({ it.path }, { it.method.ordinal }))
    }

    /** 所有 HTTP 端点，供服务入口按方法与路径注册到传输引擎。 */
    val httpRoutes: List<HttpEndpoint> get() = endpoints

    /** 返回指定过程注册的 HTTP 端点，RPC 过程返回 null。 */
    fun httpRoute(name: String): HttpEndpoint? = endpoints.firstOrNull { it.name == name }

    /** 返回契约显式声明的响应编解码器；null 表示沿用应用级默认值。 */
    fun responseCodec(name: String): ResponseCodec? = handlers[name]?.policy?.responseCodec

    /** 返回契约声明的 API 版本标签；不存在时返回 null。 */
    fun apiVersion(name: String): String? =
        handlers[name]?.policy?.apiVersion ?: streams[name]?.policy?.apiVersion

    /** 已废弃方法进入生命周期元数据的 since；未废弃或未知过程返回 null。 */
    fun deprecatedSince(name: String): String? =
        handlers[name]?.policy?.deprecatedSince ?: streams[name]?.policy?.deprecatedSince

    /** 已废弃方法声明的替代方法名；没有声明或未废弃时返回 null。 */
    fun deprecatedReplacement(name: String): String? =
        handlers[name]?.policy?.deprecatedReplacement ?: streams[name]?.policy?.deprecatedReplacement

    /** 返回当前过程所属分组的中间件，按由外到内的登记顺序排列。 */
    fun groupInterceptors(name: String): List<RpcInterceptor> = handlers[name]?.interceptors.orEmpty()

    /** 消耗当前过程所属分组限流器的名额；超限返回稳定的 RATE_LIMITED。 */
    suspend fun enforceRateLimits(name: String) {
        (handlers[name]?.rateLimits ?: streams[name]?.rateLimits).orEmpty().forEach { it.consume() }
    }

    /** 用当前身份读取指定游标之后的下一条变化，未知订阅与普通 RPC 隔离。 */
    suspend fun next(name: String, actor: Principal, input: JsonElement, after: Long?): Delivery? {
        if (after != null && after < 0) throw RpcFailure(RpcError.INVALID_REQUEST)
        val handler = streams[name] ?: throw RpcFailure(RpcError.NOT_FOUND)
        return handler.handle(actor, input, after)
    }

    /** 未注册订阅时服务端无需开放 WebSocket 端点。 */
    val hasStreams: Boolean get() = streams.isNotEmpty()

    /** 只有显式注册的公开方法可跳过身份验证，未知方法默认拒绝匿名访问。 */
    fun isPublic(name: String): Boolean = handlers[name]?.policy?.anonymous == true

    /** 契约声明为幂等的写方法会由服务端自动要求幂等键。 */
    fun isIdempotent(name: String): Boolean = handlers[name]?.policy?.idempotent == true

    /** 契约声明为只读的方法可在部署策略允许时自动重试。 */
    fun isReadOnly(name: String): Boolean = handlers[name]?.policy?.readOnly == true

    /** 返回所有契约声明为幂等的过程，服务端启动时据此检查存储是否已装配。 */
    val idempotentProcedures: Set<String> get() = handlers.filterValues { it.policy.idempotent }.keys

    /** 判断过程是否存在，供部署配置在接收流量前校验逐方法限制。 */
    fun hasProcedure(name: String): Boolean = name in handlers

    /** 在进入业务拦截器前验证公开性和路由存在，避免未知过程被自定义拦截器伪装成功。 */
    fun requireCallable(name: String, principal: Principal?) {
        if (principal == null && !isPublic(name)) throw RpcFailure(RpcError.UNAUTHENTICATED)
        if (name !in handlers) throw RpcFailure(RpcError.NOT_FOUND)
    }

    /**
     * 用最新身份复核已注册调用或订阅声明的方法权限，未知过程返回 NOT_FOUND。
     * 幂等重放与订阅发送前据此复验每次重新认证得到的主体，而不复用首次请求的授权结果。
     */
    fun authorize(name: String, principal: Principal?) {
        val policy = handlers[name]?.policy ?: streams[name]?.policy ?: throw RpcFailure(RpcError.NOT_FOUND)
        authorize(policy, principal)
    }

    /** 分派单次调用，找不到稳定标识时返回公开的 NOT_FOUND 错误。 */
    suspend fun dispatch(name: String, principal: Principal?, body: String): String =
        dispatchPayload(name, principal, RpcPayload(body)).text()

    /** 由传输层按响应编码器选择输出表示，文本拦截器和重放存储沿用原始 JSON。 */
    suspend fun dispatchPayload(
        name: String,
        principal: Principal?,
        body: RpcPayload,
        asElement: Boolean = false,
    ): RpcPayload {
        requireCallable(name, principal)
        val handler = handlers[name] ?: throw RpcFailure(RpcError.NOT_FOUND)
        return handler.handle(principal, body, asElement)
    }

    /**
     * 按 HTTP 方法、路径参数、查询参数和 JSON 正文组装生成的请求对象，再进入同一业务绑定。
     * 缺失必填参数或格式不符返回 INVALID_REQUEST，不会进入拦截器或业务代码。
     */
    suspend fun dispatchHttp(
        name: String,
        principal: Principal?,
        path: Map<String, String>,
        query: Map<String, List<String>>,
        body: String?,
    ): String {
        requireCallable(name, principal)
        val input = httpPayload(name, path, query, body?.let(::RpcPayload))
        return dispatchPayload(name, principal, input).text()
    }

    /** 把已认证的 HTTP 请求参数转换为生成请求类可解码的 JSON 正文，供传输层与幂等层复用。 */
    fun encodeHttpInput(
        name: String,
        path: Map<String, String>,
        query: Map<String, List<String>>,
        body: String?,
    ): String = httpPayload(name, path, query, body?.let(::RpcPayload)).text()

    /** 将路径、查询和正文直接组合为请求树，避免先将整棵树序列化再解析。 */
    fun httpPayload(
        name: String,
        path: Map<String, String>,
        query: Map<String, List<String>>,
        body: RpcPayload?,
    ): RpcPayload {
        val handler = handlers[name] ?: throw RpcFailure(RpcError.NOT_FOUND)
        require(handler.route.kind == RouteKind.HTTP) { "Procedure $name is not an HTTP route" }
        return httpInput(handler, path, query, body)
    }

    /** 按注册顺序执行已认证的请求拦截器，最内层才进入生成的绑定和业务实现，最终返回拦截链选定的响应体。 */
    suspend fun dispatch(
        name: String,
        principal: Principal?,
        body: String,
        interceptors: List<RpcInterceptor>,
        context: RequestContext,
    ): String {
        requireCallable(name, principal)
        return runInterceptors(interceptors, context) { RpcResponse(dispatch(name, principal, body)) }.body
    }
}

private fun httpInput(
    route: Route,
    path: Map<String, String>,
    query: Map<String, List<String>>,
    body: RpcPayload?,
): RpcPayload {
    val descriptor = route.input
    val fields = linkedMapOf<String, JsonElement>()
    val parsedBody = body?.let {
        try {
            it.element()
        } catch (_: SerializationException) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
    }
    for (parameter in route.route.parameters) {
        val index = descriptor.getElementIndex(parameter.field)
        check(index >= 0) { "HTTP route references unknown field ${parameter.field}" }
        val field = descriptor.getElementDescriptor(index)
        when (parameter.location) {
            ParameterLocation.BODY -> {
                if (parsedBody == null) {
                    if (descriptor.isElementOptional(index)) continue
                    if (field.isNullable) {
                        fields[parameter.field] = JsonNull
                        continue
                    }
                    throw RpcFailure(RpcError.INVALID_REQUEST)
                }
                fields[parameter.field] = parsedBody
            }
            ParameterLocation.PATH -> {
                val value = path[parameter.name] ?: throw RpcFailure(RpcError.INVALID_REQUEST)
                fields[parameter.field] = JsonPrimitive(value)
            }
            ParameterLocation.QUERY -> {
                val values = query[parameter.name].orEmpty()
                if (values.isEmpty()) {
                    if (descriptor.isElementOptional(index)) continue
                    if (field.isNullable) {
                        fields[parameter.field] = JsonNull
                        continue
                    }
                    throw RpcFailure(RpcError.INVALID_REQUEST)
                }
                fields[parameter.field] = if (field.kind == StructureKind.LIST) {
                    JsonArray(values.map(::JsonPrimitive))
                } else {
                    if (values.size != 1) throw RpcFailure(RpcError.INVALID_REQUEST)
                    JsonPrimitive(values.single())
                }
            }
        }
    }
    return RpcPayload(JsonObject(fields))
}

/** 调用者使用同一个上下文执行有序拦截链，返回最外层拦截器选定的响应；异常和取消不经过额外包装。 */
suspend fun runInterceptors(
    interceptors: List<RpcInterceptor>,
    context: RequestContext,
    dispatch: suspend () -> RpcResponse,
): RpcResponse {
    suspend fun execute(index: Int): RpcResponse =
        if (index == interceptors.size) dispatch() else interceptors[index].intercept(context) { execute(index + 1) }
    return execute(0)
}
