# 路由分组与响应格式

本轮在不改变现有 RPC 行为的前提下，增加了共享契约的 HTTP 路由声明、服务端嵌套分组和可替换的响应编解码器。路由描述与响应编解码器都由生成器写入 `Procedure`，客户端和服务端使用同一份协议元数据。

## 1. 共享契约声明路由

现有 `@RpcMethod` 保持不变。名称可以是原有的点分形式，也可以是单段名称；`@RpcGroup` 为接口内的方法统一加前缀。

```kotlin
import io.kotandem.contract.codec.RpcMethod
import io.kotandem.contract.route.RpcGroup

@RpcGroup("user")
interface UserRpc {
    @RpcMethod("get")            // 稳定过程名 user.get，路径 /rpc/user.get
    suspend fun get(id: String): UserDto
}
```

HTTP 路由使用接口上的 `@Group` 和方法上的 `@Get`、`@Post`、`@Put`、`@Patch`、`@Delete`。省略方法路径时，路由挂在 Group 的根上；没有 `@Group` 时直接使用方法路径，不需要额外配置。

```kotlin
import io.kotandem.contract.route.Group
import io.kotandem.contract.route.Get
import io.kotandem.contract.route.Put
import io.kotandem.contract.route.Path
import io.kotandem.contract.route.Query
import io.kotandem.contract.route.Body

@Group("/user")
interface UserHttpApi {
    @Get("/{id}")
    suspend fun getUser(@Path id: String, @Query("fields") fields: String?): UserDto

    @Put("/{id}")
    suspend fun updateUser(@Path id: String, @Body request: UpdateUserRequest): UserDto
}

interface CommonApi {
    @Get("/ping")
    suspend fun ping(): String
}
```

- 路径模板中的 `{name}` 必须与 `@Path` 参数一一对应；`@Path` 和 `@Query` 可以用一个字符串字面量改外部名称，默认使用参数名。
- 每个 HTTP 方法的参数都要标注 `@Path`、`@Query` 或 `@Body`，一个方法至多一个 `@Body`。查询参数声明为集合时，同名查询值按顺序组成数组。
- HTTP 方法的参数仍是生成请求类的字段。客户端仍调用 `rpc.call(method, request)`，由 `Procedure.route` 决定拼装 URL 还是使用旧 `/rpc/{name}` 入口。
- 一个接口内的 HTTP 与 `@RpcMethod` 不能混用，现有流式订阅接口仍只使用 RPC 的 `Flow` 声明。
- 接口路径与 HTTP 方法构成唯一端点；两条路由使用相同的方法和路径会在 `RpcRouter` 创建时被拒绝。

HTTP 路由的内部稳定过程标识由接口名去掉 `Api` 后缀再转为 snake_case，与方法名同样转换后拼接：`UserHttpApi.getUser` 对应 `user_http_api.get_user`。标识不随 `@Group` 或 HTTP 路径变化，幂等记录、监控、重试名单和权限调用继续使用这个标识。需要长期稳定时，修改接口名或方法名应视为契约变更并通过契约兼容性检查确认。

## 2. 服务端嵌套分组与客户端前缀

服务端的 `Bindings` 增加 `group`，可多层嵌套，块退出后恢复外层前缀。

```kotlin
kotandem(...) {
    group("/api") {
        group("/v1") {
            bindUserHttpApi { actor -> UserHttpService(actor, users) }
        }
    }
}
```

前缀只影响块内登记且声明为 HTTP 的路由，`@RpcMethod` 仍使用 `/rpc/{稳定过程名}`。服务端 `group` 只接受以 `/` 开头的字面量前缀，不能包含占位符。客户端通过 `ClientConfig.routePrefix` 提供相同前缀：

```kotlin
KoTandemClient.create(endpoint) {
    routePrefix("/api/v1")
    token { accessToken }
}
```

两端前缀必须由应用保持一致，框架不会从服务端自动发现。嵌套 group 的顺序、前缀拼接以及生成的路由路径都会保存在 `RpcRouter.httpRoutes`，入口按该列表向 Ktor 注册。

## 3. 响应编解码器

`Procedure.policy.responseCodec` 决定单次调用的成功和失败包装，`ResponseCodec` 负责双向转换：

```kotlin
interface ResponseCodec {
    fun encodeSuccess(value: JsonElement, context: ResponseContext): String
    fun encodeFailure(error: ErrorBody, context: ResponseContext): String
    fun decodeSuccess(body: String): JsonElement
    fun decodeFailure(body: String, status: Int): ErrorBody?
}
```

内置实现：

