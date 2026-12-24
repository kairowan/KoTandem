# 教程 02：只写一份契约——RPC、HTTP 分组、校验与业务错误

KoTandem 的核心设计理念是 **Contract-First（契约优先）**：接口签名、请求约束、响应信封与业务错误只在 `contract` 模块写一次，编译期自动生成服务端与客户端代码，从源头杜绝“接口文档过时、字段名拼错、双端校验不一致”。

## 1. 定义 RPC 契约与安全策略

默认风格使用 `@RpcMethod("v1.<domain>.<action>")`，配合策略注解把接口语义直接声明在契约上：

```kotlin title="OrderApi.kt · RPC 契约示例"
package dev.example.shop.contract.api

import dev.example.shop.contract.dto.OrderDto
import dev.example.shop.contract.request.CreateOrderRequest
import io.kotandem.contract.codec.Idempotent
import io.kotandem.contract.codec.ReadOnly
import io.kotandem.contract.codec.RequireRole
import io.kotandem.contract.codec.RpcMethod

interface OrderApi {
    @RpcMethod("v1.order.get")
    @ReadOnly
    suspend fun getOrder(id: String): OrderDto

    @RpcMethod("v1.order.create") // @tip: 生成 `POST /rpc/v1.order.create` 与强类型客户端方法
    @Idempotent // @tip: 客户端自动附带并复用 `Idempotency-Key`，服务端在事务内去重防止重复下单
    @RequireRole("member") // @tip: 声明式角色门禁，未持有 `member` 角色的调用直接返回 `403 FORBIDDEN`
    suspend fun createOrder(request: CreateOrderRequest): OrderDto
}
```

这些注解不只是文档，它们会在编译期直接转化为运行期行为：

- **`@ReadOnly`**：明确标记无副作用查询。
- **`@Idempotent`**：客户端自动为每次逻辑调用生成并复用 `Idempotency-Key` 请求头；服务端在持久化事务内按主体与键去重，断网重试不会重复下单。
- **`@RequireRole` / `@RequirePermission` / `@Anonymous`**：默认**拒绝未认证请求**，只有显式声明 `@Anonymous` 的接口（如登录、注册）才允许匿名访问。

## 2. 同时支持标准 REST / HTTP 分组路由

如果你需要面向外部系统或浏览器直接暴露 RESTful 路径，可以使用 `@Group` + `@Get`/`@Post` + `@Path`/`@Query`/`@Body`，甚至用 CLI 一键生成：

```sh
./kotandem generate feature catalog --http
```

生成的契约形态如下：

```kotlin
@Group("/api/v1/catalog")
interface CatalogApi {
    @Get("/{id}")
    @ReadOnly
    suspend fun getCatalog(@Path("id") id: String): CatalogDto
}
```

> [!TIP]
> 无论采用 `@RpcMethod` 还是 HTTP `@Get`/`@Post`，客户端代理、服务端绑定、OpenAPI 3.1 导出和 TypeScript/Swift SDK 生成都走同一套契约元数据。详见[路由分组与响应格式](../engineering/routing-and-responses.md)。

## 3. 零反射参数校验与类型化业务错误

在 DTO 和 Request 上直接声明校验注解，编译期会生成无反射校验器——服务端在进入业务前自动拦截非法请求，客户端（如离线队列入队前）也能复用同一套校验规则：

```kotlin title="CreateOrderRequest.kt · 编译期零反射校验"
@Serializable
data class CreateOrderRequest(
    @Length(min = 3, max = 64) // @tip: 服务端入口与客户端离线入队前共用同一份长度校验规则
    @Matches("[a-zA-Z0-9_-]+") // @tip: 严格限制标识符字符集，防止异常输入进入业务层
    val skuId: String,
    @Range(min = 1, max = 99) // @tip: 数值区间校验失败直接返回结构化字段违规列表 `FieldViolation`
    val quantity: Int,
)
```

对于可预期的业务异常（如库存不足、优惠券过期），使用 `BusinessError` / `BusinessFailure` 而不是把原始异常堆栈抛给客户端：

```kotlin
val OutOfStock = BusinessError(
    code = "ORDER_OUT_OF_STOCK",
    status = 409,
    message = "Requested item is out of stock",
)

// 服务端抛出，单次 RPC / 批量 / WebSocket / SSE 都会保留结构化错误码传回客户端
throw BusinessFailure(OutOfStock)
```

## 4. 契约兼容性门禁与跨语言导出

每次构建时，Gradle 任务 `checkContractCompatibility` 会把最新契约与 `contract/contract.json` 基线比对：

- **允许的平滑演进**：新增可选字段（带默认值）、新增接口方法。
- **自动阻断的破坏性变更**：删除已有路由、修改字段类型、收紧必填项或改动参数绑定。

同时，无需启动后端，CLI 可以直接从同一份 `contract.json` 导出标准文档和多语言客户端：

```sh
# 离线预览路由策略与 DTO 结构
./kotandem inspect v1.order.create

# 导出 OpenAPI 3.1.0 文档（--check 可用于 CI 门禁）
./kotandem openapi --contract contract/contract.json --out openapi.json

# 生成零运行时依赖的 TypeScript / Swift 客户端
./kotandem sdk --language typescript --out sdk/typescript
./kotandem sdk --language swift --out sdk/swift
```

你也可以把 `contract.json` 直接拖入 [在线调试台与契约浏览器](../../debugger/)，即时查看参数约束并生成 `curl` / Kotlin 调用代码。

---

← 上一章：[教程 01：5 分钟跑通全栈应用](01-quickstart.md) · **下一章**：[教程 03：三库持久化、显式迁移、类型化仓储与 Redis](03-database-and-cache.md) →
