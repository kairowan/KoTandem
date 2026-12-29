# 框架通用能力（第四至第十三阶段）

2026-12 起，KoTandem 在原有生命周期、RPC、数据访问和生成器之上补齐了请求上下文、声明式契约、执行期限、并发准入、缓存策略、异步数据库、订阅多路复用和运维接口，随后加入资源作用域、韧性策略、健康探针、类型化查询与映射、声明式运行期、文件传输、客户端离线能力、导出与工程工具。本页给出实现边界和入口；具体参数以源码中的 KDoc 为准。读入和写入的稳定 JSON 字段只做加法，旧客户端和旧路由继续可用。文中“未接入”“内存实现”“未验证”均为当前边界，不等同于生产保证。

## 0. 本轮语义修正（覆盖旧说明）

| 主题 | 当前实现 |
|---|---|
| 缓存按 key 失效与跨实例通知 | `Cache.invalidate(key)`／`invalidateAll(keys)` 先删除本地各层对应键，再删除 L2；注入 `CacheInvalidationPublisher` 后发布键名。远端订阅者调用 `Cache.invalidateLocal(keys)` 只清本地层，不能再次广播；`CacheInvalidationChannel.bindRemoteInvalidations(cache)` 提供绑定。`RedisInvalidationChannel` 使用独立连接和 `kotandem:<namespace>:v1:invalidate` 频道，断线后每 500ms 重连。 |
| Outbox 租约与版本 | `OutboxLease` 带 `leaseId`、`leaseUntilMillis` 和 `version`。`claim` 每次签发新 `leaseId` 并递增 `version`；`acknowledge`、`reschedule`、`deadLetter`、`renew` 只有消息 ID、`leaseId`、`version` 都匹配且租约未过期才成功。`OutboxRelay` 投递期间按 `renewalMillis` 续租；过期后的迟到操作计入 `leaseLost`，不会改动新租约。对应 [008_outbox_leases.sql](../../samples/backend/sql/008_outbox_leases.sql)。 |
| 全链路 Deadline | 客户端每次逻辑调用只有一个 `Deadline`：取父上下文剩余预算与 `ClientConfig.timeout.request` 的较短值。看门狗覆盖令牌读取、会话刷新、请求编码、每次尝试的插件、退避等待和响应解码；到期为 `ClientFailure(REQUEST_TIMEOUT)`。`X-Request-Timeout-Ms` 发送剩余毫秒（1 至 86 400 000），服务端与自身默认期限取较小值；认证、准入、读取正文、幂等、拦截器、业务和数据库共享这一期限，服务端超时为 `DEADLINE_EXCEEDED`（504）。 |
| afterCommit | 只有最外层事务提交成功才按登记顺序执行。回调在连接已归还、当前协程的事务绑定已移除之后以 `NonCancellable` 运行，可以重新开启数据库事务；失败包装为 `AfterCommitFailed`，已生效事务保持提交，不会回滚。 |
| `@Idempotent` 与 401 刷新 | 使用 `ClientSession` 时，带幂等键的 `@Idempotent` 调用在明确的 401／`unauthenticated` 后最多刷新一次，并用同一自动键或显式键重放。`@ReadOnly` 与 `session(retryableReads = …)` 的规则不变。 |
| retry 配置面 | `ClientConfig.retry { … }` 的 `idempotentMethods`、`keyedMethods` 都可以留空，只配置 `maxAttempts`（1 至 10，包含首次发送和刷新后的重放）与 `initialDelay`（1ms 至 30s）即可生效。重试资格来自共享契约的 `@ReadOnly`、带键的 `@Idempotent` 或显式名单；默认不重试，只重试网络故障、超时和明确的 `503 service_unavailable`。 |
| 权限复验 | 服务端在幂等重放前用本次重新认证的主体调用 `RpcRouter.authorize`，按当前角色、权限与 Group 要求复核，不会直接复用旧成功响应。订阅每次发送下一条前也重新认证、复核方法权限，并重新执行带资源授权的读取。授权被撤销后不会继续交付。 |
| 订阅发送前重读 | 客户端确认上一条之后，服务端先重新读取并复核，再生成下一条 `Delivery`；读取期间不持有确认等待阶段的数据库连接。单订阅与多路复用共用这一规则。 |
| RpcResponse | `RpcInterceptor.intercept` 的 `next` 和返回值改为 `RpcResponse(body: String)`。拦截器提前返回时必须自行给出合法 JSON 正文；服务端 `dispatch` 仍返回 `String`。 |
| traceparent 与租户 HTTP | 入站 `traceparent` 必须是唯一的合法 W3C 值；与 `X-Trace-Id` 的 traceId 冲突、重复或非法均返回 `invalid_request`。合法值时生成 `RpcTrace`（本地 `spanId` 与入站 `parentSpanId`）交给完成回调。`X-Tenant-Id` 同样只接受唯一合法值并进入 `RequestContext.tenantId`／`TenantContext`；缺失时保持无租户的旧行为。客户端从当前 `TenantContext` 取值，在 RPC、HTTP、订阅和文件请求发送。 |

## 1. 请求执行

### RequestContext 与期限

[RequestContext](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/context/RequestContext.kt) 是协程上下文元素，包含 `requestId`、`traceId`、已验证的 `principal`、`procedure` 和单调时钟 `deadline`。它不包含原始 Token、请求体、数据库连接或可变容器。

```kotlin
val context = currentRequestContext()
val subject = context.principal?.subject
val remaining = context.deadline?.remaining
```

在 `withRequestContext(context) { ... }` 中使用 `currentRequestContext()` 读取。没有请求上下文的后台任务用 `requestContextOrNull()`；直接调用 `currentRequestContext()` 在缺失时明确失败。处理或认证后可用 `withPrincipal` 换绑身份，用 `withTimeout` 收紧预算，二者都保留原请求标识。

客户端为每个逻辑调用生成 `X-Request-Id` 和 `X-Trace-Id`，并用 `X-Request-Timeout-Ms` 发送剩余预算。服务端只接受 1 至 64 位有界标识，未提供时自行生成；服务端把两者写回响应头，并在 `rpc.completed`／`sync.closed` 事件中携带。服务端把客户端预算与 `server.timeout.requestMillis` 取较小值，作为总期限；在认证、请求体读取、排队、拦截、业务和数据库访问之间共享同一剩余时间。超时使用独立的 `DEADLINE_EXCEEDED`（504），与外部取消不同。

### 固定顺序与拦截器

HTTP RPC 进入后依次执行：

1. 读取并校验关联头，计算总期限，创建 `RequestContext`。
2. `RequestAdmission` 申请全局执行名额；无可用名额时按 `maxPendingRequests` 有界排队。
3. 框架验证 Bearer 凭证；匿名方法只来自生成器生成的公开路由。
4. 校验路由存在；不存在的路由不会到达业务拦截器。
5. 按 `@Idempotent` 策略验证并复用幂等键。
6. 读取有界请求体。
7. 按注册顺序执行已认证的 [RpcInterceptor](../../kotandem-rpc/src/commonMain/kotlin/io/kotandem/rpc/call/RpcInterceptor.kt)；异常按相反方向展开。
8. 生成的绑定解码请求、执行校验器、检查 `@RequireRole`／`@RequirePermission`，最后进入业务实现。

证书、解码和生成校验位于业务前；拦截器可以提前返回，但不能在没有认证的情况下进入受保护处理器。认证或输入校验失败会返回稳定公开错误，不包含驱动文本。

默认准入值来自 `ServerLimits`：`maxRequests=256`、`maxPendingRequests=128`、`maxSubscriptions=1000`、`maxSubscriptionsPerUser=5`、`requestTimeout=10s`、`queueTimeout=500ms`。服务端排队满、逐方法并发满或订阅额度满返回 `OVERLOADED`（503）。同类配置对应 YAML 的 `server.concurrency.*` 和 `server.timeout.*`，也可用 `KOTANDEM_MAX_REQUESTS` 等环境变量。逐方法并发可用 `ServerLimits.requestConcurrency`；尚未从 YAML 动态解析方法名。默认值是安全起点，目标部署仍需压测后再定值。

### 异常分类与公开映射

[data.error](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/error/DatabaseException.kt) 定义独立于传输层的异常：`ConnectionAcquireTimeout`、`DatabaseUnavailable`、`TransactionTimeout`、`CommitResultUnknown`、`ConstraintViolation`、`SerializationFailure` 和 `DeadlockDetected`。连接池等待超时不再使用通用 `error("...")`；`CommitResultUnknown` 会被淘汰连接，调用方不得自动重放写入。

应用入口注入 `mapFailure`。样例的映射为：连接耗尽／数据库不可用 → `UNAVAILABLE`，事务或查询期限 → `DEADLINE_EXCEEDED`，提交结果未知 → `OUTCOME_UNKNOWN`，唯一／外键冲突 → `CONFLICT`，检查约束 → `INVALID_REQUEST`，序列化冲突／死锁 → `CONFLICT`。数据模块不依赖 RPC 或服务端。

## 2. 共享契约与声明式开发

`@RpcMethod` 仍是路由声明。共享接口现在可同时声明以下协议属性，生成器把它们放入 `Procedure.policy`，客户端和服务端不再分别维护字符串名单：

| 注解 | 生成后的行为 |
|---|---|
| `@ReadOnly` | 客户端允许按部署重试；服务端仍复验身份 |
| `@Idempotent` | 客户端每次逻辑调用复用同一个自动键；服务端拒绝缺键，重放返回已保存响应 |
| `@Anonymous` | 只生成无身份绑定；接口内全部方法必须使用同一访问模式 |
| `@RequireRole`、`@RequirePermission` | 生成的绑定在业务前检查服务端授予的集合；不会替代资源归属检查 |

