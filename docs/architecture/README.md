# KoTandem 架构图册

**Native Backend. Shared Kotlin. No JVM.**

KoTandem 的核心承诺是让开发者只维护一份 **Kotlin 公开契约**。客户端按这份契约发起调用与离线缓存，服务端按同一份契约实现业务，并直接编译为 Linux / macOS 原生二进制程序。界面、私有实体与授权决策保持严格隔离。

> 当前已验证能力与成熟度见 [路线图与能力成熟度](../engineering/roadmap-status.md)，最新基准数据见 [性能基准与对比](../benchmarks.md)，工程分层与生命周期规范见 [工程架构规范](../engineering/README.md)。

![KoTandem 总体架构总览](01-architecture.svg)

| 编号 | 图册主题 | 解决的核心问题 | 矢量图 |
|---|---|---|---|
| **01** | **总体架构总览** | 共享契约如何贯通多端客户端与无 JVM 原生后端（Ktor CIO / 可选 Rust 传输）及外部存储？ | [01-architecture.svg](01-architecture.svg) |
| **02** | **编译期代码生成与模块分层** | 一份契约如何零反射产出 6 类代码与 SDK？框架模块如何保持严格单向无环依赖？ | [02-codegen-and-modules.svg](02-codegen-and-modules.svg) |
| **03** | **实时订阅与离线优先数据流** | 移动端 Room 离线写队列、幂等重放、单飞续期与 WebSocket/SSE 游标推送如何闭环协作？ | [03-realtime-and-offline.svg](03-realtime-and-offline.svg) |
| **04** | **原生生产部署与可观测拓扑** | 多实例无 JVM 后端、三库/Redis、配置热重载与 Prometheus/OTLP 日志链路如何协作？ | [04-deployment-topology.svg](04-deployment-topology.svg) |

## 用一份契约理解四个边界

以下是开发者在共享模块 `commonMain` 中维护的典型契约（当前可编译样例见 [UserApi.kt](../../samples/user-contract/src/commonMain/kotlin/io/kotandem/feature/user/contract/api/UserApi.kt) 与 [UserUpdates.kt](../../samples/user-contract/src/commonMain/kotlin/io/kotandem/feature/user/contract/api/UserUpdates.kt)）：

```kotlin
/**
 * Project Name: KoTandem
 * Class Name: UserDto
 * Description: 只暴露允许多端读取的用户公开资料。
 */
@Serializable
data class UserDto(
    val id: String,
    val username: String,
    val avatar: String? = null,
)

/**
 * Project Name: KoTandem
 * Class Name: UpdateUserRequest
 * Description: 限定客户端可以更新的用户字段。
 */
@Serializable
data class UpdateUserRequest(val username: String)

/**
 * Project Name: KoTandem
 * Class Name: UserApi
 * Description: 为客户端调用和服务端实现提供同一份用户查询与更新契约。
 */
interface UserApi {
    @RpcMethod("v1.user.get")
    suspend fun getUser(id: String): UserDto

    @RpcMethod("v1.user.update")
    @Idempotent
    suspend fun updateUser(id: String, request: UpdateUserRequest): UserDto
}
```

1. **源码共享、构建期生成**：业务模块拥有契约接口与 DTO，`kotandem-codegen` 在构建期通过 Kotlin PSI 静态生成客户端代理、服务端路由绑定、`contract.json` 兼容门禁、OpenAPI 3.1 与 TypeScript / Swift SDK，生产运行时零反射。
2. **跨版本兼容**：新增可选字段保留默认值，客户端容忍未知字段；构建期校验 `contract.json` 兼容门禁，拦截破坏性变更。
3. **默认拒绝与读写隔离**：服务端以当前身份复核授权与写入白名单，密码散列等私有字段仅停留在服务端实体，绝不泄漏到公开 DTO 或订阅推送。
4. **有序同步与离线收敛**：写操作携带 `Idempotency-Key` 并在事务内持久化幂等响应；订阅通过单调游标补发并去重，多实例通过 PostgreSQL 分区 `LISTEN/NOTIFY`（或 SQLite/MySQL 轮询）协同推送。

## 关键技术取舍

| 维度 | KoTandem 当前取舍 | 说明 |
|---|---|---|
| **运行时与传输** | Kotlin/Native + Ktor CIO（默认），样例后端支持可选 Rust 多线程传输 | 无 JVM、单文件部署、~25 MB 级内存；Rust 传输用于持续逼近 Go 的高并发吞吐与亚毫秒 P99 |
| **依赖装配** | 编译期静态生成 `GeneratedModules` + `ModuleKey<T>` 显式注册 | 零类路径扫描、启动前校验循环/缺失依赖、关闭时逆序释放资源 |
| **持久化与缓存** | 共享类型化仓储 + 原生三库（PG `libpq` / SQLite / MySQL）+ 原生 Redis | 显式版本化 SQL 迁移 + 启动期目录校验，拒绝隐式自动建表 |
| **多端离线** | `OfflineRepository` + `OfflineWriteQueue` + Android Room / WorkManager / 平台钥匙串 | 断网不丢写操作、冲突显式人工确认、Refresh Token 单飞轮换 |
| **可观测性** | 白名单结构化日志 + Prometheus `/metrics` + OTLP HTTP 批导出 + 文件审计 | 严禁泄露凭证、请求体、SQL 参数或原始异常栈 |
