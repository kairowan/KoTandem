# Tutorial 02: Write One Contract — RPC, HTTP Groups, Validation & Business Errors

KoTandem is **Contract-First**: API signatures, validation rules, response envelopes, and typed business errors are written once in the `contract` module and compiled into both server and client code — eliminating stale API docs, mismatched JSON keys, and duplicated validation logic.

## 1. Define RPC Contracts & Security Policies

The default style uses `@RpcMethod("v1.<domain>.<action>")` paired with policy annotations directly on the contract:

```kotlin title="OrderApi.kt · RPC Contract Example"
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

    @RpcMethod("v1.order.create") // @tip: Generates `POST /rpc/v1.order.create` and a strongly typed client method
    @Idempotent // @tip: Client automatically attaches and reuses `Idempotency-Key`; server deduplicates inside the transaction to prevent duplicate orders
    @RequireRole("member") // @tip: Declarative role gate; callers lacking the `member` role receive `403 FORBIDDEN` immediately
    suspend fun createOrder(request: CreateOrderRequest): OrderDto
}
```

These annotations are not passive docs — codegen turns them directly into runtime guarantees:

- **`@ReadOnly`**: explicitly marks side-effect-free queries.
- **`@Idempotent`**: clients generate and reuse an `Idempotency-Key` header per logical operation; the server deduplicates by principal + key inside the database transaction so network retries never create duplicate orders.
- **`@RequireRole` / `@RequirePermission` / `@Anonymous`**: endpoints **deny unauthenticated requests by default**; only operations explicitly annotated with `@Anonymous` (such as login or registration) allow unauthenticated access.

## 2. Standard REST / HTTP Grouped Routes

When exposing RESTful paths to browsers or external partners, use `@Group` + `@Get`/`@Post` + `@Path`/`@Query`/`@Body`, or scaffold one with the CLI:

```sh
./kotandem generate feature catalog --http
```

Generated contract shape:

```kotlin
@Group("/api/v1/catalog")
interface CatalogApi {
    @Get("/{id}")
    @ReadOnly
    suspend fun getCatalog(@Path("id") id: String): CatalogDto
}
```

> [!TIP]
> Whether you choose `@RpcMethod` or HTTP `@Get`/`@Post`, client proxies, server route binders, OpenAPI 3.1 exports, and TypeScript/Swift SDKs all read the exact same contract metadata. See [Routing & Response Formats](../../engineering/routing-and-responses.md).

## 3. Zero-Reflection Validation & Typed Business Errors

Annotate DTO and Request properties directly to generate reflection-free validators at compile time — the server rejects invalid payloads before entering business logic, and clients (e.g. before enqueuing offline writes) reuse the exact same constraints:

```kotlin title="CreateOrderRequest.kt · Zero-Reflection Compile-Time Validation"
@Serializable
data class CreateOrderRequest(
    @Length(min = 3, max = 64) // @tip: Shared length validation enforced at the server boundary and before client offline queueing
    @Matches("[a-zA-Z0-9_-]+") // @tip: Restricts identifier character set to block malformed inputs early
    val skuId: String,
    @Range(min = 1, max = 99) // @tip: Numeric range failures return structured `FieldViolation` entries
    val quantity: Int,
)
```

For expected domain failures (such as out-of-stock or expired coupons), throw `BusinessFailure` with a `BusinessError` rather than leaking raw exception stack traces:

```kotlin
val OutOfStock = BusinessError(
    code = "ORDER_OUT_OF_STOCK",
    status = 409,
    message = "Requested item is out of stock",
)

// Thrown on the server; structured error codes are preserved across single RPC, batch, WebSocket, and SSE
throw BusinessFailure(OutOfStock)
```

## 4. Compatibility Gating & Cross-Language SDK Export

On every build, `checkContractCompatibility` compares the current contract against the checked-in `contract/contract.json` baseline:

- **Allowed evolution**: adding optional fields (with defaults) or adding new methods.
- **Blocked breaking changes**: removing existing routes, changing field types, tightening required fields, or altering parameter bindings.

Without even starting the server, the CLI exports OpenAPI specs and multi-language SDKs directly from `contract.json`:

```sh
# Inspect route policies and DTO shapes offline
./kotandem inspect v1.order.create

# Export OpenAPI 3.1.0 spec (pass --check for CI gating)
./kotandem openapi --contract contract/contract.json --out openapi.json

# Generate zero-dependency TypeScript and Swift clients
./kotandem sdk --language typescript --out sdk/typescript
./kotandem sdk --language swift --out sdk/swift
```

You can also drop `contract.json` into the [Online Debugger & Contract Explorer](../../../debugger/?lang=en) to inspect parameter constraints and generate `curl` / Kotlin call snippets instantly.

---

← Previous: [Tutorial 01: Build a Full-Stack App in 5 Minutes](01-quickstart.md) · **Next Chapter**: [Tutorial 03: Tri-Database Persistence, Explicit Migrations, Typed Repositories & Redis](03-database-and-cache.md) →
