# kotandem-core

KoTandem 的最小核心抽象层，不依赖任何传输引擎、数据库驱动或构建工具，面向全部服务端与客户端目标编译（`jvm`、`macosArm64`、`linuxX64`、`linuxArm64`、`iosArm64`、`iosSimulatorArm64`、`js`）。

## 包与职责

| 包 | 核心类型与职责 |
|---|---|
| `io.kotandem.core.config` | `Configuration`、`InvalidSetting`，提供统一配置读取与字段错误编码 |
| `io.kotandem.core.context` | `Principal`、`RequestContext`、`Deadline`、`TenantId`、`TenantContext`，协程级身份、追踪、租户与截止期限传播 |
| `io.kotandem.core.lifecycle` | `ModuleKey`、`Modules`、`withModules`、`Plugin`、`withPlugins`、`Resource`、`ResourceRegistry`，按拓扑顺序启动并逆序释放资源 |
| `io.kotandem.core.health` | `HealthCheck`、`HealthRegistry`、`HealthProbe`（`LIVENESS` / `READINESS` / `STARTUP`）与状态聚合 |
| `io.kotandem.core.resilience` | `CircuitBreaker`、`Bulkhead`、`RetryBudget`、`RateLimiter` 与降级辅助 |
| `io.kotandem.core.logging` | 类型化运行日志事件 `Event` 与 `EventSink` 端口 |
| `io.kotandem.core.audit` | 白名单审计事件 `AuditEvent`、`AuditLog` 与 `AuditSink` 端口 |
| `io.kotandem.core.error` | 基础错误分类抽象 |

详细边界与使用约定见 [工程架构与分层规范](../docs/engineering/README.md) 与 [框架通用能力](../docs/engineering/framework-capabilities.md)。

## 验证

```sh
./gradlew -PkoTarget=jvm :kotandem-core:jvmTest
```
