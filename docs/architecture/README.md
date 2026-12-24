# KoTandem 目标架构图册

**Native Backend. Shared Kotlin. No JVM.**

KoTandem 的核心承诺是让开发者只维护一份 **Kotlin 公开契约**。客户端按这份契约发起调用，服务端按同一份契约实现业务，并编译为 Linux 原生程序。界面、数据表、授权决策各有自己的演进边界。

[阅读八页 PDF](KoTandem-Architecture.pdf) · 下方 SVG 可编辑，PNG 为 3600 × 2400 像素。图中模块、接口与验收条件均为长期设计，当前可运行范围见[根工程](../../README.md)，分层策略见[工程规范](../engineering/README.md)。

![KoTandem 总体架构。公开契约编译到多端客户端与原生服务端，两端经网络调用和订阅，服务端独立访问外部资源。](01-architecture.svg)

| 图 | 解决的问题 | 矢量图 | 高清图 |
|---|---|---|---|
| 01 总体架构 | 共享什么、哪些数据留在服务端、程序在哪里运行？ | [SVG](01-architecture.svg) | [PNG](01-architecture.png) |
| 02 核心依赖 | 客户端和服务端如何共享类型，又不互相引用？ | [SVG](02-graph.svg) | [PNG](02-graph.png) |
| 03 模块与工具链 | 业务、框架、插件和构建工具分别依赖谁？ | [SVG](03-modules.svg) | [PNG](03-modules.png) |
| 04 外部依赖 | 哪些技术可以复用？选型前应验证什么？ | [SVG](04-ecosystem.svg) | [PNG](04-ecosystem.png) |
| 05 能力地图 | 从开发到生产运维，九个领域分别提供什么？ | [SVG](05-capabilities.svg) | [PNG](05-capabilities.png) |
| 06 调用时序 | 查询、订阅、校验和拒绝分别发生在哪里？ | [SVG](06-flows.svg) | [PNG](06-flows.png) |
| 07 开源借鉴 | 哪些做法值得采用，怎样验收？ | [SVG](07-decisions.svg) | [PNG](07-decisions.png) |
| 08 部署拓扑 | 两个实例如何协作处理写入和实时推送？ | [SVG](08-deployment.svg) | [PNG](08-deployment.png) |

## 用一份契约理解四个边界

以下是开发者在业务模块 `shared/src/commonMain` 中维护的目标 API。代码省略导入及具体传输绑定。当前[可编译的接口](../../samples/user-contract/src/commonMain/kotlin/io/kotandem/feature/user/contract/api/UserApi.kt)使用 `@RpcMethod` 声明查询和更新，订阅独立声明在 [UserUpdates](../../samples/user-contract/src/commonMain/kotlin/io/kotandem/feature/user/contract/api/UserUpdates.kt)。

```kotlin
/**
 * Project Name: KoTandem
 * Class Name: UserDto
 * Description: 只暴露允许多端读取的用户资料。
 */
@Serializable
data class UserDto(
    val id: String,
    val username: String,
    val avatar: String? = null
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
    suspend fun updateUser(id: String, request: UpdateUserRequest): UserDto
}

/**
 * Project Name: KoTandem
 * Class Name: UserUpdates
 * Description: 订阅自身公开资料，首次返回快照，之后按提交顺序交付变更。
 */
interface UserUpdates {
    @RpcMethod("v1.user.observe")
    fun observeUser(id: String): Flow<UserDto>
}
```

1. **源码共享**。业务模块拥有 `UserApi`、`UserUpdates` 和 DTO，框架的 `kotandem-contract` 提供通用协议约定。构建工具读取接口声明，为客户端生成代理、为服务端生成路由绑定。两端独立编译。业务实现由应用作者编写，插件按需显式注册。
2. **跨版本通信**。同一份源码能检查新构建的调用点，已安装的旧客户端仍遵循旧协议。客户端读取响应时可忽略未知字段，新增可选字段提供默认值。构建时保留已发布的请求与响应样本，回放新旧客户端与服务端的组合。字段重命名、删除或类型变化需要兼容映射或独立版本。
3. **读写权限**。服务端以当前身份校验目标用户的访问权，严格解析写请求。即使客户端主动提交 `role`，也应拒绝请求。密码散列等字段仅存在于私有实体，响应和推送都从允许公开的字段生成。客户端校验用于即时反馈，服务端独立复验。
4. **数据同步**。共享类型不会让数据自动更新。客户端收集 `observeUser(id)` 时建立订阅，服务端提交事务后再发出事件。推送前复核权限，取消订阅时释放资源。当前样例用每个用户独立的版本号作为游标。重连后按游标补发并去重，超出留存窗口则重新获取带有一致游标的授权快照。

## 设计依据与待验证项

