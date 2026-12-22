---
name: kotandem-development
description: 用于 KoTandem 仓库的 Kotlin/Native 与 KMP 开发、重构、代码审查、工程规范和架构维护。处理模块分包、可见性、类型 KDoc、共享协议、依赖注入、插件、编译优化、发布与日志，并运行项目检查。仅在 KoTandem 项目或用户明确要求采用该项目规范时使用。
---

# KoTandem 项目开发

从当前工作区定位含 `docs/engineering/coding.md` 的 KoTandem 根目录，以下路径均相对该根目录。先读根目录 `AGENTS.md` 和 `docs/engineering/coding.md`，再检查目标模块的 Gradle 声明、源码、调用方与已有测试。若通过用户目录的快捷链接加载，以当前仓库版本为准。没有对应仓库时不得对其他项目自动套用或修改全局配置。

## 落点与必守约束

1. 先确定模块、源集、职责包和依赖方向。使用代码规范第 2 节的映射。复用现有模块，只有独立交付、目标隔离或依赖边界有实际需求时拆分。根工程的 `kotandem-*` 是框架，`samples/` 是接入样例，`examples/engineering` 是独立验证工程。不要在框架内引用示例。
2. Kotlin 声明默认公开时省略 `public`，包括类型、构造器、函数和属性。保留必要的 `internal`、`private`、`protected`，不得改变实际可见性。
3. 每个手写具名类型都在注解和声明之前写独立 KDoc。按以下规则选择格式。

**同一 `.kt` 文件有多个紧密相关的顶层类型**时，像 `Rpc.kt` 中的 `RpcClient`、`Bindings` 和 `RpcRouter`，分别用普通 `/** ... */` 直接说明职责，省略 `Project Name`、`Class Name` 和 `Description`。只统计顶层类、接口和具名对象。以下示例省略成员。

```kotlin
/** 为业务代理提供类型安全的挂起调用，隐藏传输引擎。 */
interface RpcClient

/** 收集启动时的路由绑定，拒绝重复注册。 */
class Bindings internal constructor()

/** 持有只读路由快照，按已验证的身份分派调用。 */
class RpcRouter(configure: Bindings.() -> Unit)
```

**其余具名类型**（包括单独的顶层类型、嵌套类型、局部类型和 Gradle 任务）使用下列三行格式。逐项替换类名和职责，严格保留前三项的顺序和英文标签。每个标签后用半角冒号和一个空格，行首不加短横线。重命名同步改注释、引用、入口、生成模板和测试。

```kotlin
/**
 * Project Name: KoTandem
 * Class Name: UserDto
 * Description: 仅携带允许客户端读取的用户公开资料。
 */
data class UserDto(val id: String, val username: String)
```

4. 维持 Native 生产服务端无 JVM 依赖。共享契约只含公开类型与协议，保留字段兼容。服务端复验写入白名单、身份和资源权限，订阅推送前复核权限。业务层通过构造器接收依赖，由入口显式注册插件，失败逆序释放资源。日志只传递允许的字段。
5. 遵循仓库 .editorconfig 和代码规范第 3 节。最小改动，刻意简化用 `// ponytail:` 说明限制和升级条件。生成文件从模板修复，不压低检查标准来通过构建。评审任务以具体文件、行为风险、回归用例为依据，未经要求不改代码。

## 按变更阅读

