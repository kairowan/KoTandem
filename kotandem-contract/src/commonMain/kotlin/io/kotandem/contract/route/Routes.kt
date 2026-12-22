package io.kotandem.contract.route

/** 给接口内所有 HTTP 方法加上共享路径前缀，例如 `@Group("/user")`。 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class Group(val path: String)

/** 给 `@RpcMethod` 的短名称加上稳定的点分过程前缀。 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class RpcGroup(val name: String)

/** 把方法声明为 HTTP GET 路由；省略路径时挂在接口 Group 的根上。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Get(val path: String = "")

/** 把方法声明为 HTTP POST 路由；省略路径时挂在接口 Group 的根上。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Post(val path: String = "")

/** 把方法声明为 HTTP PUT 路由；省略路径时挂在接口 Group 的根上。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Put(val path: String = "")

/** 把方法声明为 HTTP PATCH 路由；省略路径时挂在接口 Group 的根上。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Patch(val path: String = "")

/** 把方法声明为 HTTP DELETE 路由；省略路径时挂在接口 Group 的根上。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Delete(val path: String = "")

/** 绑定 URL 路径模板中的同名或指定名称占位符。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Path(val name: String = "")

/** 绑定查询参数；多个同名值按声明类型解码为集合。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Query(val name: String = "")

/** 把 HTTP JSON 请求体作为参数值；每个方法至多一个。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Body

/** 区分共享过程标识的内部行为与外部 HTTP 访问方式。 */
enum class RouteKind { RPC, HTTP }

/** 仅由 HTTP 路由声明的请求方法。 */
enum class HttpMethod { GET, POST, PUT, PATCH, DELETE }

/** 声明参数从 URL 路径、查询串还是 JSON 正文取值。 */
enum class ParameterLocation { PATH, QUERY, BODY }

/** 描述一个请求字段的外部位置与名称，不包含值。 */
data class RouteParameter(
    val field: String,
    val location: ParameterLocation,
    val name: String = field,
)

/**
 * 描述过程的传输方式。RPC 保留 `/rpc/{过程名}` 入口，HTTP 使用独立的方法与路径模板；
 * 两者共用同一过程编号、身份、拦截器和幂等边界。
 */
data class ProcedureRoute(
    val kind: RouteKind = RouteKind.RPC,
    val method: HttpMethod = HttpMethod.POST,
    val path: String = "",
    val parameters: List<RouteParameter> = emptyList(),
) {
    init {
        val fields = parameters.map { it.field }
        require(fields.distinct().size == fields.size) { "Duplicate route parameter field" }
        require(parameters.all { it.field.matches(Regex("[a-z][A-Za-z0-9]*")) }) { "Invalid route parameter field" }
        require(parameters.all { it.name.matches(Regex("[A-Za-z][A-Za-z0-9_]*")) }) { "Invalid route parameter name" }
        if (kind == RouteKind.RPC) {
            require(parameters.isEmpty() && path.isEmpty()) { "RPC routes use the shared request body" }
        } else {
            require(path.startsWith("/") && !path.contains('?') && !path.contains('#') && !path.contains(' ')) {
                "HTTP route path must start with / and contain no query, fragment or whitespace"
            }
            val placeholders = Regex("\\{([A-Za-z][A-Za-z0-9_]*)}").findAll(path).map { it.groupValues[1] }.toList()
            require(placeholders.distinct().size == placeholders.size) { "Duplicate HTTP path placeholder" }
            val pathNames = parameters.filter { it.location == ParameterLocation.PATH }.map { it.name }
            require(pathNames.distinct().size == pathNames.size) { "Duplicate path parameter" }
            require(placeholders.toSet() == pathNames.toSet()) {
                "HTTP path placeholders must match @Path parameters"
            }
            require(parameters.count { it.location == ParameterLocation.BODY } <= 1) {
                "An HTTP method accepts at most one @Body parameter"
            }
        }
    }
}

/** 用 HTTP 方法与路径模板构造路由描述，便于生成的代码保持可读。 */
fun httpRoute(method: HttpMethod, path: String, vararg parameters: RouteParameter): ProcedureRoute =
    ProcedureRoute(RouteKind.HTTP, method, path, parameters.toList())

/** 拼接接口路径、Group 前缀与全局挂载前缀，保留前导斜杠并去掉重复边界。 */
fun joinRoutePath(vararg parts: String): String {
    val pieces = parts.mapNotNull { part ->
        val trimmed = part.trim('/')
        trimmed.takeIf { it.isNotEmpty() }
    }
    return "/" + pieces.joinToString("/")
}
