# KoTandem 代码与分包规范

适用于仓库内的手写 Kotlin 源码、测试及 Kotlin 构建逻辑。项目品牌固定写作 **KoTandem**，包名和构件名使用小写 `kotandem`。本规范与[工程分层](README.md)共同适用。项目专属 [Skill](../../.agents/skills/kotandem-development/SKILL.md) 使用同一份规则。

## 1. 具名类型的 KDoc

在每个手写具名类型的注解和声明之前写独立 KDoc。

**同文件的多个相关顶层类型**　同一 `.kt` 文件中有两个或更多紧密相关的顶层类、接口或具名对象时，分别用普通 KDoc 说明职责，省略三个英文标签。可写成单行或多行。例如 [Rpc.kt](../../kotandem-rpc/src/commonMain/kotlin/io/kotandem/rpc/call/Rpc.kt) 中的 `RpcClient`、`Bindings` 和 `RpcRouter` 都适用。类型别名、函数、属性、嵌套和局部声明不计入顶层类型数量。

**其余具名类型**　包括单独的顶层类型、嵌套类型、局部类型和 Gradle 任务。前三个非空内容行使用下列英文标签，每项一行，标签后紧跟半角冒号和一个空格。星号后不加短横线，职责描述可以使用中文。

```kotlin
/**
 * Project Name: KoTandem
 * Class Name: UserRepository
 * Description: 按用户标识读取服务端用户记录，隐藏数据库驱动与查询细节。
 *
 * 实现由应用持有。每次调用独立借用连接，结束后归还。
 */
interface UserRepository {
    /** 查无记录时返回 null，连接或查询失败时向调用方传播异常。 */
    suspend fun find(id: String): UserEntity?
}
```

- `Project Name:` 固定填写 `KoTandem`，示例模块、测试和构建任务也使用同一名称。
- `Class Name:` 写实际声明的简单名称，区分大小写，不带包名、类型参数或父类型。重命名时同步改 KDoc、文件、引用和测试。
- `Description:` 用一句话交代处理什么、承担什么职责及必要边界。拒绝重复类名、占位符、空话。描述后可补充生命周期、并发、资源归属和兼容性，再写 KDoc 标签。
- 两种格式都适用于所有可见性以及测试、数据、值、枚举、注解、密封类型、接口、函数式接口和具名 object。匿名对象、未命名 companion object、枚举项和顶层函数没有独立类名，不伪造类头。公开函数仍需行为文档。
- 生成器生成具名项目类型时把三行写入模板并测试生成结果。不手改 build 输出，不修改第三方源码。文件头、许可证或方法注释不能代替类描述。

## 2. 先定模块，再定职责包

**第一步，确定代码由谁维护。** 公共 DTO、请求与 API 归业务契约。跨业务通用协议才进框架 contract。业务实现通过端口访问数据，具体驱动归适配器。只有入口装配具体对象。需要独立发布、隔离平台依赖或限制传递依赖时再拆 Gradle 模块。

**第二步，选择源集。** 多端纯 Kotlin 放 `commonMain`，共享测试放 `commonTest`。原生共用逻辑放对应的共享源集。系统 API、网络引擎和互操作放平台源集。测试镜像被测包。相同 `expect/actual` 类型跨源集保持相同包名。不得仅为区分平台在包尾追加源集名。

**第三步，按职责落目录。** Kotlin 源码根为 `<module>/src/<sourceSet>/kotlin/`。其后每级目录必须与完整包名逐段相同。包段仅用小写字母和数字，以字母开头。正式框架采用约定命名空间 `io.kotandem`，不表示已取得域名或发布权限。去掉模块名的 `kotandem-` 前缀，余下连字符转为包分隔符，再加职责子包。表中每个逗号分隔的名称代表可选子包，按需要创建。