- **契约、架构、实时同步**　读 `docs/architecture/README.md` 及对应图，区分候选技术与已验证能力。检查旧端兼容、取消、重连、游标和去重。
- **路由与响应**　读 `docs/engineering/routing-and-responses.md`。HTTP 路径、方法和参数位置来自生成的 `Procedure.route`；稳定过程标识不随 URL 变化。`@Path`/`@Query`/`@Body` 必须完整对应占位符，接口内不混用 HTTP 与 `@RpcMethod`，重复 HTTP 端点启动前拒绝。服务端 `Bindings.group` 嵌套前缀必须与客户端 `routePrefix` 一致；响应编解码器在两端使用同一份声明并保留真实 HTTP 状态。旧 RPC 默认 Raw，订阅帧不包响应信封。Group 的 `authenticate`/`requireRole`/`requirePermission` 多层同时成立且不能被子方法取消；`middleware` 位于全局拦截器之后；`rateLimit` 是进程内固定窗口；运行时 `responseFormat` 只填未声明方法，客户端必须自行一致。
- **数据库方言与适配器**　读 `docs/engineering/database-adapters.md`。`SqlDialect` 与 `DatabaseCapabilities` 不能虚报能力；SQLite 适配器经动态加载 libsqlite3，默认容量 1、事务只接受 DEFAULT/SERIALIZABLE，`BEGIN IMMEDIATE` 写事务承担迁移锁，已有迁移与目录校验。`kotandem-data-mysql` 通过 `KOTANDEM_MYSQL` 动态加载客户端，把 `$n` 转成类型化字面量并用 SELECT 回读模拟 RETURNING 与 ON CONFLICT→ON DUPLICATE KEY UPDATE；已在本地 MariaDB 13.1.2 通过 CRUD、批量、upsert、回滚与迁移/目录校验测试，Oracle MySQL 版本仍需目标环境复测。MySQL DDL 隐式提交，迁移历史不能与 DDL 同事务回滚，脚本须幂等。`@DataSource` 可标在仓储接口或方法，生成器注入 `DataSourceRegistry` 并按读写选择路由；`ChangeFeed` 统一 `PollingChangeFeed`／`PostgresChangeFeed`，`ChangeSignal.listen` 接线。`DataSourceRouting` 不解析 SQL、不提供跨库事务。
- **模块、作用域、插件**　读 `docs/engineering/README.md` 第 1、2 节。核对传递依赖、循环、所有权、启动顺序和回滚。复用 core.config、kotandem-config 与 core.lifecycle，工厂声明直接依赖，按原键显式替换。配置变更更新预检白名单、脱敏测试及 README，执行 `./build.sh smoke` 验证原生入口。
- **生成、单编译、全量与发布**　读工程规范第 3、4 节及 `examples/engineering/README.md`。固定任务输入输出。区分 Native 符号分离、Android R8、Apple dSYM 与 Web 映射。只构建和验证用户要求的交付范围。
- **原生发布包**　读工程规范第 3、4 节与 `deploy/README.md`。`./build.sh package <目标> <debug|release>` 只打包已链接产物；版本来自 `gradle.properties` 的 `koVersion`，发版用 `KOTANDEM_VERSION` 覆盖。检查 `manifest.json` 的逐文件摘要、`.sha256`，不得把 `*-local.yaml`、凭证或本机路径打进包。systemd、nginx 示例不等于目标机验收；列出仍未验证的目标矩阵和回滚演练。
- **注释、日志、质量**　读工程规范第 5 至 7 节。区分运行日志、审计与崩溃材料，检查敏感信息和失败路径。正式后端沿用 core.logging 的受限事件与 kotandem-monitoring 插件，新增字段同步更新白名单测试。规范变更时同步受影响的示例、图册、检查和文档。

## 交付检查

在仓库根目录按影响范围执行。手写 Kotlin、Kotlin DSL 或规范变更先运行第一条。变更检查逻辑时执行最后一条。

```sh
./gradlew -PkoTarget=jvm checkStandards
./build.sh test jvm
python3 tools/test_standards.py
```

改动构建或发布脚本、标签工作流后，运行 `./build.sh package <host> debug` 与 `python3 tools/test_release.py <host> debug`。发版前在 `linuxX64`、`linuxArm64`、`macosArm64` 各自构建 release 包；跨目标只验证结构，不能替代匹配宿主上的启动与停机验收。