### 参数校验

校验注解位于 `io.kotandem.contract.validation`。生成器读取 API 源和契约模块 `src/commonMain/kotlin` 下的 DTO，生成 KMP 无反射 `RequestValidator`，并挂到 `RpcMethodPolicy.validator`。支持 `@NotBlank`、`@Length`、`@NoControlCharacters`、`@Trimmed`、`@Range`、`@Size`、`@Matches`，覆盖可空值、嵌套 DTO 和循环类型保护。字段路径稳定（例如 `request.username`），违规码为 `not_blank`、`length`、`no_control_characters`、`trimmed`、`range`、`size`、`matches`。

生成的客户端代理先校验再发请求；服务端绑定在解码后再次校验。`ErrorBody.fields` 只在 `invalid_request` 时携带公开字段错误，不包含值。业务层保留的资源授权和快速失败检查仍可继续存在。

### 幂等与重试来源

样例的 `v1.user.update` 标注 `@Idempotent`。`KoTandemClient.call` 未显式给键时会生成本次调用键；重试复用同一键和请求体。`@ReadOnly` 无需部署端名单即可重试。`ClientConfig.retry` 仍保留：名单可以留空，只调整尝试上限与初始退避也会作用于共享契约已经允许的方法；`retryableReads` 与 `IdempotentRpcClient` 不删除。`ClientSession` 在只读、带幂等键的 `@Idempotent` 调用或显式 `retryableReads` 中最多刷新并重放一次。服务端在重放保存的幂等响应前会用本次认证的主体重新执行方法授权。

PostgreSQL 的 006 和 009 迁移必须先于启用这些写方法；幂等作用域包含租户、过程、主体和键。旧手工库未应用 006 时，`v1.user.update` 会失败而不是降级为无幂等写入。

### 契约兼容性插件

Gradle 插件提供 `compatibility(project(":contract"), baseline = "contract.json")`。它注册源码级清单任务与兼容检查任务（`:contract` 为 `generateContractManifest`／`checkContractCompatibility`），不需要契约模块带 JVM 目标；生成器通过外置 `kotandemGenerator` 类路径运行。清单记录路由、传输模式、访问／重试／幂等策略、角色权限、参数顺序与类型、返回类型、DTO 字段的可空性／默认值／校验约束。删除路由、改变签名或策略、在输入可达类型中新增字段等会失败；新增路由和响应类型中的带默认值可选字段可以通过。

样例同时保留原 `kotlinx.serialization` 描述符检查，任务改名为 `generateRuntimeContractManifest`／`checkRuntimeContractCompatibility`，基线为 `contract-runtime.json`。两种检查的边界和基线不能相互覆盖。

### 客户端插件

[ClientPlugin](../../kotandem-client/src/commonMain/kotlin/io/kotandem/client/transport/ClientPlugin.kt) 包裹每次网络尝试，可读取 `ClientRequest.context`（请求 ID、追踪、期限）、尝试次数并添加自定义非保留头，然后调用 `next()`。它不能修改 `Authorization`、`Content-Type`、`Idempotency-Key`、`X-Request-Id`、`X-Trace-Id` 或超时头。插件异常不自动变成可重试网络故障；取消和重试仍由框架策略决定。内置的自动请求头、认证刷新和重试不依赖插件安装。

## 3. 数据访问

### 异步 PostgreSQL、取消和期限

`kotandem-data` 新增可选 `AsyncSqlConnection` 接口，默认委托同步驱动，已有 `SqlConnection` 实现无需更改。内置 `ConnectionPool` 对异步连接等待 `beginAsync`、`queryAsync`、`commitAsync`、`savepointAsync` 等版本，请求 Deadline 会传递给 BEGIN、排队事务、查询和独立主键读取。协程取消会发起 PostgreSQL 取消并排空结果；无法恢复的连接由复用检查淘汰。

`postgres(...)` 现在默认使用异步连接（`nonBlocking = true`），传入 `nonBlocking = false` 可走原路径；`postgresAsync(...)` 显式选择。异步驱动使用 `PQsendQueryParams`、`PQflush`、`PQconsumeInput`、`PQisBusy`、`PQgetResult` 等 API，等待套接字就绪时使用 IO 调度器；普通查询仍在驱动边界完整复制。取消排空有 5 秒上限，超时则淘汰连接。`CommitResultUnknown` 仍禁止自动重放。

连接池异常回收按分类判断：业务失败后已成功回滚且连接检查通过的连接可复用；约束、死锁和序列化冲突不再一律淘汰物理连接；连接断开、回滚失败或提交结果未知则淘汰。

### 流式查询、COPY 与可取消建连

`Database.stream(sql, vararg parameters, batchSize, maxRows, timeoutMillis)` 返回冷 `Flow<SqlRow>`。每次 collect 重新执行 SQL，使用独立连接和独立只读事务，不加入调用方当前事务；旧数据库实现默认明确拒绝。`postgres(...)` / `postgresAsync(...)` 的 `streamCapacity` 默认 1，流式名额和普通连接池分开计数：长流不占普通业务连接，新的流最多等待 `acquireTimeoutMillis` 取专用名额。驱动在 `PQsendQueryParams` 后调用 `PQsetSingleRowMode`，逐条或按 `batchSize` 复制 `PQgetResult` 中的行到 `SqlRowSchema`（列名复制、重名与行宽校验、NULL 保留），不携带 PGresult 指针。最多缓冲一个批次后向消费者逐行 emit，消费者慢时服务端数据留在套接字/服务器侧形成背压。

`maxRows` 是流正常结束时的发射上限，达到后取消并排空剩余结果，Flow 正常结束；0 不执行查询。`timeoutMillis` 大于零覆盖排队、读取与消费者处理（同时存在的 `RequestContext` 截止时间与它取更短者），到期抛出 `TransactionTimeout`，清理排空最多还有 5 秒恢复窗口。取消、超时、消费者异常或列校验失败会发取消并排空，随后回滚并检查会话，能恢复则复用，恢复失败或排空超时则淘汰连接。

`postgresCopy(...)` 是只在 `kotandem-data-postgres` 提供的原生适配器端口：固定 CSV 格式的 `copyIn(table, columns, Flow<List<String?>>)` 和 `copyOut(table, columns, onRow)`。表名可带一个 schema 前缀；标识符按 PostgreSQL 规则引用，不接受原始 COPY SQL。每次操作有独立行数和字节数上限；COPY 运行期错误或取消会取消并淘汰专用连接，经关闭连接回滚未提交事务（导出之前已交付的行不会撤回）。普通 DDL、事务和查询仍应使用 `postgres(...)` 的连接。

流式查询与 COPY 的专用连接使用 `PQconnectStartParams` / `PQconnectPoll` 建立，轮询间检查协程取消；普通连接池的 `connect` 回调仍是同步签名，其 `PQconnectdbParams` 建连仍会阻塞。可取消建连、异步查询和 COPY 根据 libpq 当前需要的读写方向，在 `Dispatchers.IO` 上用 POSIX `poll` 等待当前 `PQsocket`。套接字就绪时立即返回。普通异步池容量大于 1 时，查询等待读取结果的前 1 毫秒使用单连接就绪等待，超出后交给池内的 [SocketSelector](../../kotandem-data-postgres/src/nativeMain/kotlin/io/kotandem/data/postgres/connection/SocketSelector.kt)。macOS 使用 kqueue，Linux 使用 epoll。多个慢查询共享一个 IO 任务，撤销登记后才允许归还连接。登记序号防止迟到的事件匹配到复用的描述符。最后一个等待者取消后，空闲队列在下一次唤醒时回收，内核等待上限为 25 毫秒。容量为 1 的池、流式专用连接、COPY、建连、发送和取消排空仍按单连接等待，每次最多 10 毫秒。libpq 的主机名解析仍可能同步阻塞。

### 批量、游标和诊断

- `SqlRepository.findByIds(ids, keyOf)` 对主键按 1000 个分片，使用显式投影和逻辑删除条件；空列表零查询，结果按调用方顺序返回并去重。
- `ResultQuery.cursorBy(key, size, after, descending, keyOf, filter)` 返回 `CursorPage(items, nextCursor, hasMore)`。固定按唯一非空键排序，多取一行判断下一页，值全部参数化；分组和聚合投影明确拒绝。
- `QueryDiagnostics` 包装当前事务的 `SqlSession`，按操作和去 SQL 字面量后的结构指纹累计 `QuerySnapshot`；不保存 SQL 原文、参数或行数据，可用于发现同一事务内重复查询。

### 提交后回调与发件箱

事务内调用 `afterCommit { ... }`；只有最外层提交成功后才按登记顺序执行，回滚、保存点回滚、提交失败和取消会丢弃。回调在执行前已经归还连接并移除当前协程的事务绑定，因此回调里可以重新开启事务或再次使用同一连接池；它运行在 `NonCancellable` 中，失败抛 `AfterCommitFailed`，不会回滚已生效事务；含嵌套保存点中的动作只在保存点释放后并入外层。调用方仍应使回调可重试，不能把外部副作用当作数据库原子性的一部分。