- **构建与运行**。[KMP 共享源集](https://kotlinlang.org/docs/multiplatform/multiplatform-share-on-platforms.html)组织公共源码，[Kotlin/Native](https://kotlinlang.org/docs/native-overview.html)通过 LLVM 生成原生程序。[Gradle 的 JVM 要求](https://docs.gradle.org/current/userguide/compatibility.html)属于构建环境。生产服务端无需 JVM，客户端运行环境由各自平台决定。两种 Linux 产物都需要在目标架构检查动态库、启动、优雅退出和升级回滚。
- **编译期绑定**。[kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization)负责序列化代码，当前 [kotandem-codegen](../../kotandem-codegen) 在构建期间通过 Kotlin PSI 读取接口并生成代理与绑定。[KSP](https://kotlinlang.org/docs/ksp-overview.html) 是未来需要跨文件符号解析时的候选工具。若选用自带编译器插件的 RPC 方案，优先复用其生成结果，避免重复生成代理。需要验证跨模块符号解析和多目标增量构建。
- **通信**。[Ktor 服务端引擎](https://ktor.io/docs/server-engines.html)列出 CIO 的 Native 支持，[客户端引擎](https://ktor.io/docs/client-engines.html)按目标选择。[kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines)提供协程和 Flow。图中的 `kotandem-rpc` 是框架内的调用抽象，[kotlinx.rpc 的 kRPC](https://github.com/Kotlin/kotlinx-rpc)是可替换的候选协议。需分别验证 HTTP、WebSocket 和 kRPC 的取消传播、连接中断、流量控制与旧版互通。
- **接口幂等**。`v1.user.update` 在共享契约上声明 `@Idempotent`，客户端为每次逻辑调用自动生成并复用 `Idempotency-Key`。PostgreSQL 适配器把成功响应和业务写入放在同一事务中，并按已验证主体、过程和键隔离；失败不保存，重放不再次执行业务。内存模式只提供单进程保证，外部副作用仍需同事务发件箱。实现范围见[写接口幂等](../guide/reference.md#写接口幂等)。
- **持久化**。根工程通过 [data-postgres](../../kotandem-data-postgres) 动态加载 libpq，业务层只使用仓储端口，另有 [data-sqlite](../../kotandem-data-sqlite) 与 [data-mysql](../../kotandem-data-mysql) 适配器（后者的真实 MySQL 验收仍有限）。服务端仓储通过[类型化查询和命名 SQL](../guide/reference.md#类型化查询与-sql-生成)共用同一事务和驱动。图中的 [SQLx4k](https://github.com/smyrgeorge/sqlx4k) 仍是其他驱动的候选方案。每个数据库分别验证连接池耗尽、取消、事务回滚和重连。图 08 采用[事务发件箱模式](https://docs.aws.amazon.com/prescriptive-guidance/latest/cloud-design-patterns/transactional-outbox.html)举例，业务写入和事件记录同事务提交，转发器允许重试；仓库已提供带租约与版本围栏的 `OutboxRelay` 和 PostgreSQL 适配器，样例尚未接入业务事件。当前[多实例实现](../guide/reference.md#多实例同步)将用户版本和写入保存在同一事务中，通过 PostgreSQL 通知唤醒各实例中同分区的订阅。旧版空载荷通知仍唤醒全部订阅。实例独立复核授权、按游标补读。已验证同机双进程、监听重连及通知缺失时的恢复，图中的外部消息系统和独立转发器仍是规划。
- **可选扩展**。图 03 中的 `data-postgres` 代表一类驱动，MySQL、SQLite 等驱动同样依赖 `data`。[Redis 原生适配器](../../kotandem-cache-redis)依赖 `cache`，账号模块通过计数接口共享注册与登录额度。资料缓存使用数据库行版本标记隔离旧结果，订阅、写入和授权仍直接访问数据库。当前[缓存与限流](../guide/reference.md#redis-缓存与共享限流)已验证同机双实例。`kotandem-scheduler` 是单进程协程调度器并支持 Cron、可选 JobLock；监控插件实现 `core` 的事件出口，健康探针、资源作用域、声明式运行期、文件与离线模块均已提供；请求上下文、声明式策略、异步数据库和共享订阅见[框架通用能力](../engineering/framework-capabilities.md)。应用入口负责装配，底层模块不反向依赖具体插件。图 08 是一种生产部署示例，单实例应用可按需要选择外部服务。

## 开源设计参考

图 07 将参考项目的做法转为 KoTandem 的设计和验收示例。设计来源与实际引入的运行库分开记录。

| 主题 | 参考资料 | KoTandem 的取舍 |
|---|---|---|
| 类型共享 | [KMP](https://kotlinlang.org/docs/multiplatform/multiplatform-share-on-platforms.html) · [tRPC](https://trpc.io/docs/quickstart) | 同一接口约束两端，协议兼容另外验证 |
| 应用装配 | [Spring Boot 自动配置](https://docs.spring.io/spring-boot/reference/using/auto-configuration.html) · [NestJS 模块](https://docs.nestjs.com/modules) | [当前按配置选择模块](../guide/reference.md#环境配置与启动预检)，显式覆盖默认工厂。[编译期装配](../guide/reference.md#编译期模块装配)已生成账号服务工厂，运行时按配置注入数据库和限流器 |
| 请求处理 | [Ktor 插件](https://ktor.io/docs/server-plugins.html) · [Axum 提取器](https://docs.rs/axum/latest/axum/extract/index.html) · [Gin 中间件](https://gin-gonic.com/en/docs/middleware/) | 静态注册插件顺序，处理器接收校验后的类型化参数 |
| 原生交付 | [Go 编译与安装](https://go.dev/doc/tutorial/compile-install) | 借鉴按目标生成可执行程序的体验，使用 Kotlin/Native 工具链 |
| 数据订阅 | [Supabase Postgres Changes](https://supabase.com/docs/guides/realtime/postgres-changes) | 查询和推送共用授权规则，限制每个订阅者可见的字段与记录 |