改动路由或响应格式时，保留现有 RPC 的路径、原始响应和幂等语义；对生成器与运行时都补正反例，并至少运行 `./build.sh test jvm`、`./build.sh smoke`。HTTP 路由还需验证路径与查询解码、正文、嵌套 group 前缀、错误状态以及响应编解码器的双端一致。

修改配置加载或应用入口时同步检查 `config/`、CLI 模板、独立客户端配置和 `--check-config` 脱敏。数据库基础读写使用显式投影和字段白名单。服务端实体及仓储接口放在登记的 persistence 包，使用 `@Id` 标记单一非空主键，`@Writable` 仅标注业务允许写入的属性。接口只声明需要的操作。动态查询和投影复用表映射。联表区分 ON 与 WHERE，右表的逻辑删除过滤放在 ON。普通分页按主键、分组分页按分组列补足稳定顺序。批量写入检查每行白名单，批量更新拒绝重复主键。托管字段不得标为可写，版本表更新和删除必须传入旧版本，禁用批量更新。命名 SQL 需显式维护相同的业务约束。内置连接池仅在同池同一协程 Job 中传播事务。默认 REQUIRED 失败后共享边界只能回滚。NESTED 使用保存点，REQUIRES_NEW 另借连接独立提交。禁止静默更改外层隔离级别和时限。声明式事务需登记服务包、在接口挂起方法上标记 `@Transactional` 并注入生成的包装类。验证提交、回滚、取消和保存点恢复。自定义数据库可显式传入当前 `SqlSession`。禁止将数据库实体放入共享契约。复杂查询放入 `src/commonMain/sql`，由插件生成事务内调用。禁止手改生成结果，保留事务顺序及并发语义。运行 `./build.sh postgres` 验证真实列名、空值、绑定和回滚。集成测试只使用临时数据库和隔离的 Redis 实例。

改动数据库执行路径时，核对普通查询、具名结果和独立主键读取在驱动边界各记录一次。拦截器与日志事件只接受白名单枚举和数值，禁止传递 SQL 文本、参数值、行数据、连接配置和原始异常。验证关闭采集、慢查询阈值、取消、提交结果未知、保存点与物理事务关联、连接池计数回收及日志拥塞。配置项同步更新示例与离线预检，监控实现由入口注入。

实体映射变更需核对生成的结构描述与 PostgreSQL 目录校验。保持配置预检离线、服务启动只读校验。版本脚本放在后端模块的 `sql/`，已应用版本不可改写。新增迁移按根 README 的编号与事务格式追加，确认显式迁移命令在隔离库中覆盖空库、重复执行、并发、历史冲突及事务回滚。不得将运行时的凭证写入脚本或生成文件。

变更 `kotandem-cli`、`kotandem-gradle-plugin`、项目模板、事务或装配生成器后，运行 `./build.sh scaffold` 验证新工程的规范检查、增量构建、依赖诊断与本机原生调用。生成器依赖只进入构建工具，运行时配置和凭证不得写入生成文件。

对 Native 变更追加匹配目标编译和可执行测试。通信变更运行 `./build.sh smoke`。订阅变更运行 `./build.sh sync` 验证断线续传、事务回滚、在线撤权、双实例广播和监听恢复，所需的 PostgreSQL 工具与 Python 依赖见根目录 README。缓存与限流变更运行 `./build.sh redis`，仅使用脚本创建的临时 PostgreSQL 和 Redis，覆盖文件配置、回环 TCP 认证、多实例额度、资料更新和存储不可用时的行为。演示工程变更运行 `./examples/engineering/build.sh test jvm`。用 `build.sh one <模块> <目标>` 验证单模块，跨模块改动用 `all <目标>`，强制重跑用 `rebuild <目标>`。区分交叉链接和目标机运行。新工程优先使用其自身检查入口。只改文档时验证链接、示例和图文一致性。

修复本次引入的违规，保留能发现回归的最小测试。手工核实描述是否准确、模块职责是否正确及自动检查未覆盖的安全边界。交付时说明变更、验证结果、未验证范围与原因。
