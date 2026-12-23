# kotandem-contract

KoTandem 的共享契约协议模块。客户端、原生服务端与构建期生成器都以本模块的注解与公开协议类型为共同约束，**不包含任何服务端实体、私钥或内部实现**，面向全部客户端与服务端目标编译。

## 包与职责

| 包 | 核心类型与职责 |
|---|---|
| `io.kotandem.contract.codec` | `@RpcMethod`、`@ReadOnly`、`@Idempotent`、`@Anonymous`、`Procedure`、JSON 兼容策略 `requestJson` / `responseJson` |
| `io.kotandem.contract.route` | `@Group`、`@RpcGroup`、`@Get` / `@Post` / `@Put` / `@Patch` / `@Delete`、`@Path` / `@Query` / `@Body`、`ProcedureRoute` 与 API 生命周期注解 |
| `io.kotandem.contract.validation` | `@NotBlank`、`@Length`、`@NoControlCharacters`、`@Trimmed`、`@Range`、`@Size`、`@Matches` 与无反射 `RequestValidator` |
| `io.kotandem.contract.authorization` | `@RequireRole`、`@RequirePermission`、`@RequireAnyRole`、`@RequireAnyPermission` |
| `io.kotandem.contract.response` | `ResponseCodec`、`RawResponseCodec`、`StandardResponseCodec` |
| `io.kotandem.contract.error` | `KoTandemException`、`RpcError`、`RpcFailure`、`ErrorBody`、`BusinessError`、`BusinessFailure`、`BusinessErrorRegistry` |
| `io.kotandem.contract.declarative` | 声明式缓存、限流、审计与 `@Scheduled` 契约注解 |
| `io.kotandem.contract.mapping` | 显式无反射 DTO `@Mapper` 注解 |

延伸阅读：[路由分组与响应格式](../docs/engineering/routing-and-responses.md) · [业务错误](../docs/engineering/business-errors.md) · [API 生命周期](../docs/engineering/api-lifecycle.md)

## 验证

```sh
./gradlew -PkoTarget=jvm :kotandem-contract:jvmTest
```