| 模块 | 包根（省略 io.kotandem.） | 按实际职责选择子包 | 边界 |
|---|---|---|---|
| kotandem-core | core | config、context、lifecycle、logging、error、audit、health、resilience | 环境配置、身份、请求上下文、审计端口、模块装配和生命周期、健康探针聚合与通用韧性策略，不引入具体引擎或传输 |
| kotandem-config | config | source、database、cache | 从独立文件和环境变量读取设置，保持驱动无关，不提供数据库连接 |
| kotandem-contract | contract | codec、validation、authorization、declarative、mapping、route、response、version、error | 通用协议规则、共享方法策略与声明式校验、映射注解、HTTP 路由声明和响应编解码约定，不存放具体业务实体 |
| kotandem-declarative | declarative | runtime | 生成包装类的授权、限流、缓存、事务、审计与定时任务注册运行期，API 依赖 core、contract、cache、data、scheduler，不依赖构建工具 |
| kotandem-rpc | rpc | call、stream、protocol、transport | 传输抽象，隐藏协议实现 |
| kotandem-client | client | proxy、transport、session | 调用代理和客户端会话，不依赖 server |
| kotandem-server | server | application、routing、plugin、middleware、transport | 接收与分派，不实现业务策略 |
| kotandem-data | data | annotation、repository、schema、statement、transaction、pool、error、outbox、dialect、stream | 数据访问端口、稳定异常分类、事务发件箱、方言描述和流式结果，不暴露驱动类型 |
| kotandem-data-postgres | data.postgres | connection、query、mapping、schema、outbox | 具体驱动、独占监听连接、行映射、目录校验、迁移事务与发件箱适配器 |
| kotandem-data-sqlite | data.sqlite | connection、schema | 动态加载 SQLite 3，提供 IMMEDIATE 事务迁移和目录校验，变更使用轮询 |
| kotandem-data-mysql | data.mysql | connection、schema | 动态加载 MySQL/MariaDB 客户端并按其方言生成 SQL 的连接适配器；提供命名锁迁移与目录校验，通知未实现，真实 MySQL/MariaDB 验收见数据库文档 |
| kotandem-cache、kotandem-cache-redis | cache、cache.redis | policy、store、codec | store 放存储端口与对应适配器，policy 放固定窗口策略与计数接口 |
| kotandem-auth | auth | authentication、authorization、principal | 身份和资源授权，私钥不进入契约 |
| kotandem-sync | sync | subscription、delivery | 协议帧、游标恢复、重试和去重。身份复核在服务端，资源授权在业务层 |
| kotandem-file | file | model、store、transfer | 文件公开元数据、存储端口与内存/本地实现、传输策略及 Range/续传辅助；不接入 HTTP、授权或限流 |
| kotandem-offline | offline | store、cache、queue、sync | KMP 客户端离线存储、读取策略、写队列与游标同步，提供 Apple Keychain 与 Linux Secret Service 适配，宿主负责调度 |
| kotandem-offline-room | offline.room | store | 可选 Android 库，Room 实体、DAO、事务和 Keystore 适配 |
| kotandem-test | test | server、database | 测试服务器、传输断言与数据库兼容性测试 |
| 应用示例 android-client | app.android | repository | 装配 Room、凭证与共享业务仓储，宿主管理生命周期 |
| kotandem-monitoring、kotandem-scheduler | monitoring、scheduler | lifecycle、metrics、tracing、export 或 job、trigger | 监控在 lifecycle 内实现 Plugin 和 EventSink，调度器按需接入；调度为单进程内存实现，JobLock/JobStore 端口只有内存实现 |
| kotandem-bom | — | — | Java Platform 约束 BOM，不含 Kotlin 源码 |
| kotandem-cli、kotandem-gradle-plugin、kotandem-codegen | cli、gradle.plugin、codegen | project、generation、generator | 构建工具独立于运行时 |
| 业务模块 user-contract、user-service | feature.user.contract、feature.user.service | api、dto、request 或 usecase、entity、mapping | 先按业务聚合，再按职责拆包 |
| 应用入口 backend | app.backend | bootstrap、config、migration、persistence、query、repository | 在入口选择实现和生命周期 |

CLI 在 `cli.project` 校验参数和初始化目录，Gradle 插件在 `gradle.plugin.generation` 连接任务与源集，生成器在 `codegen.generator` 解析契约、仓储、命名 SQL、版本脚本和静态装配。初始化项目使用 `<应用包>.<模块>.<职责>`，应用入口放在 `bootstrap`，契约放在 `contract.api`，服务实现放在 `server.service`。应用独立执行同一套类型描述和导入检查。

根工程的 `samples/user-contract` 使用 `feature.user.contract.api|dto|request`，`samples/user-service` 使用 `feature.user.service.usecase|repository`。服务端实体与生成仓储的接口放在 `app.backend.persistence`，只在 `app.backend.repository` 将实体转换为业务契约类型。声明字段默认只读，业务写入属性显式标记 `@Writable`。`@Version`、`@SoftDelete`、`@CreatedAt` 和 `@UpdatedAt` 由仓储管理，不能同时标记为主键或业务可写。独立数据库查询按业务放入 `src/commonMain/sql` 下的子目录，生成函数位于 `app.backend.query`，与迁移目录 `samples/backend/sql` 隔离。版本脚本的生成清单位于 `app.backend.migration`，共享描述放在 `data.schema`，系统目录与版本历史读写位于 `data.postgres.schema`。后端配置快照放在 `app.backend.config`，原生环境读取与模块工厂放在 `app.backend.bootstrap`。配置检查只输出白名单字段。后端与客户端入口分别放在 `app.backend.bootstrap` 和 `app.client.bootstrap`，离线资料和短期身份管理放在 `app.client.repository`，自动生成的客户端代理放在 `app.client.proxy`，服务端绑定放在 `app.backend.routing`。示例的 PostgreSQL 用户及会话仓储放在 `app.backend.repository`，实现业务与认证端口。账号和会话接口的服务端实现放在 `app.backend.authentication`。禁止在共享模型中加入密码散列、令牌摘要和内部授权记录。资料缓存装饰器放在 `app.backend.repository`，只能缓存已授权的公开资料，不能缓存角色与会话决策。Redis 原生测试放在适配器的 `src/redisTest/kotlin`，只连接独立测试实例，TCP 集成测试限本机随机端口并使用临时密码。真实数据库测试使用驱动模块的 `src/postgresTest/kotlin`，按包镜像被测代码。生成器源码放在 `kotandem-codegen/src/jvmMain` 的 `codegen.generator` 包，禁止将其作为运行时依赖。身份上下文归 `core.context`，框架运行时不依赖样例。客户端 CLI 的 `src/cliMain` 只接入桌面 Native 目标。