[Outbox](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/outbox/Outbox.kt) 提供消息、带 `leaseId`／`leaseUntilMillis`／`version` 的 `OutboxLease`、存储端口、`OutboxRelay`、可选 `Inbox` 去重和内存测试实现。`enqueue(session, message)` 必须加入调用方业务事务；中继领取会签发新租约，跳过已领取行，在投递期间按 `renewalMillis` 续租，失败按退避重排，达到 `maxAttempts` 后转死信并保留可显式重新投递的能力。确认、重排、转死信和续租都核对消息 ID、`leaseId`、`version` 与过期时间；租约丢失计入 `OutboxDispatch.leaseLost`，迟到写入不会改动新租约。至少一次投递，消费方按消息 ID 去重。PostgreSQL 实现是 [PostgresOutboxStore](../../kotandem-data-postgres/src/nativeMain/kotlin/io/kotandem/data/postgres/outbox/PostgresOutboxStore.kt)，对应 [007_outbox.sql](../../samples/backend/sql/007_outbox.sql) 和 [008_outbox_leases.sql](../../samples/backend/sql/008_outbox_leases.sql)。指定 `topic` 后，入队、领取、租约操作和死信重投仅限指定主题。

[PostgresInbox](../../kotandem-data-postgres/src/nativeMain/kotlin/io/kotandem/data/postgres/outbox/PostgresInbox.kt) 使用 [010_inbox.sql](../../samples/backend/sql/010_inbox.sql) 的联合主键按消费者与消息 ID 去重。同一协程 Job 在同一数据库的 REQUIRED 事务内写入业务数据时，收件记录与业务写入一起提交或回滚。示例后端可启用[资料缓存失效](../guide/reference.md#可选的跨实例资料缓存失效)，在资料更新事务内入队。Redis 删除和发布是可重复的外部操作，无法随数据库事务回滚。

## 4. 缓存与 Redis

[Cache](../../kotandem-cache/src/commonMain/kotlin/io/kotandem/cache/policy/Cache.kt) 是有界 L1 + 可选 L2 的两层加载器：空值缓存、TTL 抖动、SingleFlight、批量读取、按 key 失效、上下文期限以及可注入的命中／加载／合并／降级观察器。加载和等待使用当前请求的剩余期限；缓存失效让正在进行的加载不再回填。认证、权限、会话撤销不默认采用这套缓存。`AfterCommit` 端口由调用方注入事务边界，`CacheInvalidator.afterCommit` 可登记提交后失效。

失效按具体 key 生效，不会清空无关条目。可注入 `CacheInvalidationPublisher`／`CacheInvalidationChannel`（[缓存失效通道](../../kotandem-cache/src/commonMain/kotlin/io/kotandem/cache/policy/CacheInvalidationChannel.kt)）：本实例先删本地层，再广播键名；远端实例用 `invalidateLocal(keys)` 只清本地层，不能再次广播。[RedisInvalidationChannel](../../kotandem-cache-redis/src/nativeMain/kotlin/io/kotandem/cache/redis/store/RedisInvalidation.kt) 使用独立 Redis 连接和命名空间派生的频道，订阅断线每 500ms 重连。样例通过 `redis.profileInvalidation` 开启中继和本地订阅。`TenantScopedCache` 用带长度前缀的租户键隔离缓存和失效，不会校验调用者是否有权访问该租户。

[Redis](../../kotandem-cache-redis/src/nativeMain/kotlin/io/kotandem/cache/redis/store/Redis.kt) 支持可配置最大连接数（默认 8）、批量 `getAll`／`applyAll` 的 RESP Pipeline，以及 `min(1000ms, RequestContext.deadline)` 的命令期限。Pipeline 按顺序完整读取响应；超时、取消或半包会关闭连接且不重放。批量写入不是事务，不承诺全部成功。缓存值仍限 64 KiB，键和值不进入日志。

## 5. 订阅与实时同步

旧 `/sync/{procedure}` 与默认 `observe` 保持不变。协议可把 `Subscribe`、`Delivery`、`Ack` 加上可选 `id`，`Subscribe` 再加 `procedure`；`Unsubscribe` 的线上 JSON 字段是 `"unsubscribe"`。未出现这些字段的旧帧序列化结果不变。

服务端新增共享端点 `/sync/multiplex`。一条 WebSocket 可为多个订阅并发服务：每个订阅有独立游标、ACK、身份复核、额度、期限和错误；单订阅失败只发送该 `id` 的错误帧。写端用有界队列串行发送，读端只做分发，订阅在收到自己的 ACK 前不发送下一条；单条 TCP 连接写满仍会阻塞该连接上的所有订阅。连接级错误才关闭整条连接。单订阅和复用端点都在发送下一条前重新认证，调用 `RpcRouter.authorize` 复核当前角色／权限，并重新执行带资源授权的业务读取；确认等待期间不占用数据库连接。

客户端使用 `KoTandemClient.observeMultiplexed` 显式选择多路复用。每个冷流分配独立订阅 ID，取消时发送注销；共享连接断开时按已交付游标重订阅并去重，单订阅错误和一次会话刷新只影响对应流。`connectionState` 仍按订阅计数，最后一个订阅注销后释放连接。旧服务端没有新端点时新客户端会明确失败，不静默降级。

## 6. 监控、调度与审计

- [Monitoring](../../kotandem-monitoring/src/commonMain/kotlin/io/kotandem/monitoring/lifecycle/Monitoring.kt) 新增 RPC 延迟直方图、按有界过程／状态类别的统计、`Metrics` 新字段和 `exportPrometheus()`；提供受控的 `TraceSnapshot` 最近 span 环形缓冲与 W3C `traceparent` 解析／生成。追踪标识只来自通过格式校验的字段，不采集载荷、身份或异常文本。服务端已解析入站 `traceparent` 并通过 `onTrace` 回调给出 `RpcTrace`；样例入口尚未把该回调接到 `Monitoring.record(event, spanContext)`，自动记录仍会生成本地 spanId 且没有父 span，详见第 14 节。
- 新模块 `kotandem-scheduler` 提供 `JobScheduler`：固定延迟／固定间隔／Cron、超时、重试退避、抖动、全局与任务并发上限、单任务不重叠、可选 `JobLock` 租约、取消、关闭排空和精简 `JobReporter`。它是单进程内存调度器，没有分布式协调；`JobStore` 提供 JSON 文件持久化与恢复助手，`JobLock` 仍只有内存实现。详见第 14 节。
- `io.kotandem.core.audit` 提供 `AuditEvent`（动作、结果、主体、对象类型／ID、请求和追踪 ID）和 `AuditLog`，由应用注入 `AuditSink`。字段白名单拒绝控制字符和过大动作名，不接收令牌、载荷、SQL 参数或异常文本。审计出口与普通运行日志分别配置。

## 7. CLI 与工程诊断

- `kotandem init` 支持 `--preset minimal|backend|kmp-mobile|fullstack`、`--client native-cli|kmp-shared`、`--db none|sqlite|postgres|mysql`、`--offline`、`--sdk-mode local|maven`、`--dry-run` 和 `--json`。`minimal` 保留原有单根构建模板；其余组合采用独立子模块 `build.gradle.kts` 与 `kotandem.yaml` 清单，其中 `kmp-mobile` 和 `fullstack` 默认生成共享 Compose 页面、Android 应用和 Xcode 工程，`kmp-shared` 生成 JVM、iOS 与 XCFramework 共享客户端门面（可选接入 `kotandem-offline`），数据库预设生成实体、仓储、初始 `001_init.sql` 迁移与原生连接/迁移引导。
- `kotandem generate feature NAME [--http]` 生成共享 API（默认 `@RpcMethod`，`--http` 生成 `@Group`/`@Get`/`@Path`）、DTO 和服务桩并接线；`kotandem generate repository NAME` 生成实体／仓储并登记持久化包；`kotandem migration create NAME` 生成下一个连续编号的事务 SQL；`kotandem doctor [--database] [--json]` 离线检查 SDK、Java、Gradle、工程结构、配置占位符、生成目录、迁移连续性和契约基线；`kotandem dev` 委托 Gradle 连续或单轮构建。
- 只读诊断另有 `kotandem migration status [--json] [--connect]`、`kotandem migration preview [VERSION|NAME] [--json] [--sql]`、`kotandem inspect SELECTOR [--json] [--contract FILE]`、`kotandem openapi [--contract FILE] [--out FILE] [--check]` 与 `kotandem sdk --language typescript|swift --out DIR [--contract FILE] [--check] [--force]`。`migration status --connect` 只检查数据源配置是否存在并仍报告 `SKIP`，CLI 不打开数据库连接；完整命令清单见[根 README](../../README.md)。
- 名称规则：feature 为 `[a-z][a-z0-9]{0,31}`，repository 为 UpperCamelCase，migration 为小写 snake_case。已存在冲突内容不会覆盖。`doctor` 的 YAML 检查是基础子集，完整 Gradle／配置校验和外部数据库／Redis 连接明确标为跳过。
- `kotandem init` 生成的新工程在 `kotandem {}` 中接入 `compatibility(project(":contract"), baseline = "contract.json")`，并带有初始契约基线；`build.sh` 调用 `checkContractCompatibility`。修改契约后应按命令更新并审阅基线。

## 8. 验证入口与限制

常用验证：

```sh
./gradlew -PkoTarget=jvm checkStandards
./build.sh test jvm
./build.sh smoke
./build.sh postgres
./build.sh sync
./build.sh redis
./build.sh scaffold
python3 tools/test_faults.py macosArm64 --variant debug
./build.sh package macosArm64 debug
```

`tools/test_soak.py` 以真实后端、临时 PostgreSQL／Redis 执行读写负载并输出分位数；`--hours 24` 才是 24 小时稳定性门槛，短时运行只验证脚本和基本恢复。macOS ARM64 调试构建已完成[低负载 PostgreSQL HTTP 长稳](offline-operations.md#6-回归与长稳)，未覆盖 WebSocket 和积压。`tools/test_faults.py` 注入截断请求、准入过载、非法关联头和重启恢复；更细的取消、超时和断线下游场景由客户端、连接池和数据模块的单测覆盖。

已知未覆盖或刻意保留的边界：普通 PostgreSQL 连接仍同步建连；共享事件队列仅覆盖多连接普通异步池的长读等待；流式查询使用独立只读事务，不提供加入当前事务的游标；COPY 仅支持固定 CSV 文本、无任意导出查询；默认并发值未做目标部署压测；调度器为单进程内存调度，JobLock 只有内存实现，JobStore 支持 JSON 文件持久化；资料失效中继仅覆盖 PostgreSQL，系统凭证存储已在 macOS ARM64 和 Android 模拟器验证；配置重载已接入正式入口 API、候选提交前回调和显式轮询，但没有文件系统事件监视，应用仍需为资源重建提供自己的原子回调；OTLP 已能按配置接入样例入口并由资源生命周期排空，但尚未有真实 Collector 的持续集成验收；续传会话可选目录持久化，但目录只支持单实例、无跨进程锁；源码契约清单不展开继承、泛型、类型别名或自定义序列化器；iOS／JS／Linux 的运行行为没有在本次环境中逐一验证。所有“未验证”项都应视为上线前仍需完成的工作，而不是已通过。

## 9. 文件传输（第十一阶段）

完整端口、策略和验证范围见 [kotandem-file](../../kotandem-file/README.md)。

`kotandem(files = FileStorage)` 启用受 Bearer 保护的 `/files/{id}` 路由；不提供存储时不注册。所有文件请求复用服务端的 `X-Request-Id`、`X-Trace-Id`、`traceparent`、租户和期限校验、全局准入、完成回调与追踪出口，错误体沿用 `{"code":"..."}`。缺失或无效凭证返回 401；认证后调用 `fileAccess(principal, action, id, info)`（`FileAction.Upload/Download/Info/Delete`），拒绝返回 403。默认策略拒绝所有文件访问（403，已有默认拒绝回归测试）；公开存储需显式传入 `PublicFileAccess`，私有存储必须接管归属和租户策略。访问检查先于不存在判断，不能借 404/403 的差异探测未授权文件；已存在文件的 `FileInfo` 会作为第四个参数交给策略。

端点：

- `PUT /files/{id}?name=<名称>&overwrite=<true|false>`：以请求流顺序调用 `FileStorage.save`，不把整个请求体读入内存。`Content-Type` 取规范基础类型，`Content-Length` 作期望长度，`X-File-Checksum: fnv1a64:<hex>` 可选。同 ID 不覆盖时返回 409；策略与大小拒绝映射 413/415，缺名/非法元数据 400，存储校验失败 400，损坏 500，成功返回 `FileInfo` JSON。
- `GET /files/{id}`、`HEAD /files/{id}`：下载或仅元数据。响应带 `Accept-Ranges: bytes`、`ETag`（`"fnv1a64-<hex>"`）、`Content-Disposition: attachment`（含 RFC 5987 文件名）、`X-Content-Type-Options: nosniff` 和 `Cache-Control: no-store`。单段 `Range` 返回 206 与 `Content-Range`，不可满足返回 416 与 `bytes */size`，非法 Range 400；`If-Range` 与当前 ETag 不符时忽略 Range 返回完整 200。`GET /files/{id}/info` 只返回元数据，`DELETE /files/{id}` 返回删除前元数据。
- 可续传上传：`POST /files/{id}/upload` 带 JSON `{name, contentType, totalSize, overwrite?, checksum?}` 初始化或复用同元数据会话，返回 `ResumeState`；`GET /files/{id}/upload` 探测已确认前缀；`PATCH /files/{id}/upload` 带 `Content-Range: bytes start-end/total` 顺序提交分块；`POST /files/{id}/upload/complete` 组装后写入 `FileStorage` 并返回 `FileInfo`；`DELETE /files/{id}/upload` 取消会话。偏移不连续返回 409，块超限 413，完整长度不符 400，会话缺失 404。空文件可立即 complete。

续传会话按 `(tenantId, principal.subject, id)` 隔离，受 `FileResumeLimits(maxSessions=64, maxBufferedBytes=64 MiB, idleTimeout=5min, maxChunkBytes=1 MiB)` 约束：单块与所有会话合计缓冲都有上限，超限 413/503，空闲会话在下次会话操作时回收；完成或取消即释放。完成时需要额外组装副本，峰值内存约为上限的两倍。默认只在进程内存保存；`kotandem(..., fileResumeDirectory = ...)` 启用目录持久化后，元数据用临时文件原子替换，已确认分块追加到独立数据文件，启动时按当前界限与空闲期限恢复连续前缀，最终保存成功、取消或过期会删除两份文件。目录实现没有跨进程锁或外部协调，同一目录同一时间只允许一个服务实例使用，也不加密临时文件。`UploadChunkAssembler` 同时用于校验顺序分块、长度和期望 FNV-1a 摘要。

**重启与重试**　分块追加后原子替换元数据，记录已确认字节数与累计 FNV-1a 校验和。恢复前检查实际大小、声明长度和剩余额度，只读取已确认的前缀。前缀通过校验后裁去未提交的尾部。截断、校验失败或超限的文件不恢复。旧元数据没有提交位置，只有空前缀或通过完整校验的成品可以恢复。旧的部分上传需重新初始化，同键重新初始化会替换旧数据。升级前建议先完成已有上传。

元数据更新失败时尝试从最后一次提交恢复。最终存储保存失败后可以在空闲期限内重试完成请求。提交期间同一会话的并发修改和取消返回冲突。会话日志与最终存储之间没有跨存储事务，若在最终保存后、会话清理前崩溃，应先核对最终文件。上述恢复针对进程中断，未验证物理断电时的持久性。

客户端通过 `KoTandemClient.fileTransfer`（或 `FileTransferClient(client)`）使用：`uploadFile(id, name, contentType, source, overwrite, resume, chunkSize, checksum, onProgress)`、`downloadFile(id, range, resumeFrom, onProgress, sink)`、`downloadFileFlow(...)`、`fileInfo(id)`、`deleteFile(id)`、`uploadStatus(id)`、`cancelUpload(id)`。`source` 由上传方法在成功、失败或取消时关闭；`resume = true` 要求已知 `source.size`，客户端先初始化/探测会话，再用 `Content-Range` 逐块确认，网络故障或 409 后探测已确认偏移继续，进度不回退。下载先读取元数据，`range` 或 `resumeFrom` 发送 `Range`/`If-Range` 并校验 206 与 `Content-Range`，响应异常为 200 时以 `ClientError.FILE_TRANSFER` 失败而不是拼接不同版本。进度使用 `TransferProgress`，`totalBytes` 是本次上传大小或本次下载区间长度。文件调用共享客户端的 baseUrl/TLS 限制、token/`ClientSession` 一次 401 刷新、`RequestContext` 的请求号/追踪/租户、期限看门狗和 `ClientPlugin` 请求头；流式下载的正文不经过会缓冲 `ClientResponse.body` 的插件改写，插件仍可添加请求头并观察状态。HTTP 413/415/409/404/403 等映射为稳定 `RpcFailure`，416 映射为 `INVALID_REQUEST`，本地流异常为 `ClientError.FILE_TRANSFER`。

限制：服务端文件请求与普通 RPC 共用 `ServerLimits.requestTimeout`（默认 10 秒），大文件或慢链路需要同时调大服务端 `requestTimeout` 与客户端 `ClientConfig.timeout`；长传输占用全局准入名额。Range 仅支持单区间，未实现 `If-Match` 和多区间。文件传输没有病毒扫描、内容嗅探、静态加密或按文件配额；默认拒绝策略不读取文件；显式公开策略不校验文件归属。范围/续传测试覆盖 JVM 回环与 macOS ARM64 编译，其他原生目标和浏览器运行行为未在本次验证。

### HTTP 协议扩展：CBOR、gzip、批量与 SSE

`kotandem-rpc` 的 `protocol` 包已经接入服务端与客户端：`CborJson`（JSON 元素与 RFC 8949 CBOR 互转，默认深度 64、最多 100000 个元素，拒绝尾随字节与重复键）、`HttpContentFormat`／`HttpContentCoding`／`HttpContentNegotiation`、`SseCodec`／`SseParser` 与 `RpcBatchProtocol` 模型。

- **正文格式与压缩**：RPC 默认仍为 JSON。单次 RPC、HTTP 路由和批量端点接受 `application/cbor` 请求，并按 `Accept` 的 q 值协商响应；只有 CBOR 权重严格高于 JSON 时才使用 CBOR，平手或缺失保持 JSON。`ClientConfig.contentFormat(HttpContentFormat.CBOR)` 让客户端同时发送请求和请求 CBOR 响应。服务端 `kotandem(compression = HttpCompression(enabled = true, minimumResponseBytes = 1024, maximumResponseBytes = 2 MiB))` 开启 gzip：总是写 `Vary: Accept`（开启压缩时也写 `Vary: Accept-Encoding`），只对状态 200、正文落在阈值窗口、客户端明确接受且平台提供 gzip 的响应压缩；错误、健康、指标、SSE 和文件流响应不压缩。客户端默认 `acceptGzip = true`（只在平台支持时声明），请求体压缩必须显式 `compression { requestGzipThreshold = … }`；未知 `Content-Encoding` 在服务端为 415，在客户端为 `ClientFailure(UNSUPPORTED_ENCODING)`。服务端请求读取同时限制压缩后字节和解压后大小（超过 `maxRequestBytes` 为 413）；客户端也以 `maxResponseBytes` 限制网络字节与解压后正文。**gzip 仅 JVM 平台实现**，Native 与 JS 的 `gzipAvailable = false`，不会压缩或声明接受 gzip；CBOR 是纯 Kotlin。
- **批量调用**：始终注册 `POST /rpc/batch`。请求是以 `RpcBatchItem`（`procedure`、`body`、可选 `id` 与 `idempotencyKey`）组成的 JSON 数组，按数组顺序串行执行；响应 `RpcBatchResponse(results)` 中每个结果有 `id`、`status`、`body` 或 `error` 以及 `replayed`。批次共享期限、租户、traceId 和按需认证一次后缓存的凭证；每一项仍独立经过路由、方法授权、限流、幂等和拦截器，单项失败不影响其他项并保留位置。格式错误的项得到该项的 `invalid_request`，顶层非数组／非法 JSON 为 400，超过数组上限为 413，整个请求体仍受 `maxRequestBytes` 限制。`ServerLimits.maxBatchItems` 默认 32；客户端 `callBatch(items)` 返回原始结果，`callBatch(method, requests, idempotencyKeys = …)` 返回 `List<BatchCallResult<O>>`，`ClientConfig.batch(maxItems)` 允许 1 至 10000 项（默认 32，超限为 `ClientFailure(BATCH_TOO_LARGE)`）。类型化批量不会自动生成幂等键，`@Idempotent` 项必须显式提供键。批量请求不自动重试。已发布的单次 RPC 路径与默认 JSON 行为不变。
- **SSE 订阅**：有 `Flow` 订阅注册时额外提供 `GET /events/{procedure}`（与 WebSocket 相同身份、订阅额度和清理统计）。它要求 Bearer、唯一的 `input` JSON 查询参数和可选的 `after` 或 `Last-Event-ID`（非负 Long 游标；两者同时出现时取 `Last-Event-ID`，非数字或负数返回 400），拒绝未知查询参数。首次写出 `retry: 1000`，交付用 `event: delivery`、`id` 为 revision、`data` 为原有 `Delivery` JSON，空闲约每 3 秒发送 `event: heartbeat`；写出响应后的错误转为 `event: error` 并结束流，建立流之前的认证／校验错误仍是普通 HTTP 错误体。每次发送前重新认证主体、复核方法权限并再次执行带资源授权的订阅读取。客户端 `observeEvents(method, request, options)` 返回冷流，`SseOptions` 默认 `readTimeout = 15s`、`maxReconnects = 3`、`initialReconnectDelay = 1s`，断线用 `Last-Event-ID` 续传并遵循服务端 `retry`，一次 `unauthenticated` 最多刷新会话一次；外层 `RequestContext` 有期限时作为总预算。SSE 不使用 WebSocket 的多路复用和显式确认；它只支持 GET 订阅，当前没有服务端事件重放之外的额外补偿。

## 10. 资源、韧性与健康（第八阶段）

### 资源作用域

[Resource](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/lifecycle/Resource.kt) 统一挂起生命周期：`start()`（默认无操作）和幂等 `close()`。`resource { … }`、`AutoCloseable.asResource()` 和 `Plugin.asResource()` 提供适配。[ResourceRegistry](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/lifecycle/ResourceRegistry.kt) 复用 `Modules` 的依赖检查、启动拓扑和释放顺序；`register(key, vararg requires, replace, closeTimeout)`、`registerCloseable` 登记资源，默认单次关闭超时为 10 秒（`DEFAULT_RESOURCE_CLOSE_TIMEOUT`）。某个资源关闭超时抛 `ResourceCloseTimeoutException` 并作为 suppressed 保留，其余资源继续逆序关闭。`resources { … }` 与 `withResources(closeTimeout, configure, run)` 一次完成声明和运行，`order()` 只校验依赖图、不调用工厂。

`KoTandemApplication.server { host = "0.0.0.0"; port = 8080; … }` 可在启动前覆盖监听与额度设置，值仍由 `ServerSettings` 做与配置文件相同的校验，且只能调用一次。
[KoTandemApplication.resources](../../kotandem-server/src/commonMain/kotlin/io/kotandem/server/application/KoTandemApplication.kt) 可在模块工厂已经可用、入口运行前追加资源声明；资源工厂可以读取模块服务，但不参与 `--check-config` 的离线预检。样例入口将 PostgreSQL 更新监听器的 scope 登记在该入口。仍然是模块工厂负责主要服务，资源作用域负责需要显式启动／关闭的对象。

### 韧性策略

- [CircuitBreaker](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/resilience/CircuitBreaker.kt)：实例内 `CLOSED`／`OPEN`／`HALF_OPEN` 状态，默认连续 5 次失败后打开、30 秒后允许 1 个半开试验；`execute(classify, block)` 按 `SUCCESS`／`FAILURE`／`IGNORE` 计数，协程取消按 `IGNORE`。`CircuitBreakerRegistry` 按键隔离，`CircuitOpenException` 带估算的 `retryAfter`，`CircuitStateObserver` 在锁外收到状态变化。
- [Bulkhead](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/resilience/Bulkhead.kt)：`maxConcurrent` 个许可，默认不排队（`maxWaiting=0`），可设置等待队列上限和 `waitTimeout`；排队已满或等待超时抛 `BulkheadRejectedException`，正常返回、异常和取消都归还许可。`BulkheadRegistry` 按键隔离。
- 客户端可通过 `CircuitBreakerClientPlugin(breaker)` 和 `BulkheadClientPlugin(bulkhead)` 把上述组件套在每次网络尝试上（`ClientPlugin`）；熔断默认把 5xx 计为失败、4xx 忽略、2xx 成功，拒绝仍以 `CircuitOpenException`／`BulkheadRejectedException` 传播而不是改写为 RpcFailure。重试开启时每次尝试都会再次经过插件。
- [RetryBudget](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/resilience/RetryBudget.kt)：令牌桶限制重试放大，默认 `maxTokens=100`、`tokenRatio=0.1`、不自动补充；每次原始请求调用 `recordRequest()`，每次重试前调用 `tryAcquireRetry()`。
- [RateLimiter](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/resilience/RateLimiter.kt)：`tryAcquire(key)`／`acquire(key, timeout)` 端口，内置进程内固定窗口 `FixedWindowRateLimiter(limit, window)` 和令牌桶 `TokenBucketRateLimiter(capacity, refillPerSecond)`。额度只在本实例内生效，调用方负责构造有界 key。
- `withFallback` 与 `CircuitBreaker.executeOrFallback` 提供降级：真正的协程取消直接传播；降级发生在熔断器之外，降级结果不反馈为成功；降级自身异常成为主异常。

这些策略不自动修改服务端的 HTTP 重试、准入或 `bindings` 限流；应用应在调用边界显式组合。限流不等于身份认证或资源授权。

### 健康探针与端点

[HealthRegistry](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/health/HealthRegistry.kt) 聚合 `HealthStatus`（`UP`／`DOWN`／`DEGRADED`／`UNKNOWN`）与三种视图 `HealthProbe`（`LIVENESS`／`READINESS`／`STARTUP`）。[HealthCheck](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/health/Health.kt) 默认 `required=true`、只参与 `READINESS`；`healthCheck(...)` 创建检查。注册同名默认拒绝，`replace=true` 才覆盖并保留注册位置。每次调用从快照并行评估匹配的检查，默认超时 5 秒（检查可单独覆盖）；超时和异常都合成为 `DOWN`，报告 `HealthFailure.TIMEOUT`／`ERROR`，不带异常对象或原文。聚合优先级为：任一强依赖 `DOWN` → `DOWN`；否则任一可选依赖 `DOWN` 或任意 `DEGRADED` → `DEGRADED`；否则任一 `UNKNOWN` → `UNKNOWN`；否则 `UP`（空注册表为 `UP`）。`details()` 评估全部检查。

[HealthEndpoints.kt](../../kotandem-server/src/commonMain/kotlin/io/kotandem/server/transport/HealthEndpoints.kt) 将这些结果挂到 HTTP：

| 端点 | 身份 | 语义 |
|---|---|---|
| `GET /health` | 无 | 原有固定响应 `{"status":"ok"}`，不调用注册表 |
| `GET /ready`、`GET /health/ready` | 无 | 已接受流量且 readiness 为 `UP` → 200 `ready`；`DEGRADED` → 200 `degraded`；`UNKNOWN`／`DOWN`／未接受流量 → 503 `unavailable` |
| `GET /health/live` | 无 | 只评估 `LIVENESS`；`DOWN`／未接受流量 → 503，`DEGRADED`／`UNKNOWN` 仍为 200 |
| `GET /health/startup` | 无 | 评估 `STARTUP`；`UP` → 200 `started`，`DEGRADED` → 200，`UNKNOWN`／`DOWN`／未接受流量 → 503 |
| `GET /health/details` | Bearer，`healthDetailsAllowed` 默认允许任意已验证身份 | 返回全部检查的名称、状态、是否必需、探针、公开说明和依赖摘要；授权通过后即使聚合为 `DOWN` 也返回 200 |

所有健康响应带 `Cache-Control: no-store`；`/health/details` 还要经过 Bearer 认证和 `healthDetailsAllowed`。样例后端在配置 PostgreSQL 时注册名为 `postgres` 的 `READINESS` + `STARTUP` 检查，在事务中执行 `SELECT 1`；因此样例的 `/ready`、`/health/ready`、`/health/startup` 会访问数据库，而 `/health/live` 不会。样例**没有** Redis 健康检查。内存模式没有注册检查，就绪响应仍为 `ready`。

## 11. 类型化查询、映射与多数据源（第九阶段）

### 类型化查询、批读与 upsert

- [TypedQuery DSL](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/repository/TypedQuery.kt)：在既有 `ResultQuery` 上以 `repository.query { where { Column eq value; … }; orderBy(…); limit(…); offset(…) }.list()`／`.page()` 累积筛选、排序和分页；`session.query(table) { … }` 直接绑定表映射。支持 `eq`、`ne`、`gt`、`ge`、`gte`、`lt`、`le`、`lte`、`like`、`isNull`、`isNotNull`、`inList` 和 `and`／`or` 子组，复用既有显式投影、参数绑定、分页上限和逻辑删除条件。构建器绑定创建时的会话且可变，不能跨请求共享。
- [DataLoader](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/repository/DataLoader.kt)：用调用方的请求协程作用域合并同一事件循环窗口内的按键读取，默认 `maxBatchSize=100`、`cache=true`；`load`／`loadMany` 对相同键去重，loader 必须返回请求键到值的 `Map`，缺失键只让对应调用以 `DataLoaderException` 失败，返回未请求的键使整批失败。失败不缓存，作用域结束会取消等待。它自己的调度协程不能加入只按调用协程 Job 识别的事务，因此 loader 应开启独立事务；不要把 DataLoader 放进已经占用连接的外层事务里等待另一个连接。
- [`SqlRepository.upsertAll`](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/repository/SqlRepository.kt)：单条 `INSERT … ON CONFLICT DO UPDATE` 至多 1000 行，`conflictOn` 必须是非空且不重复的列，并由数据库唯一约束／索引支撑；`update` 白名单必须非空、属于可写列且每行都赋值，参数总数不超过 65535。启用 `@Version` 的表拒绝 upsert；`@SoftDelete` 表只更新未删除的冲突行，不复活已删除主键。托管字段由仓储维护，空列表返回 0。

流式查询、PostgreSQL COPY、游标、版本与托管字段仍按第 3 节及根 README 的说明；分页查询、多表与字段投影继续复用同一 `SqlRepository`。

### 多数据源、结构差异与诊断

- [DataSourceRouting](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/transaction/DataSourceRouting.kt) 的 `DataSourceRegistry` 在启动时校验名称并持有主库和可选只读副本；普通事务／`withSession` 只走主库，显式 `read { … }`／`forRead()` 才轮转副本。连接池在事务业务块内安装连接池标记后，活动事务内的读取固定到当前数据库、写入口必须仍是本路由主库，跨路由调用抛出 `CrossDataSourceTransactionException`，不会隐式拆成两个事务。它不解析 SQL，不自动回退主库，也不提供跨库事务。
- [SchemaDiff](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/schema/SchemaDiff.kt) 在 common 中比较生成的 `TableSchema` 与 PostgreSQL 目录 `SchemaTableSnapshot`，报告表、列、类型、可空、主键和生成列差异。`ColumnSchema.generated` 是可选期望值；它不替代启动时的只读结构校验。
- [MigrationPreview](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/schema/MigrationPreview.kt) 用内存词法掩码分析已拆分的语句或受管 `Migration`，给出操作计数与风险标记（`NO_TRANSACTION`、`DROP_*`、`TRUNCATE`、无 WHERE 的 UPDATE／DELETE、`TYPE_CHANGE`、`DATA_LOSS_CANDIDATE`）。不保存 SQL 原文；风险是保守提示，不替代真实数据库验证。
- PostgreSQL 的 [Database.explain](../../kotandem-data-postgres/src/nativeMain/kotlin/io/kotandem/data/postgres/query/Explain.kt) 接受单条可信只读查询和绑定参数，用 `REQUIRES_NEW` 加 `SET TRANSACTION READ ONLY` 单独执行，支持 `ANALYZE`、计划大小／节点上限，返回不含 SQL、参数、关系名和错误文本的 `QueryPlan`。
- [MigrationAdapter](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/schema/MigrationAdapter.kt) 提供 `dialect`、`status`、`migrate` 统一入口，已由 PostgreSQL 与 MySQL 适配器实现。MySQL 用 `GET_LOCK` 命名锁、READ COMMITTED 和独立历史表；它的 DDL 会隐式提交，无法与历史记录共用一个可回滚事务，失败后未记录版本需要在修复后幂等重试。MySQL 目录／迁移测试需 `KOTANDEM_MYSQL_TEST` 环境才运行；SQLite 也有 `SqliteMigrationAdapter`、空库迁移、历史冲突和目录校验，迁移在可回滚的 `BEGIN IMMEDIATE` 事务内执行。详见[数据库方言与适配器](database-adapters.md)。

### DTO 映射生成

[mapping 注解](../../kotandem-contract/src/commonMain/kotlin/io/kotandem/contract/mapping/Mapper.kt) 为 `SOURCE` retention：`@Mapper` 标记非泛型、无继承的顶层接口，`@Mapping(source, target)` 和 `@Ignore(target)` 标记映射方法；映射方法必须是非挂起、无方法体、只有一个具名源参数并声明返回类型的普通函数。生成器按同名复制字段，支持可空、`List`／`Set`／`Map` 和嵌套类型（优先调用同一接口里声明的子映射方法，否则生成私有辅助函数），仅在源缺少字段时采用目标默认值，`@Ignore` 不复制同名字段。它拒绝未知字段、冲突、重复、重载和不支持的类型。

Gradle 插件用 `kotandem { mappers(project(":server"), "demo.mapping", "src/commonMain/kotlin") }`（或多源根重载）登记；任务名为 `generate<模块>SuffixMappers`，输出到目标模块的 `build/generated/kotandem/mappers` 并接入 `commonMain`，生成 `<接口名>Impl`，与接口同包、同可见性（`internal` 接口生成 `internal` 类）。样例根构建当前没有登记 `mappers`；功能由 codegen／插件的生成器测试覆盖，不能视为样例已采用。

## 12. 声明式运行期（第十阶段）

声明式注解、固定调用顺序、键模板、`afterCommit = true` 失效、限流维度、审计失败语义和构造示例以[声明式业务开发](declarative.md)为准。要点：

- `@Cacheable`／`@CacheEvict`／`@RateLimit`／`@Audit` 与 `@RequireRole`／`@RequirePermission`、`@Transactional` 可组合；生成器生成 `Declarative<接口名>` 包装类，事务不再重复套 `@Transactional` 包装。固定顺序为授权 → 限流 → 缓存 → 事务 → 业务 → 缓存失效 → 审计；`@CacheEvict(afterCommit = true)` 通过 `SqlSession.afterCommit` 在提交后执行，回滚丢弃，且加载器内的失效会让这次缓存加载不再回填。
- 运行期由应用显式构造 [DeclarativeRuntime](../../kotandem-declarative/src/commonMain/kotlin/io/kotandem/declarative/runtime/DeclarativeRuntime.kt)：`DeclarativeCache`（可接 `CacheStore`、观察器和失效发布器）、`RateLimitBackend`（默认 `InMemoryRateLimitBackend`，仅进程内固定窗口）、`AuditLog` 与 `Database`。缺依赖在对应调用处失败；`TenantScopedCache` 可用于租户键隔离，但不代替数据授权。
- 限流 scope 只有 `USER`／`PROCEDURE`／`CUSTOM`，没有内建 `IP`／`DEVICE`／`TENANT`；`CUSTOM` 的 key 模板只接受允许字符和参数占位符。缓存与 `USER` 限流缺少已验证主体时拒绝为 `UNAUTHENTICATED`。缓存返回类型需能显式解析，可空结果使用同一 TTL，每个结果类型由构造器注入 `CacheCodec<T>`（如 `JsonCacheCodec`）。
- **`@Scheduled` 已落地**：[Scheduled](../../kotandem-contract/src/commonMain/kotlin/io/kotandem/contract/declarative/Declarative.kt) 只允许登记包内顶层非泛型服务接口或类的无参数 `suspend`、返回 `Unit` 的方法。属性包括 `cron`、`utcOffsetMinutes`、`jobId`、`maxConcurrency`、`maxRetries`、`timeoutMillis`、`retryDelayMillis`、`retryBackoffFactor`、`maxRetryDelayMillis`、`jitterMillis`，默认任务 ID 为“服务全限定名.方法名”，`jobId` 非空时整体覆盖；Cron 在生成期校验语法与字段范围，构造 `JobTrigger.Cron` 时再由调度器校验日历可行性。`declaratives(...)` 同时生成 `GeneratedSchedules.kt` 中的 `ScheduledRegistrations`，为每个服务提供 `register<Service>(scheduler, service): List<JobHandle>`：按声明顺序调用 `JobScheduler.schedule(ScheduledJob(JobTrigger.Cron(...), JobPolicy(...)))`，异常和取消不由生成代码吞掉；任一注册失败会取消本次已注册的句柄再抛出。它需要应用显式传入 `JobScheduler` 和业务实例；若方法同时带授权、缓存或审计注解，还需传入对应的 `Declarative<服务名>` 包装实例。用户服务样例已有 `ProfileMaintenance` 和调度测试覆盖生成注册器；调度器本身仍是单进程内存调度，没有恢复循环。

## 13. 客户端离线能力（第十二阶段）

[kotandem-offline](../../kotandem-offline/README.md) 是以 `commonMain` 为主、平台文件访问分开实现的 KMP 客户端模块，依赖 `kotandem-sync` 的 `Change<T>`、协程、JSON 树和 Okio；不引入 serialization 编译器插件。入口需由应用按账户隔离命名空间并在登录／登出／切换账户时清理。完整 API 与限制见[模块说明](../../kotandem-offline/README.md)。

- 存储：`LocalStore` 端口有 `InMemoryLocalStore` 和 `JsonFileLocalStore(path)`；后者把全部命名空间写成一个版本化 JSON 文件，先写 `.tmp` 再原子移动，损坏会报错，明文且只支持单实例互斥，没有跨进程文件锁。`SecureCredentialStore` 在 macOS ARM64 提供 `MacKeychainCredentialStore`，供[账号客户端](../guide/reference.md#macos-钥匙串与离线登录)保存短期访问凭证。`InMemorySecureCredentialStore` 仅供测试。iOS、Linux 和 Android 也提供平台凭证适配器。Android 使用 Room，桌面可选 SQLite。共享事务存储时每条变更的缓存和游标一起提交，详见[离线业务与运维](offline-operations.md)。
- 读取：`OfflineRepository<T>` 以 `OfflineCodec<T>` 编码（`StringOfflineCodec`、`JsonOfflineCodec`），`FetchPolicy` 五种策略（`NETWORK_ONLY`、`CACHE_ONLY`、`CACHE_FIRST`、`NETWORK_FIRST`、`CACHE_AND_NETWORK`）区分 `observe` 与 `read` 的回退、去重和异常语义；有 TTL、版本、缓存损坏处理、`writeThrough` 和 `optimisticUpdate`（提交／回滚，且回滚只恢复仍等于预期值的条目）。
- 写队列：`OfflineWriteQueue` 持久化 `OfflineMutation`，`enqueue` 保留调用方原始 `idempotencyKey` 并对同账户／操作／键去重；`flush` 串行提交 `PENDING`／`RETRY`，先保存 `attempts+1`，结果区分 Applied／Conflict／Retryable／Rejected。取消和异常保留 PENDING 并停止本轮，必须用原键重试；`CONFLICT` 不自动重试，需显式 `KEEP_SERVER`／`DISCARD`／`REAPPLY`。队列是至少一次提交，不启动后台调度。
- 游标：`OfflineCursorStore` 按账户和订阅保存游标；`OfflineSync.applyChanges` 把快照视为授权重置，非快照要求连续 revision（否则 `OfflineSyncGapException`，不推进游标），缓存版本较新时保留较新值。整批不是事务，跨实例同时消费需要上层分区或租约。

[桌面资料示例](../guide/reference.md#离线资料与写队列)显式启用文件持久化。连续改名使用 `flushInOrder`，任何未成功项都会阻止后续项越过它。单订阅 `KoTandemClient.observeChanges` 接受起始游标，保留 `Change` 元数据。客户端保存资料和游标后再返回上游确认。普通 `observe` 仍只返回值。

已验证 macOS ARM64、JVM、临时 PostgreSQL 和 Android API 35 模拟器。Chrome Headless 159 已运行[离线模块和资料客户端测试](offline-operations.md#浏览器离线测试)。Linux ARM64 和 QEMU 用户模式下的 x64 已在隔离的 D-Bus 会话中验证 [Secret Service 跨进程存取与离线登录](offline-operations.md#平台凭证存储验收)。iOS 27.2 模拟器已验证钥匙串读写和隔离。GitHub Linux x64 运行器已通过凭证联调。浏览器可用 `BrowserLocalStore` 恢复缓存、队列和游标。移动真机仍需验证。多设备冲突由用户确认。宿主负责后台调度，Android 示例提供[WorkManager 后台提交、会话轮换与启动恢复](offline-operations.md#android-后台提交)。

## 14. 可观测性、配置重载与调度（第十三阶段）

### OTLP、指标 HTTP 与 traceparent

- [OtlpJsonExporter](../../kotandem-monitoring/src/commonMain/kotlin/io/kotandem/monitoring/export/OtlpJsonExporter.kt) 把 `TraceSnapshot` 编码为 OTLP `ExportTraceServiceRequest` JSON，`Monitoring.exportOtlpJson()` 是便捷入口。只导出合法 W3C traceId／spanId、时间顺序合法的 span；属性固定为白名单，不含载荷、身份或异常文本。`TraceSnapshot.sequence` 在追加 span 时递增，供增量导出判断新增范围。`OtlpJsonTransport` 是发送端口；[kotandem-monitoring-otlp](../../kotandem-monitoring-otlp) 提供 `OtlpHttpJsonTransport`（Ktor HTTP POST 到 `/v1/traces`、JSON Content-Type、可选请求头与超时）、一次性的 `exportTraceSnapshot` 助手、兼容的 `startOtlpExport` 周期协程，以及生产用 [OtlpBatchExporter](../../kotandem-monitoring-otlp/src/commonMain/kotlin/io/kotandem/monitoring/otlp/transport/OtlpBatchExport.kt)。
- `OtlpBatchExporter` 实现 `Resource`，按快照序号只发送每个周期的增量 span；有界队列容量、间隔、每批最多尝试次数、退避上限和关闭排空时限由 `OtlpExportPolicy` 控制。发送失败只累计 `OtlpExportStats`（失败批次、重试、因队列满或环形淘汰而丢失的 span），不抛出到主服务；`close()` 停止抽样、关闭队列并在时限内等待已接收批次，超时则取消发送。队列满和采集器不可用都可能丢失尚未发送的追踪，不影响业务请求；gRPC protobuf 不能复用这份 JSON。
- 样例后端可通过 `monitoring.otlp.*` 配置（`OTLP_ENDPOINT`、`OTLP_INTERVAL_MS`、`OTLP_QUEUE_CAPACITY`、`OTLP_MAX_ATTEMPTS`、`OTLP_RETRY_BACKOFF_MS`、`OTLP_MAX_RETRY_BACKOFF_MS`、`OTLP_SHUTDOWN_TIMEOUT_MS`）启用它；`OTLP_ENDPOINT` 未设置时不创建网络客户端。入口资源负责启动导出器、停止后关闭 HTTP 客户端，`--check-config` 只输出是否启用，不输出端点。真实 OTLP Collector 的协议兼容和持续运行仍需目标环境验收。
- [MetricsHttp](../../kotandem-monitoring/src/commonMain/kotlin/io/kotandem/monitoring/metrics/MetricsHttp.kt) 的 `MetricsHttp.prometheus(monitor, method, accept, ready)` 返回与 Ktor 无关的 `MetricsHttpResponse`：GET 200、HEAD 同头空正文、其他方法 405 加 `Allow: GET, HEAD`、不接受的 `Accept` 406、`ready=false` 503。它不鉴权，调用方负责挂在受保护入口前。
- 服务端在传入 `prometheus = { monitor.exportPrometheus() }` 时注册受保护 `GET/HEAD /metrics`：先 Bearer 认证，再由 `metricsAllowed`（默认要求 `admin` 角色）授权；GET 返回文本，HEAD 返回空正文但保留头和状态，其它方法 405，导出异常只给固定内部错误码。服务端端点不做 `Accept` 内容协商（不会返回 406）。样例入口已设置 `prometheus`；默认 `admin` 授权意味着普通账号用户不能读取指标。
- 服务端解析合法入站 `traceparent` 并通过 `onTrace(RpcTrace)` 提供本地 `spanId`、入站 `parentSpanId`、采样位和状态；`Monitoring.record(event, spanContext)` 可按相同 traceId 采纳该上下文。**样例入口没有设置 `onTrace`**，因此样例自动生成的 `TraceSpan` 仍按事件 traceId 新建 spanId 且不带父 span；本模块也没有自动 HTTP 发送器。`Traceparent`／`SpanContext` 的解析、生成和传播 helper 有测试，但这不等于端到端追踪链路已接入。

### 配置重载

[ReloadableConfiguration](../../kotandem-config/src/commonMain/kotlin/io/kotandem/config/source/ReloadableConfiguration.kt) 提供 `load(...)`、不可变 `snapshot`（`revision` 从 1 开始）、`changes` 热流、`tryReload(apply)`（返回 `Updated`／`Unchanged`／`Failed`）与 `reload()`。它复用文件分层、环境覆盖、字段白名单、占位符解析和 `validate` 预检；同一有效配置不递增版本，失败保留旧快照且只返回安全字段编码。

`tryReload(apply)` 在候选配置通过校验后、提交新快照前调用应用回调：回调抛 `InvalidSetting` 返回该安全字段名，抛其他异常返回 `CONFIG_APPLY`，取消原样传播；这些失败都不递增 revision、不发送通知并保留旧快照。回调负责动态配置的应用或新资源构建及其失败的清理，提交前不得再次调用重载；成功通过后才替换快照并通知订阅者。

正式 `kotandemApplication` 已通过 `ReloadableConfiguration` 加载 `--config`、环境覆盖和白名单字段，`KoTandemApplication` 暴露 `configuration`（始终读当前快照）、`configurationRevision`、`configurationChanges`、`tryReloadConfiguration(apply)` 与 `watchConfiguration(intervalMillis, apply)`。后者在应用资源启动后按间隔串行重载，关闭资源前取消并等待轮询退出。`--check-config` 不启动后台协程。失败保留原快照并继续轮询，连续相同的失败只输出一次 `config.reload.failed`，包含版本与白名单字段编码。`ReloadableConfiguration.startPolling(...)` 可独立在自定义入口复用。当前是文件轮询而非文件系统事件监视，没有 SIGHUP；监听端口、连接池、线程池等入口资源不会因快照更新自动重建，修改这些配置仍需应用回调或重启。

示例后端启动时配置 `monitoring.otlp.reloadIntervalMillis`（默认 0，正值单位为毫秒，最大 3600000）即可启用 OTLP 端点热更新。端点轮询只接受 `monitoring.otlp.endpoint` 变更。持久化后端可独立启用[连接池参数重载](offline-operations.md#7-连接池重载)。环境、轮询间隔、端口、数据库连接身份和认证方式的变化需要重启。候选端点经校验后，入口等待当前发送结束，创建并替换 HTTP 客户端，再关闭旧客户端。批队列与采样序号沿用原实例，后续发送及重试使用新端点。创建失败保留旧客户端。端点可达性由实际发送判断，发送失败沿用原重试策略，不触发配置回滚。原生 smoke 使用两个本地 HTTP 接收端验证切换与静态字段拒绝，真实 Collector 回环测试已在 macOS ARM64 通过。

### Cron、JobLock 与 JobStore

- [CronExpression](../../kotandem-scheduler/src/commonMain/kotlin/io/kotandem/scheduler/trigger/CronExpression.kt) 支持 5 段（秒固定为 0）或 6 段表达式、`*`／列表／范围／步长、英文月份和星期名、星期 `0` 与 `7` 都表示周日、`?` 只能单独用于日或周字段；日与周都受限时按 OR。时间按固定 UTC 偏移（±18 小时）解释，**不建模夏令时或 IANA 时区**；`nextAfter` 返回严格晚于入参的最早时刻，最多向后搜索 400 年。`JobTrigger.Cron(expression, utcOffsetMinutes)` 在构造时校验。
- `JobScheduler(jobLock = …, jobLockLeaseMillis = 60_000)` 可选接入 [JobLock](../../kotandem-scheduler/src/commonMain/kotlin/io/kotandem/scheduler/job/JobLock.kt)：每次触发在 Job 级并发限制之后以 Job ID 获取租约，获取不到则报告 `SKIPPED`；一次触发的全部尝试与退避结束后释放，调度器不自动续租，租约时长应覆盖最长触发耗时。`JobLease` 带 `leaseId`／`version`／`leaseUntilMillis`，续租和释放必须核对三者及过期；[InMemoryJobLock](../../kotandem-scheduler/src/commonMain/kotlin/io/kotandem/scheduler/job/InMemoryJobLock.kt) 只在本进程有效。
- [JobStore](../../kotandem-scheduler/src/commonMain/kotlin/io/kotandem/scheduler/job/JobStore.kt) 是任务定义的保存端口（`get`／`list`／`put`／`remove`）；`InMemoryJobStore` 不持久化，`FileJobStore` 用 Okio 将可序列化的 `JobDefinition` 原子写入本地 JSON 文件。`JobScheduler.restore(store, resolve)` 可读取定义、绑定 `Job` 并重新调度；跨进程共享同一文件仍无文件锁，错过时刻补偿、重启策略和集群选主仍需应用或外部适配器实现。

### 文件审计存储

`kotandem-audit` 提供 `io.kotandem.audit.file.FileAuditSink`，实现 core 的 `AuditSink`，把已经由 `AuditLog` 白名单构造的 `AuditEvent` 追加到本地 JSON Lines 文件：

```kotlin
val audit = AuditLog(FileAuditSink("/var/lib/kotandem/audit.jsonl".toPath()))
audit.record("order.approve", AuditResult.SUCCESS, "order", orderId)
```

- 每行字段为 `action`、`result` 及非空的 `actor`、`targetType`、`targetId`、`requestId`、`traceId`；不写请求体、凭据或异常。
- 同一实例的写入由互斥锁串行化，逐行追加后 flush。设置 `maxFileBytes` 后达到阈值会原子移动旧文件到 `.1`（只保留一份备份）；不提供清理、压缩或多份轮转。
- 审计文件可能包含主体和资源标识，访问权限和保留期限由应用负责。

### 租户上下文与请求头

[TenantContext](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/context/TenantContext.kt) 使用已校验的 `TenantId`（1 至 64 位 ASCII 字母、数字、`.`、`_`、`-`，首字符须为字母或数字，区分大小写）。`withTenant(id) { … }` 安装租户，`currentTenant()` 无租户时失败，`currentTenantOrNull()`／`tenantContextOrNull()` 可探测。`RequestContext.tenantId` 与 `TenantContext` 通过 `withRequestContext`／`withTenant` 保持一致，手工拼装冲突元素会失败；子协程继承。

HTTP 服务端从 `X-Tenant-Id` 读取并校验（缺失保持旧的无租户行为，重复或非法返回 `invalid_request` 且不回显值）；客户端从当前租户上下文在 RPC、HTTP、WebSocket 订阅和文件请求上发送该头，`ClientPlugin` 不能覆盖保留头。`kotandem(tenantAccess = { actor, tenant -> ... })` 可以在认证后校验主体是否属于入站租户，默认允许所有主体；单次 RPC、批量调用、旧 WebSocket 订阅、multiplex 订阅、SSE 的 `GET /events/{procedure}` 和文件路由均已接入该钩子。SSE 现在也安装 RequestContext/TenantContext，订阅处理器可以读取请求标识、主体和租户。租户标识**不是数据授权**：SQL、JOIN 条件与唯一约束仍须显式绑定 `tenant_id`，缓存可用 `Cache.tenantScoped(tenantId)`／`tenantKey` 隔离；样例业务尚未按租户过滤，不能把发送头当作多租户隔离的证明。

### 持久化任务队列、数据库锁、S3 存储与静态托管扩展

- **持久化任务队列与分布式锁**：`kotandem-data` 新增跨方言（PostgreSQL / SQLite / MySQL）通用 [SqlOutboxStore](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/outbox/SqlOutboxStore.kt) 与基于发件箱租约围栏的 [OutboxJobQueue](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/outbox/OutboxJobQueue.kt)（支持事务原子入队、延迟任务、并发消费、心跳续期、指数退避与死信重投）；`kotandem-declarative` 提供跨实例数据库锁 [SqlJobLock](../../kotandem-declarative/src/commonMain/kotlin/io/kotandem/declarative/runtime/SqlJobLock.kt) 实现 `JobLock` 端口。
- **纯原生 S3 / R2 / MinIO 对象存储**：`kotandem-file` 提供纯 Kotlin（无 JVM SDK）的 [AwsSigV4](../../kotandem-file/src/commonMain/kotlin/io/kotandem/file/transfer/AwsSigV4.kt) 签名与预签名 URL 签发器，以及实现 `FileStorage` 端口的 [S3FileStorage](../../kotandem-file/src/commonMain/kotlin/io/kotandem/file/store/S3FileStorage.kt)（单 PUT、Multipart 自动分片与失败中止、Range 局部读取与 FNV-1a 校验）；`kotandem-client` 提供全平台 [KtorS3HttpTransport](../../kotandem-client/src/commonMain/kotlin/io/kotandem/client/transport/KtorS3HttpTransport.kt)。
- **Local-First 状态机、三路自动合并与 `@SyncedQuery`**：`kotandem-offline` 新增 [SyncHealthMonitor](../../kotandem-offline/src/commonMain/kotlin/io/kotandem/offline/sync/SyncHealth.kt) 统一状态流与 [AutoConflictResolver](../../kotandem-offline/src/commonMain/kotlin/io/kotandem/offline/sync/ConflictResolution.kt) 冲突自动三路合并闭环；`kotandem-contract` / `kotandem-codegen` 支持在流式订阅方法上声明 `@SyncedQuery` 自动生成 `Synced<Name>` 客户端离线观察助手。
- **单二进制静态资源托管与 `/_dev` 诊断台**：`kotandem-server` 新增 [StaticFiles](../../kotandem-server/src/commonMain/kotlin/io/kotandem/server/transport/StaticFiles.kt) 与 [StaticFilesPlugin](../../kotandem-server/src/commonMain/kotlin/io/kotandem/server/plugin/StaticFilesPlugin.kt)（防路径穿越/符号链接逃逸、ETag 304、SPA 回退、保留路由隔离）；[DevStudioPlugin](../../kotandem-server/src/commonMain/kotlin/io/kotandem/server/plugin/DevStudioPlugin.kt) 除 `/_dev/snapshot` 外默认挂载零外部依赖的 `/_dev` HTML 诊断台，且继续在 `production` 环境预检硬拒绝。

## 15. 工程工具与发布（第十三阶段）

- CLI 实际命令为 `init`、`generate feature|repository`、`migration create|status|preview`、`inspect`、`openapi`、`sdk`、`doctor`、`dev` 和 `--help`；只读诊断命令的选项与退出码见根 README。`inspect`、`openapi`、`sdk` 读取 v1 源码契约清单，不启动 Gradle 或服务；`openapi` 可 `--check` 比对，`sdk` 生成 TypeScript 的 fetch 传输与 Swift 的 URLSession 传输（支持单次 RPC/HTTP、SSE、token 和标准响应信封；不含自动刷新、重试或 WebSocket），覆盖已有不同文件需 `--force`。Swift 产物在本机 Swift 6.3.3 通过类型检查及 URLSession 回环验证。
- 根构建的所有 `kotandem-*` 框架模块启用 `maven-publish`，`kotandem-bom` 是 `java-platform` 约束 BOM；坐标、`-PkoVersion`／`-PkoPublishUrl`、发布命令、`-PkoTarget` 对 BOM 的影响和未发布范围见 [Maven 构件与 BOM](../release/README.md)。当前没有签名插件、`.asc`、javadoc／Dokka 构件或中央仓库发布配置，CLI、Gradle 插件、样例和独立示例不发布。
- `./build.sh ci` 顺序执行规范检查、规则回归、JVM 与宿主 Native 测试、内存 smoke、故障注入、0.002 小时 memory soak、PostgreSQL、同步、Redis、脚手架、CLI 构建与黑盒测试，再打包并验证调试发布包；[工具脚本](../../tools) 只使用临时数据库、独立 Redis 和私有临时目录。`tools/test_cli.py`（`--no-build`／`--gradle`）、`test_soak.py`（延迟分位数、错误率、错误样本、RSS／文件描述符／连接数分采样，订阅与积压为 null，`--hours 24` 才是 24 小时门槛）、`test_faults.py` 等可单独运行。**本仓库没有已完成的 24 小时长稳运行记录**；短时 soak、交叉编译或 CI 通过都不能替代它。iOS／JS 的运行行为、Linux 目标的本轮逐目标复验、文件与离线的平台适配、MySQL/MariaDB 的持续 CI 环境、生产负载与目标机部署演练仍未验证。
