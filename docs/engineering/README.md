# KoTandem 工程架构与分层规范

[阅读六页图册](KoTandem-Engineering.pdf) · [总体架构](../architecture/README.md) · [框架通用能力](framework-capabilities.md) · [路由分组与响应格式](routing-and-responses.md) · [数据库方言与适配器](database-adapters.md) · [业务错误](business-errors.md) · [API 生命周期](api-lifecycle.md) · [文件审计存储](audit-storage.md) · [测试服务助手](testing.md) · [路线图实现状态](roadmap-status.md) · [声明式业务开发](declarative.md) · [运行四模块示例](../../examples/engineering/README.md) · [构建脚本](../../examples/engineering/build.sh)

开发前阅读[强制代码与分包规范](coding.md)。仓库内的 [KoTandem 开发 Skill](../../.agents/skills/kotandem-development/SKILL.md) 和 [Gradle 检查](../../tools/standards.gradle.kts) 共用这套约定。

**适用范围**　本文给出正式工程的建议规范。[根工程](../../README.md)包含运行时框架模块、可选 Android Room 适配器、`kotandem-bom`、CLI、Gradle 插件和构建期代码生成器；接入样例包含单次 RPC、用户资料订阅和[可选离线资料仓储](../guide/reference.md#离线资料与写队列)。文件传输与客户端离线能力由独立框架模块提供。独立示例保留构建期生成与插件验证。请求上下文、声明式契约、异步 PostgreSQL、缓存策略、订阅多路复用、资源作用域与韧性端口、健康探针、类型化查询与映射、声明式运行期（含 `@Scheduled`）、文件传输、客户端离线、指标导出、配置重载和单进程调度见[框架通用能力](framework-capabilities.md)。用户仓储支持内存、PostgreSQL、SQLite 和 MySQL，三个持久化后端均已验证迁移、账号会话与资料同步。后端已接入 PostgreSQL 提交通知、JSON 运行日志、HTTP 健康探针、OTLP 传输和可选的端点与连接池重载。参见[离线业务与运维](offline-operations.md)。原生发布包和标签工作流已实现，集中采集与移动端发布流水线仍是设计目标。

| 图 | 主要决策 | 文件 |
|---|---|---|
| 01 工程分层 | 依赖朝向、适配器与工具隔离 | [SVG](01-layers.svg) · [PNG](01-layers.png) |
| 02 依赖注入与插件 | 对象作用域、启动顺序与失败回滚 | [SVG](02-assembly.svg) · [PNG](02-assembly.png) |
| 03 编译与生成 | 任务范围、输入输出与缓存 | [SVG](03-build.svg) · [PNG](03-build.png) |
| 04 发布产物 | 按平台优化、保留入口和诊断文件 | [SVG](04-artifacts.svg) · [PNG](04-artifacts.png) |
| 05 类描述、分包与代码规范 | 类型 KDoc、包路径与变更评审 | [SVG](05-standards.svg) · [PNG](05-standards.png) |
| 06 日志采集 | 运行、审计和崩溃诊断三条路径 | [SVG](06-logging.svg) · [PNG](06-logging.png) |

![应用显式装配业务与适配器。两者依赖框架公开接口，构建工具独立运行。](01-layers.svg)

## 1　模块归属和允许的依赖

Gradle 工程按独立发布、目标平台或依赖隔离需求拆分。内部目录可以先用包区分。下表中的框架模块省略 `kotandem-`，路径为规划建议。

| 分组 | 模块 | 可依赖的内部模块与职责 |
|---|---|---|
| 基础 | `core`、`contract` | 二者独立。前者持有生命周期、配置和日志端口，后者提供协议、错误和校验约定 |
| 配置 | `config` | 依赖 core，按应用声明的字段解析 YAML 或 JSON，服务端与桌面客户端各自加载独立文件 |
| 通信 | `sync` | 依赖 contract 和协程，定义订阅协议、游标恢复与去重 |
| 通信 | `rpc` | 依赖 core、contract、sync。公开调用模型与流语义，具体传输独立适配 |
| 通信 | `client`、`server`、`file` | client 与 server 通过 rpc 使用 core；server 提供读取 config 的 Native 入口和健康／指标／文件路由，client 不加载服务端配置；file 提供存储端口、Range 与续传辅助，不依赖 HTTP 和认证 |
| 数据 | `data`、`cache` | data 依赖 core 的类型化事件端口，提供事务、连接池、SQL 拦截、具名行映射、类型化仓储、查询条件、`TypedQuery`、`DataLoader`、发件箱和方言，cache 提供缓存端口、固定窗口策略及本地计数 |
| 声明式 | `declarative` | 依赖 core、contract、cache、data、scheduler，为生成包装类提供授权、限流、缓存、事务与提交后失效、审计运行期；见[声明式业务开发](declarative.md) |
| 适配 | `data-postgres`、`data-sqlite`、`data-mysql`、`cache-redis` | 分别依赖 data、cache，底层驱动类型不进入公有签名；SQLite／MySQL 的迁移、通知和生产验收范围见[数据库方言与适配器](database-adapters.md) |
| 客户端离线 | `offline` | 依赖 sync 的变更类型、协程、JSON 与 Okio，提供缓存策略、写队列、游标与增量同步，支持 Apple Keychain 和 Linux Secret Service，Android 的 Room 与 Keystore 由可选适配库提供 |
| 身份 | `auth` | 依赖 core、contract、cache。由后端入口提供存储实现并注入认证回调，应用层维护公开接口与权限策略 |
| 插件 | `monitoring`、`scheduler` | 监控实现 core 的 Plugin 和 EventSink，提供 Prometheus／OTLP JSON 导出。调度器提供单进程协程调度、Cron、可选 `JobLock` 和 `JobStore` 端口，并由应用持有生命周期；定义持久化和恢复循环仍需应用实现 |
| 业务 | `user-contract`、`user-service` | 用户契约依赖 contract、sync。服务依赖业务契约和数据端口，实体与权限策略保持私有 |
| 应用 | `backend`、各端 App | 后端装配 server、业务实现和选定插件。示例客户端引入 client、offline 和公开业务契约，桌面入口另接入 config |
| 工具 | `cli`、`gradle-plugin`、`codegen` | 创建工程、注册任务、读取声明与生成文件。工具类和 Gradle API 不进入运行时依赖 |
| 发布 | `bom` | `java-platform` 约束 BOM，管理当前根构建实际包含的框架模块版本，不含 Kotlin 源码；发布边界见[Maven 构件与 BOM](../release/README.md) |

**代码放置**　跨端类型与纯逻辑进 `commonMain`，Native 共用逻辑进相应共享源集，平台引擎和系统调用进具体平台源集。只有目标需要不同实现时才使用 `expect/actual`。生产服务端的依赖闭包必须对目标 Linux 架构可解析。禁止把仅有 JVM 变体的依赖引入服务端。

**可见性**　默认使用 `internal` 和 `implementation`。公有函数、泛型上界、继承关系等暴露依赖类型时，显式使用 `api` 或重新设计接口。公共模块不暴露 SQL 驱动、服务器引擎和构建插件。新增依赖时检查反向依赖、循环、传递暴露和新增包体。

**数据库访问**　应用服务只依赖仓储接口。服务端用 `@Entity` 声明投影、主键与可写字段，用 `@Repository` 限定生成的操作。[事务默认按 REQUIRED 传播](../guide/reference.md#事务传播与声明式事务)，同池同一协程 Job 内共用提交边界。只有显式 NESTED 可回滚到保存点，REQUIRES_NEW 另借连接独立提交。事务超时和隔离级别由新事务确定。自定义数据库可显式传入当前 `SqlSession`。手写表映射遵循同一写入白名单规则。多表等值关联、筛选和投影共用列映射。左连接右表的逻辑删除条件放入 ON，避免丢失左表记录。聚合按投影中的普通列分组，分页按分组列补足顺序。批量写入在执行前验证全部行，批量更新要求主键唯一。版本表只允许携带旧版本逐行更新或删除。版本、逻辑删除和时间字段由仓储控制，禁止标为可写。命名 SQL 须自行维护这些约束。复杂查询通过[命名 SQL](../guide/reference.md#类型化查询与-sql-生成)在构建时生成 `SqlSession` 扩展。驱动必须复制真实列名并保留 NULL。禁止将多行当作空结果、让调用方拼接表名或将凭证映射到公共 DTO。集成测试的两个驱动单独使用各自 `build/integration`，避免和普通 Native 测试争用产物。

**结构与版本**　[实体校验与迁移](../guide/reference.md#结构校验与版本迁移) 分开执行。离线配置预检不访问数据库，后端实际启动检查实体投影，显式迁移命令在事务锁内验证历史、应用新增版本并检查实体。已受管的脚本只能追加新版本。测试必须覆盖旧库、空库、并发迁移、摘要变化和失败回滚。

**新增一个存储驱动**　复用 [data 事务接口](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/transaction/Database.kt) 和有界连接池。驱动适配器负责同步连接、参数绑定、错误映射及会话重置。需要检测空闲连接的驱动实现 `SqlConnection.prepareForReuse()`，仅在执行任何业务操作前允许返回 false 更换连接。检测抛错时丢弃连接并上报原异常。池统一按单调时钟计算空闲期限和总寿命，不中断借用中的事务。驱动按能力实现 `begin(isolation)` 和 `SavepointConnection`。回滚到保存点或释放失败时，必须保留原始异常并阻止该层提交。应用入口选择仓储并持有数据库，业务服务只依赖仓储端口。PostgreSQL 驱动只面向 Native 服务端，运行 `./build.sh postgres` 验证真实数据库。连接归还、取消及资源回收由 [共享测试](../../kotandem-data/src/commonTest/kotlin/io/kotandem/data/pool/ConnectionPoolTest.kt) 验证。

**缓存与限流**　[cache](../../kotandem-cache) 提供业务无关的二进制存储接口和固定窗口计数器。[cache-redis](../../kotandem-cache-redis) 仅编译到服务端 Native 目标。应用入口创建并关闭适配器，默认将同一个实例作为资料缓存和账号限流器注入。示例后端通过 `redis.profileCache` 单独选择资料是否走缓存。授权、数据库版本检查和故障策略分别由服务、仓储和认证模块负责。执行 `./build.sh redis` 验证两个 Native 服务进程共享额度、读写一致性以及 Redis 故障时的行为。

## 2　依赖注入与插件化

应用入口是唯一的集中装配位置。[应用启动 DSL](../../kotandem-server/src/nativeMain/kotlin/io/kotandem/server/application/KoTandemApplication.kt)先合并并校验配置，再登记插件和模块。预检只构建依赖图，不执行插件启动或外部资源工厂。优先采用构造器注入，依赖较多时由编译期工具生成等价的工厂调用。业务方法禁止从全局容器查找依赖。测试直接传入替身，无需改动生产注册表。

| 生命周期 | 持有者 | 不允许的引用或操作 |
|---|---|---|
| 应用 | 入口持有配置、池、无状态服务、插件句柄 | 缓存请求身份、事务连接或订阅上下文 |
| 请求 | 处理器持有身份、追踪上下文、超时预算 | 把请求对象交给跨请求后台任务 |
| 事务 | 业务操作借用连接，提交或回滚后归还 | 在事务内等待长连接推送或无限重试 |
| 订阅 | 会话持有游标和有界缓冲 | 永久沿用初始授权，或为订阅长期持有数据库连接 |

### 应用模块装配

[核心容器](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/lifecycle/Modules.kt)按应用作用域工作。每个 `ModuleKey<T>` 是一个类型化键，使用方与提供方必须持有同一个键对象。不同键不能占用同一个 ID。以下示例中存储工厂在业务工厂之后登记，启动时会先创建存储。

```kotlin
val users = ModuleKey<UserRepository>("users")
val serviceFactory = ModuleKey<(String) -> UserService>("user-service")
withModules({
    provide(serviceFactory, users) {
        val repository = this[users]
        val create: (String) -> UserService = { subject -> UserService(subject, repository) }
        create
    }
    provide(users) { InMemoryUsers(listOf(UserDto("10001", "Ada"))) }
}) {
    val service = this[serviceFactory]("10001")
    check(service.getUser("10001").username == "Ada")
}
```

- `moduleOrder` 执行声明和依赖检查，不调用工厂。声明块只登记工厂，不执行外部操作。缺失依赖、重名、循环和非法替换在启动前失败。
- `provide(key, dependency, close = { it.close() }) { … }` 登记一个工厂及其可挂起的释放动作。工厂只可访问声明的直接依赖。显式替换使用原键和 `replace = true`，被替换工厂不会执行。别名绑定不重复关闭同一资源。
- `withModules` 为本次调用创建独立实例，退出时禁用查找并按实际启动顺序逆序释放。取消时仍等待清理完成。工厂尚未交付的资源由工厂自己清理。首个失败保留为主异常，其余清理失败作为附加异常。释放操作由实现方控制等待上限。
- [后端入口](../../samples/backend/src/nativeMain/kotlin/io/kotandem/app/backend/bootstrap/Main.kt)在外层启动监控插件，然后装配数据库、仓储和可选适配器。服务和订阅监听任务退出后，先释放 Redis 和数据库池，再关闭监控队列。业务方法只接收构造参数，不保存 `Services`、配置源或请求身份到全局变量。
- [配置优先级与预检](../guide/reference.md#环境配置与启动预检)在后端启动时生效。[静态装配](../guide/reference.md#编译期模块装配)在编译前解析显式依赖并生成工厂注册。账号服务接收数据库和限流器两个外部输入，运行时由应用配置决定其实现。
- **写接口幂等**　入口显式声明哪些已认证过程接受 `Idempotency-Key`；传输层只校验请求头，不在日志记录键或请求体。[存储端口](../../kotandem-server/src/commonMain/kotlin/io/kotandem/server/transport/Idempotency.kt)按过程、已认证主体和键隔离成功响应，应用负责提供实现。PostgreSQL 适配器把幂等记录与业务写入放在同一事务内，并以事务级咨询锁串行化并发的同键调用；业务失败或取消会回滚记录。演示内存实现只保证单进程。需要跨系统副作用时采用同事务发件箱，不能用幂等表替代原子写入。

### 插件与适配器

三种插件分别处理不同问题。

- **Gradle 插件**运行在构建机，声明输入、输出、目标和任务依赖。生成任务只写自己的目录，禁止在配置阶段扫描整个仓库或下载运行时配置。
- **运行时插件**编译进应用。[Plugin](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/lifecycle/Plugin.kt) 声明稳定 ID、正整数 `apiVersion`（默认 1）和启动函数。`requires` 指定依赖，`minimumVersions` 可同时声明依赖和最低 API 版本。两者合并后复用应用模块的预检和清理机制。业务替换默认实现需显式声明，同一接口存在多个未限定实现时装配失败。
- **适配器**实现已有端口。例如 PostgreSQL 仓储或日志出口。只有需要参与生命周期或拦截链时才同时作为运行时插件。

请求链建议依次执行追踪上下文、请求大小和频率限制、身份认证、参数校验、资源授权、业务与事务、响应映射。最外层负责失败映射和完成事件。停机时撤销就绪、停止接入、限时排空、取消剩余工作、逆序关闭资源，最后刷新日志。启动失败方清理尚未交付的资源，已启动部分由入口逆序关闭，清理错误保留为附加异常。

[可执行示例](../../examples/engineering/server/src/commonMain/kotlin/io/kotandem/example/engineering/server/plugin/Plugin.kt)使用显式有序列表，启动前验证空 ID 和重复 ID。示例不做依赖排序。正式工程的[生命周期测试](../../kotandem-core/src/commonTest/kotlin/io/kotandem/core/lifecycle)覆盖图校验、版本约束、显式覆盖、失败回滚和取消清理。

## 3　生成源码、单编译与全量编译

**单编译**按单模块、单目标理解。Gradle 仍解析其必要上游。普通库编译只需产出库文件，应用交付还要执行链接。**全量**按单个目标选择全部模块。跨平台全量由 CI 分别调度每个目标，再汇总验证结果，不能用某一台宿主机的成功状态代替。

详见[脚本用法与产物路径](../../examples/engineering/README.md)。在仓库根目录可直接执行以下命令。

```sh
cd examples/engineering
./build.sh one core jvm
./build.sh one backend linuxX64 release
./build.sh all linuxArm64 release
./build.sh rebuild jvm
./build.sh test jvm
```

| 生成任务 | 输入 | 产物与消费者 |
|---|---|---|
| 已实现的 `generateBuildInfo` | 白名单校验的 buildId，默认 local | `backend/build/generated/buildInfo/BuildInfo.kt`，由 commonMain 编译，日志输出携带标识 |
| [generateContractManifest 和 checkContractCompatibility](../guide/reference.md#契约兼容性检查) | 已登记的接口与匿名路由、序列化描述、受版本管理的结构基线 | `samples/user-contract/build/reports/contract.json` 和不兼容路径，另需回放已发布样本 |
| 根工程的 [generateRpc.接口全名](../../build.gradle.kts)，短命令聚合同名接口 | 各接口源文件、接口全名、输出包、生成器类路径 | `build/generated/kotandem/<接口全名>/` 下的 contract、client、server 分别接入对应模块的 commonMain |
| 根工程的 [generateBackendAssembly](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Assembly.kt) | 外部输入、类型、稳定 ID、工厂与依赖、显式替换项 | 生成的 `GeneratedModules.kt` 接入 backend 的 nativeMain，生产端无运行时类扫描 |
| [generate〈模块〉Transactions](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Transactions.kt)（按需登记） | 指定服务包的接口、方法签名及 `@Transactional` 选项 | 目标模块 `build/generated/kotandem/transactions/GeneratedTransactions.kt`，在装配入口注入生成的服务包装类 |
| [generate〈模块〉Declaratives](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Declaratives.kt)（按需登记） | 指定服务包顶层接口上的 `@Cacheable`、`@CacheEvict`、`@RateLimit`、`@Audit` 与可组合的授权/事务声明 | 目标模块 `build/generated/kotandem/declaratives/GeneratedDeclaratives.kt`，由 `DeclarativeRuntime` 提供运行期能力；见[声明式业务开发](declarative.md) |
| [generateBackendRepositories](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Repositories.kt) | 持久化包的实体、主键、字段权限和接口签名 | `samples/backend/build/generated/kotandem/repositories/GeneratedRepositories.kt`，包含表映射和仓储实现 |
| [generateBackendMigrations](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Migrations.kt) | 后端 sql 目录下按版本编号的事务脚本 | `samples/backend/build/generated/kotandem/migrations/GeneratedMigrations.kt`，包含各版本语句和内容摘要 |
| [generateBackendSql](../../samples/backend/src/commonMain/sql) | 单语句文件、命名参数、列类型与返回基数 | `samples/backend/build/generated/kotandem/sql/GeneratedQueries.kt`，在已有事务中执行并按真实列名映射 |
| [`package_release.py` 发布清单](../../tools/package_release.py) | 已链接的后端与客户端、配置、SQL、部署示例和 `koVersion` | `build/release/kotandem-<版本>-<目标>.tar.gz`、`.sha256` 与包内 `manifest.json`；`test_release.py` 和标签工作流消费 |

**原生发布包现状**　`./build.sh package <目标> <release|debug>` 只打包已链接产物，不读取本机 `*-local.yaml` 或凭证。版本来自 `gradle.properties` 的 `koVersion`，可用 `KOTANDEM_VERSION` 覆盖；清单记录目标、变体、可用时的源码修订、工具链与逐文件摘要，归档校验和单独保存在 `.sha256`。`tools/test_release.py` 校验全部文件并在匹配宿主上运行 `--check-config`、一次真实启动与退出；跨目标打包只检查结构。部署示例、回滚边界与未验证项见[发布包与部署](../../deploy/README.md)。清单不是签名，发布工作流也不能代替目标机运行与回滚演练。

[Gradle 插件](../../kotandem-gradle-plugin)将 RPC 和装配任务注册在拥有生成器类路径的根工程，各模块只消费自己的输出。`./build.sh scaffold` 从[项目模板](../../kotandem-cli/src/main/resources/templates)创建独立工程，检查自定义命名空间、增量生成和原生进程间调用。修改 CLI、插件或模板时运行这项验收。

[正式生成器](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Api.kt)通过 Kotlin PSI 读取显式声明。构建工具只配置 JVM 目标，通过独立类路径执行。业务接口与生成的请求封装一起编译，业务服务、身份工厂与授权策略由应用维护。新增接口和支持范围见[根工程说明](../../README.md)。运行 `./build.sh test jvm` 检查生成、错误诊断和协议兼容，运行 `./build.sh smoke` 验证两个原生进程。账号接口和受保护的会话接口分别生成绑定。显式匿名清单必须精确匹配接口，默认绑定必须有身份。执行 `./build.sh postgres` 验证真实账号、并发刷新重放、注销及角色变更。执行 `./build.sh sync` 验证订阅确认、断线补发和在线撤权。

从[生成任务实现](../../examples/engineering/backend/build.gradle.kts)可以看到，输入通过 Gradle Provider 传入，输出目录由任务声明，源集直接引用任务。生成代码禁止手改。稳定排序、统一换行、禁用时间戳和本机绝对路径。需要删除过期生成文件时，只同步本任务独占的输出目录。生成器与序列化编译器插件各自负责一类文件，避免重复生成。

### 编译优化与回归测量

1. 先减少工作量。修改 core 时先构建 core，再运行受影响消费者的测试。修改公有协议时必须验证所有对应消费端。日常选择 Debug，Release 单独验证体积和性能。
2. 复用 Gradle 配置缓存、任务输出缓存和 Kotlin/Native 工具链缓存。固定 Wrapper、Kotlin 和依赖版本。共享缓存只允许可信构建写入。并行度按实测内存调整，大型 Native 链接可在 CI 中错峰执行。
3. 分开测量首次构建、无修改复跑、私有实现变更和 API 变更。记录耗时、峰值内存、重跑任务、链接耗时与产物大小。比较时固定机器、版本、buildId 和网络条件。没有基线前不承诺提速比例。
4. `rebuild` 使用 `--rerun-tasks --no-build-cache`。这会重跑所选任务，仍保留配置、依赖和编译器缓存。需要完全隔离的冷构建时使用新的 CI 工作目录和独立缓存，不清空开发者全局缓存。

参考 [Gradle 命令行](https://docs.gradle.org/current/userguide/command_line_interface.html)、[Native 编译优化](https://kotlinlang.org/docs/native-improving-compilation-time.html)、[Native 产物](https://kotlinlang.org/docs/multiplatform/multiplatform-build-native-binaries.html)和[宿主机限制](https://kotlinlang.org/docs/native-target-support.html)。

## 4　平台产物、混淆与排障

所有公开协议使用显式稳定的字段名、错误码、路由名和事件 ID。不要依赖编译后的类名、枚举顺序或对象字符串作为协议。混淆后的版本要读取历史样本，旧客户端也要读取新响应。任何密钥都不能依靠混淆隐藏。

| 平台 | 优化与保留 | 发布前验证 |
|---|---|---|
| Linux Native | 链接 Release，列出运行库和必须公开的 FFI 符号。需要行号时先配置调试信息并核实存在，再将调试节分离到私有归档 | 在 x64 和 ARM64 对应主机启动，验证调用、退出、导出符号与模拟崩溃定位 |
| Android | 应用 Release 采用 R8 与资源缩减。库只携带自身需要的 consumer rules，默认静态引用，无整包 keep | 运行优化后的实际包，覆盖动态入口、序列化、订阅与 mapping 还原 |
| Apple | 控制 Swift / Objective-C 导出面，按实际构建归档匹配 UUID 的 dSYM | 用消费端工程链接，在对应设备或模拟器运行并验证符号化 |
| Web | 压缩 JS 或 Wasm 产物，保留外部调用的稳定导出名，Source Map 进入受控存储 | 浏览器回放契约，确认错误栈可还原且未公开私有映射 |
| KMP 库与构建工具 | 保留消费者所需元数据和插件入口，避免整库重命名 | 由独立消费工程解析目标变体并编译最小调用 |

**Android 规则示例**　仅当 Android 宿主确实通过全限定类名和无参构造器创建下述类时，才在对应适配库的 `consumer-rules.pro` 添加这一条。此类是假设的互操作入口，Android 示例使用静态入口，故不启用任何 R8 例外。

```proguard
# Android 宿主通过类名创建入口。移除动态加载后删除此例外。
-keep,allowoptimization class io.kotandem.android.LegacyEntry {
    public <init>();
}
```

若只是动态调用某个成员且类已由静态代码引用，优先精确限定所需成员。禁止无依据使用整包 `-keep`、`-dontwarn **` 或关闭全局优化。记录每条例外的调用方、触发方式与最小测试。详见 [R8 启用方式](https://developer.android.com/topic/performance/app-optimization/enable-app-optimization)和[保留规则](https://developer.android.com/topic/performance/app-optimization/add-keep-rules)。

**Linux 符号分离**　只在构建机使用与目标架构兼容的工具，在空的发布暂存目录操作副本。下例假设 `BIN` 指向含 DWARF 的原始 ELF，所有检查通过后才允许把 `public/` 作为分发候选。不要把 `private/` 随镜像发布。

```sh
set -eu
: "${BIN:?provide original ELF path}"
mkdir public private
readelf -SW "$BIN" | grep -q '\.debug_info'
cp "$BIN" private/backend.full
objcopy --only-keep-debug "$BIN" private/backend.debug
objcopy --strip-debug "$BIN" public/backend
objcopy --add-gnu-debuglink=private/backend.debug public/backend
sha256sum public/backend private/backend.full private/backend.debug > private/SHA256SUMS
```

裁剪调试信息不会自动混淆函数名，也不能补回编译时未生成的行号。若缺少调试节，停止这一流程，调整编译配置后重建。用同一产物的真实堆栈做还原演练。参考 [Kotlin/Native 调试](https://kotlinlang.org/docs/native-debugging.html)与 [GNU objcopy](https://sourceware.org/binutils/docs/binutils/objcopy.html)。

## 5　类描述与代码注释

- **每个手写具名类型都必须有 KDoc**。同一 `.kt` 文件中的多个紧密相关的顶层类型各用普通 `/** 职责说明 */`。其余类型的前三个非空内容行依次使用 `Project Name:`、`Class Name:`、`Description:`，不加短横线。详细规则见[代码与分包规范](coding.md)。
- 公开类、接口及扩展点用 [KDoc](https://kotlinlang.org/docs/kotlin-doc.html) 说明职责、作用域、资源所有权和并发边界。类描述应能独立作为 API 摘要。属性存在单位、空值或敏感性约束时使用 `@property`。
- 公开函数说明参数范围、返回语义、副作用、异常和取消后的状态。流式接口补充冷热流、顺序、重放、背压和结束条件。按需使用 `@param`、`@return`、`@throws`、`@sample` 和 `@since`。废弃 API 用 `@Deprecated` 提供迁移方向。
- 私有实现仅解释难以从代码读出的原因，例如跨线程约束、事务边界和兼容性。刻意简化用 `// ponytail:` 写明限制及升级触发条件。作者和时间由版本控制维护。生成文件标注生成任务，文档修复回到模板。
- Kotlin 声明默认公开时省略 `public`。评审时同步检查可见性、公开签名、样本与测试。文档任务单独验收，避免在每次单编译时构建全部文档。

```kotlin
/**
 * Project Name: KoTandem
 * Class Name: UserService
 * Description: 按调用者权限读取用户资料。应用级无状态服务，可并发调用。
 *
 * 仓储由应用持有，服务不负责关闭连接池。
 *
 * @property repository 仅在服务端访问的仓储。
 */
class UserService(private val repository: UserRepository) {
    /**
     * 在指定身份下读取公开资料。取消后不再继续数据库访问。
     * @param id 非空用户标识。
     * @return 无记录或无权读取时均返回 null，避免泄露记录是否存在。
     */
    suspend fun findVisible(actor: Principal, id: String): UserDto? {
        require(id.isNotBlank())
        return repository.findVisible(actor, id)?.toPublicDto()
    }
}
```

以上是业务层文档模板。正式实现需要验证仓储能传递取消信号，不可仅靠注释建立保证。

## 6　日志收集、事件审计和异常追踪

**根工程现状**　[监控插件](../../kotandem-monitoring)由入口传入插件列表和事件出口。应用作用域持有单一写入协程，插件关闭时停止接收入队，协程排空现有日志。队列默认容纳 256 条事件，满时记录丢弃数，出口写入失败单独计数。事件类型只允许稳定枚举和数值。详见[字段与计数口径](../guide/reference.md#日志与监控)。`core.audit` 已提供 `AuditEvent`／`AuditLog` 端口，声明式运行期可经 `@Audit` 记录；下文为目标规范，集中采集和样例业务审计接线尚未完成。

**数据库事件**　[数据层](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/statement/SqlTelemetry.kt)在驱动调用边界计时，通过 core 的 EventSink 发送枚举和数值。禁止拦截器取得 SQL 原文、参数值、异常正文、行内容和连接配置。后端入口根据数据源配置装配，数据层不依赖监控实现。[监控插件](../../kotandem-monitoring/src/commonMain/kotlin/io/kotandem/monitoring/lifecycle/DatabaseMetrics.kt)先累计 SQL、事务与连接池指标，再按策略入队。事务编号限进程内关联，独立主键读不伪造事务编号，保存点与物理提交分开计数。参见[配置与统计口径](../guide/reference.md#数据库监控)。

**CI 验收**　[工作流](../../.github/workflows/ci.yml)在 Linux x64 与 macOS ARM64 上运行同一入口 `./build.sh ci`，覆盖规范、JVM、Native、PostgreSQL、同步、Redis、脚手架及调试发布包的打包与启动验收。测试只使用临时集群、独立 Redis 实例和私有临时目录；不读取开发者配置，也不使用生产凭证。[发布工作流](../../.github/workflows/release.yml)在 `v*` 标签上让三个原生目标各自构建同一发布包并上传 GitHub Release，手工触发只上传构建产物。CI 成功不能代替发布目标矩阵、Linux ARM64、移动真机和外部服务的实测。

**运行日志**　入口生成或验证追踪标识并绑定到协程上下文，禁止依赖线程固定。业务组件提交类型化事件，出口按字段白名单过滤、限长、处理控制字符并编码为单行 JSON。进程输出到 stdout，节点采集器负责缓冲、批量传输和重试。接收端按环境、服务和权限分区检索。可映射到 [OpenTelemetry 日志模型](https://opentelemetry.io/docs/specs/otel/logs/data-model/)。

| 字段组 | 约定 |
|---|---|
| 来源 | UTC 时间、level、service、env、module、build_id、target |
| 关联 | request_id，存在追踪上下文时携带 trace_id 与 span_id |
| 行为 | 稳定 event、路由模板、status、duration_ms、error_code，按事件选择所需字段 |
| 禁止 | 密码、访问令牌、Cookie、密钥、原始请求体、SQL 参数、原始异常文本与私人资料 |

示例使用封闭事件集合及经过校验的构建 ID。正式服务扩展字段时采用 JSON 序列化库。预期冒烟输出如下。

```jsonl
{"build_id":"local","event":"monitor.started"}
{"build_id":"local","event":"server.ready"}
{"build_id":"local","event":"monitor.stopped"}
```

**等级与过载**　DEBUG 用于受控诊断，INFO 记录生命周期与请求完成，WARN 表示降级和受限重试，ERROR 表示本次操作失败。同一异常在处理边界记录一次。队列有界，拥塞时优先丢弃低等级事件并累计丢弃数，采集异常不得递归写入同一出口。告警关注持续错误率、延迟、积压、丢弃和审计写入失败。

**审计与转储**　管理变更、授权决策和敏感导出使用独立审计事件。只记录必要的主体标识、动作、对象类型、结果和追踪 ID。对要求可追溯的高风险写入，建议审计记录同事务落库，写入失败则回滚，异步投递按事件 ID 去重。保留期限和读取权限按实际部署配置。转储可能包含进程内存，单独授权和保管。参考 [OWASP 日志指南](https://cheatsheetseries.owasp.org/cheatsheets/Logging_Cheat_Sheet.html)。

## 7　合并和交付检查

| 变更 | 最小验证 |
|---|---|
| 私有逻辑 | 受影响模块编译与回归测试 |
| 公共协议 | 客户端与服务端共同编译，新旧样本双向回放，测试非法写入 |
| 装配或插件 | 重复 ID、依赖缺失、启动失败、逆序释放、取消和停机 |
| 工具链或代码生成 | 首次构建、重复构建、单输入变更、非法输入与全量重跑 |
| 日志和权限 | 敏感字段、换行注入、采集端故障、审计写入失败 |
| 正式发布 | 全目标构建、匹配宿主运行、包体和动态库检查、优化后兼容性验证、符号还原和回滚演练 |

这些检查描述目标工程的验收范围。示例保留的可运行回归用例见 [AssemblyTest.kt](../../examples/engineering/backend/src/commonTest/kotlin/io/kotandem/example/engineering/backend/bootstrap/AssemblyTest.kt)。