| 编解码器 | 成功正文 | 失败正文 |
|---|---|---|
| `RawResponseCodec` | 业务 DTO 原文 | 现有 `ErrorBody` |
| `StandardResponseCodec` | `code=0`、`message="success"`、`data`、`requestId`、`timestamp` | 数值错误码、`message`、`data=null`、`requestId`、`timestamp`，有字段错误时附带 `fields` |

数值错误码由 `StandardResponseCodes` 映射，`invalid_request` 为 `40001`，其余见该对象。HTTP 状态码保持真实语义，不因包装改成 200。`ApiResponse<T>` 是标准信封的公开类型；`ResponseContext` 只含请求标识、时间和过程名，每次都按本次请求重新生成。

在共享接口上可以用方法级或接口级的注解。方法级覆盖接口级；没有声明时使用应用默认值。

```kotlin
@StandardResponse
@Group("/user")
interface UserHttpApi {
    @Get("/count")
    @RawResponse
    suspend fun count(): Long

    @ResponseFormat(MyResponseCodec::class)
    @Get("/{id}")
    suspend fun getUser(@Path id: String): UserDto
}
```

- `@RawResponse`、`@StandardResponse`、`@ResponseFormat(Codec::class)` 可用于接口或方法。`@ResponseFormat` 的参数必须显式导入且指向实现 `ResponseCodec` 的无参单例对象。
- 应用级默认值在服务端通过 `kotandem(..., defaultResponseCodec = StandardResponseCodec)` 或 `KoTandemApplication.responses { default(StandardResponseCodec) }` 设置；客户端通过 `ClientConfig.responseCodec(StandardResponseCodec)` 设置。两端必须配置相同的协议，否则客户端无法解包。
- 幂等存储保存业务值的原始 JSON，重放时按当次请求的 `requestId` 和时间重新包装。`fields` 仍只包含公开字段名和稳定错误码，不包含输入值。
- 响应只作用于单次 HTTP 调用；WebSocket 订阅帧继续使用原有游标、快照和去重协议。拦截器仍操作原始 JSON 响应体。
- 现有 RPC 默认使用 `RawResponseCodec`，不改变旧客户端兼容性。
- 单次 HTTP 的路径、查询、正文和已解码的 CBOR 直接以 JSON 树交给绑定。原始 JSON RPC 保留输入文本。无幂等键和拦截器时，包装响应直接取得业务值的 JSON 树。存在文本拦截器或幂等存储时，仍以最终选定的文本为准，包装前解析一次。

## 4. Group 级能力

`Bindings.group` 块内可以配置当前作用域的认证、授权、限流、中间件和默认响应格式，嵌套 group 按外到内累积。块退出后恢复外层配置。

```kotlin
group("/admin") {
    authenticate()
    requireRole("admin")
    requirePermission("reports:write")
    rateLimit(100)
    middleware(auditInterceptor)
    responseFormat(StandardResponseCodec)
    group("/users") { bindUserAdminApi { actor -> UserAdminService(actor, users) } }
}
```

- `authenticate()` 要求块内所有方法已认证。此时登记 `@Anonymous` 或 `bindPublic` 会在启动前失败，不能在子组静默取消父组要求。
- `requireRole` 与 `requirePermission` 每层是一个“至少一个”的集合，多层以及方法自己的 `@RequireRole`／`@RequirePermission` 必须同时满足，不能用方法声明覆盖父组。`@RequireRole` 和 `@RequirePermission` 现在也可以写在接口上，生成器把它变成共享的代理资格集合。
- `middleware(interceptor)` 按登记顺序加入当前作用域，位于应用全局拦截器之后；父子组都登记时先父后子。仍是原来的 `RpcInterceptor` 契约。
- `rateLimit(requests, windowMillis = 60_000)` 为当前作用域创建一个进程内固定窗口，作用域内端点共享计数，超限返回 `RATE_LIMITED`。计数在认证和路由存在性检查之后；它是单实例基础能力，不跨进程共享，也没有分布式配额。
- `bindStream` 在注册时也继承 Group 的角色组和权限组，并把组限流器用于每次建立订阅；WS、SSE 的首次连接和重连都会消耗一次订阅级名额。`responseFormat` 只作用于一元调用，不改变订阅帧。
- `responseFormat(codec)` 只填入尚未在共享契约声明编解码器的方法。它只改变服务端实际输出，客户端必须自行配置相同格式；需要双端自动一致时应优先使用共享注解。
- 接口前缀 `@Group` 仍只作用于 HTTP 路由；`@RpcMethod` 使用 `/rpc/{稳定过程名}`。