**独立工程示例**采用 `io.kotandem.example.engineering.<模块>.<职责>`，使示例类不占用未来框架公开包。正式工程不复制示例前缀。

| 当前模块 | 职责包 | 现有类型或入口 |
|---|---|---|
| core | core.logging | Event、Log |
| server | server.plugin | Plugin、withPlugins |
| monitoring | monitoring.lifecycle | Monitoring |
| backend | backend.bootstrap | main、runBackend、AssemblyTest 和生成的 BUILD_ID |

示例路径为 `examples/engineering/server/src/commonMain/kotlin/io/kotandem/example/engineering/server/plugin/Plugin.kt`。移动类型时同时检查 Native 的 entryPoint、生成器包名、测试、导入和文档链接。

**职责边界。** 不建立含义不清的 `utils`、`misc` 或全局 `impl` 收纳无关代码。先放入负责该行为的包，共用实现确有需要时可在所属包内建 `internal` 子包，并使用 Kotlin 可见性限制调用。包名自身不提供访问控制。新增模块要在表中登记允许的依赖与子包，复用已有规则或同步更新检查。

## 3. 编码和评审要求

| 项目 | 必须执行的规则 |
|---|---|
| 格式 | 使用仓库 [.editorconfig](../../.editorconfig)，UTF-8、LF、四空格、末尾换行，禁止星号导入。文件以主要类型命名，同一文件只保留紧密相关的声明 |
| 命名 | 类型和接口 UpperCamelCase，函数、参数、属性 lowerCamelCase，编译期常量 UPPER_SNAKE_CASE。布尔值表达判断，带量纲的值使用类型或明确单位 |
| 公开 API | 默认公开的 Kotlin 声明省略 `public`。保留必要的 `private`、`internal` 和 `protected`，明确返回类型。公开签名涉及外部类型时检查 api 依赖，避免暴露实现库。公开行为变化同步更新 KDoc、兼容样本和测试 |
| 输入与错误 | 在信任边界复验参数、身份与资源权限。写入字段使用白名单。禁止无理由的非空断言、吞掉异常、把失败当空结果或把内部异常原文返回给客户端 |
| 并发与资源 | 使用有所有者的协程作用域，不能吞掉取消。说明 suspend 与 Flow 的取消、背压和重放语义。事务失败回滚，关闭失败保留原异常。不要在单例保存请求级身份 |
| 注入与扩展 | 使用构造器注入，由入口显式装配。业务代码不查找全局容器。插件验证稳定 ID，启动失败逆序释放资源，已有端口优先于新增抽象 |
| 日志 | 使用类型化事件、稳定编码及白名单字段，禁止原始请求、凭证、个人资料和未处理异常消息。只有受控日志出口可直接输出 |
| 注释 | 描述难以推断的原因、失败后果或兼容约束。刻意简化使用 `// ponytail:` 说明限制与升级条件。拒绝重复代码、过期说明和无依据的性能承诺 |
| 测试 | 非平凡逻辑保留最小可运行回归检查，覆盖正常路径和关键失败分支。合约修改验证两端与旧版本，平台代码在匹配目标验证 |

## 4. 检查范围

在仓库根目录执行以下命令。

```sh
./gradlew -PkoTarget=jvm checkStandards
./build.sh test jvm
python3 tools/test_standards.py
```

[Gradle 检查](../../tools/standards.gradle.kts)使用 Kotlin 语法树读取声明。当前工程编译和 check 任务会先执行它。它检查仓库手写 .kt 和 .kts 的类头与星号导入，检查 .kt 包名格式和目录一致性，检查工程示例与 kotandem- 模块的包前缀，以及 commonMain 中直接导入的 java、javax、android 和 platform 包。跳过构建输出、隐藏目录和 node_modules。编译器解析 API 只在构建时使用，升级 Kotlin 需运行[规则回归](../../tools/test_standards.py)。

多顶层类型文件兼容已有三行 KDoc，使用该格式时仍校验标签和类名。评审时核对同文件类型是否紧密相关、职责描述是否准确、是否省略多余的 `public`，并检查分包职责、同名类型冲突、跨模块依赖、格式、协议安全、并发和日志隐私。未来独立的 Gradle 根工程要显式应用此检查脚本并校验任务依赖。