## 5. 当前边界

生成器仍要求接口内全部方法同为 HTTP 或 RPC，响应编解码器不用于 `Flow` 订阅。Group 级能力只在单进程内生效；限流不是分布式配额。数据库方言、SQLite 与 MySQL 适配器及各自的验收边界见[数据库方言与适配器](database-adapters.md)。

## 6. 其他 HTTP 扩展

`POST /rpc/batch` 按数组顺序执行 `RpcBatchItem`，每项沿用其 `Procedure` 的方法授权、幂等、响应编解码器和拦截器，并以 `RpcBatchResponse` 保留各位置结果；`GET /events/{procedure}` 是 `Flow` 订阅的 SSE 出口；`Content-Type`／`Accept` 的 CBOR 选择与 `Content-Encoding` 的 gzip 协商也作用于 RPC 响应。这些扩展不改变旧 `/rpc/{name}`、`/sync/{procedure}` 和默认 JSON 响应。协议细节、客户端 API 与限制见[框架通用能力](framework-capabilities.md)。

## 7. 业务错误（BusinessError）

框架错误仍由 `RpcError` 枚举定义。应用可以声明自己的稳定业务错误：

```kotlin
enum class OrderError(override val code: String, override val status: Int) : BusinessError {
    ORDER_NOT_FOUND("order_not_found", 404),
    STOCK_INSUFFICIENT("stock_insufficient", 409),
}

throw BusinessException(OrderError.ORDER_NOT_FOUND, listOf(FieldViolation("id", "missing")))
```

- `BusinessError.code` 必须是 1 至 64 个字符的小写稳定编码（`[a-z][a-z0-9_]{0,63}`），`status` 默认 400，可覆盖为 4xx/5xx。服务端在单元、批量、WS 和 SSE 路径把业务错误写为 `ErrorBody.code`，HTTP 状态使用业务错误声明的 `status`；字段违规随 `fields` 返回。业务错误优先于 `mapFailure` 的通用异常分类。
- 客户端收到已知的 `RpcError` 编码时仍抛 `RpcFailure`；收到其他合法编码时抛 `BusinessFailure`，其 `code` 保留服务端稳定编码，`fields` 保留字段违规，HTTP 路径的 `status` 为实际状态。订阅帧没有 HTTP 状态，`status` 为 null。
- 文件传输客户端的 HTTP 错误也按同一规则恢复：未知但合法且与 HTTP 状态匹配的业务码返回 `BusinessFailure` 并保留 `fields`；已知 `RpcError` 仍沿用按状态兜底的兼容映射。
- `StandardResponseCodec` 用信封 `message` 保存稳定错误码，因此自定义业务错误在标准响应格式下也能被客户端恢复为 `BusinessFailure`。`BusinessErrorRegistry` 可在启动时登记错误枚举，校验编码合法、状态范围、应用内部重复以及和 `RpcError` 的冲突。
- **未实现**：国际化错误文案、OpenAPI 自动错误文档、生成器从 `BusinessError` 枚举生成类型化客户端错误。

## 8. API 版本与废弃元数据

`io.kotandem.contract.route` 提供两个只进入编译期契约的注解：

```kotlin
@ApiVersion("v1")
@Group("/users")
interface UserApi {
    @DeprecatedApi(since = "1.2.0", replacement = "getUserV2")
    @Get("/{id}")
    suspend fun getUser(@Path id: Long): UserDto
}
```

- `@ApiVersion` 可以写在接口（所有方法继承）或方法（覆盖接口值）上。版本标签只允许 `[A-Za-z0-9][A-Za-z0-9._-]{0,31}`。
- `@DeprecatedApi` 必须显式导入，`since` 必填，`replacement` 可选；两者的变化会被契约清单保存并作为不兼容变更报告。
- 契约清单保存 `apiVersion`、`deprecatedSince`、`deprecatedReplacement`；OpenAPI 输出 `x-kotandem-api-version`、`deprecated: true` 和 `x-kotandem-deprecated`。
- 生成器把这些字段写入 `RpcMethodPolicy`；服务端 `RpcTrace` 在完成回调中包含相同字段，应用可在 `onTrace` 中统计废弃接口调用。
- 不兼容检查会把版本或废弃信息变化视为契约变化，即使路由路径不变。生成的 TypeScript 接口方法带 `@deprecated ...` JSDoc，Swift 协议方法带 `@available(*, deprecated, message: ...)`。
- **未实现**：按版本自动路由、内置废弃接口调用计数，以及版本移除前的调用情况检查。
