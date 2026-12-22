# 声明式业务开发

声明式注解供业务服务接口使用，位于 `io.kotandem.contract.declarative`（KMP `commonMain`，`SOURCE` retention）。生成器读取登记服务包内的顶层接口，生成一个无反射的 `Declarative<接口名>` 包装类，包装类与接口同包、同可见性（`public` 默认或 `internal`）。未标注方法通过接口委托原样转发。

## 注解

| 注解 | 参数 | 语义 |
|---|---|---|
| `@Cacheable` | `name`, `key`, `ttlSeconds` | 读取或加载缓存；`key` 必须引用方法的全部参数。缓存值由生成的 `CacheCodec<T>` 构造器参数编码，结果可为空（`cachedOrNull`）。 |
| `@CacheEvict` | `name`, `key`, `afterCommit = true` | 业务成功后失效缓存键；`afterCommit = true` 时通过当前事务的 `SqlSession.afterCommit` 在提交后失效，回滚或提交失败不执行。 |
| `@RateLimit` | `requests`, `periodSeconds`, `scope = USER`, `key = ""` | 固定窗口限流。`USER` 按已验证主体，`PROCEDURE` 按方法全局，`CUSTOM` 由非空 `key` 模板展开自定义维度。 |
| `@Audit` | `action`, `resource` | 方法成功或业务异常时记录审计；`resource` 写入 `targetType`，不写参数值和响应正文。 |
| `@Scheduled` | `cron`, `utcOffsetMinutes = 0`, `jobId = ""`, `maxConcurrency = 1`, `maxRetries = 0`, `timeoutMillis = 0`, `retryDelayMillis = 0`, `retryBackoffFactor = 2.0`, `maxRetryDelayMillis = 0`, `jitterMillis = 0` | 为无参数、返回 `Unit` 的挂起服务方法生成 Cron 定时任务注册入口。 |

可叠加 `io.kotandem.contract.authorization` 的 `@RequireRole`/`@RequirePermission`，以及 `io.kotandem.data.annotation.Transactional`（沿用 `propagation`、`isolation`、`timeoutMillis` 原选项）。所有注解必须显式导入、短名使用、不允许别名或星号导入；同一方法每种注解最多一个。

`key` 模板只支持字面量字符 `A-Z a-z 0-9 _ . : / -` 与 `{参数名}` 占位符，长度不超过 128，占位符不能重复。`@Cacheable` 必须覆盖全部参数；`@CacheEvict` 与 `@RateLimit(scope = CUSTOM)` 可只引用子集。缓存键由版本前缀、缓存 `name`、当前已验证的主体以及按长度前缀编码的模板片段组成；没有主体时缓存键与 `USER` 限流直接拒绝为 `UNAUTHENTICATED`。

`@Cacheable` 的返回类型必须能显式解析（不允许泛型服务、`Flow`、函数类型、`Unit` 等）。可空结果使用同一 `ttlSeconds` 缓存；每个不同的缓存结果类型按首次出现顺序在构造器接收一个 `CacheCodec<T>`（`_cacheCodec0`、`_cacheCodec1`…）。框架提供 `JsonCacheCodec(serializer)`，由调用方显式传入 kotlinx.serialization serializer，不在运行时反射。

## 声明式定时任务

`@Scheduled` 只允许标注在顶层普通接口或类直接声明的无参数、返回 `Unit` 的挂起方法。生成期拒绝泛型或私有服务、私有方法、带参数/非挂起/返回类型不是 `Unit` 的方法、非字面量参数、Cron 语法或字段范围错误、越界 UTC 偏移与数值、包内重复任务 ID；Cron 的真实日期可行性仍由运行期 `JobTrigger.Cron` 构造校验。默认任务 ID 为 `<服务全限定名>.<方法名>`，非空 `jobId` 整体覆盖它；ID 仍需满足 scheduler 的 1..128 字符且不含空白或控制字符约束。注解默认值与 scheduler 的 `JobPolicy` 对齐：`maxConcurrency`、`maxRetries`、`timeoutMillis`（0 映射为 `null`）、`retryDelayMillis`、`retryBackoffFactor`、`maxRetryDelayMillis`（0 映射为 `null`）与 `jitterMillis` 逐项生成 `JobPolicy`，触发器为 `JobTrigger.Cron(cron, utcOffsetMinutes)`。生成器只扫描登记包内直接声明的方法，不解析继承或类型别名。

```kotlin
@Scheduled(cron = "0 0 3 * * *")
suspend fun rebuildProfileIndex()
```

`@Scheduled` 与其它声明式注解可以登记在同一个包，由同一个 `declaratives(target, packageName)` 任务生成两个文件：原有的 `GeneratedDeclaratives.kt` 和包含 `ScheduledRegistrations` 对象的 `GeneratedSchedules.kt`。每个服务生成 `register<服务名>(scheduler, service)` 挂起函数；运行期必须显式传入 `JobScheduler` 与服务实例，不创建全局容器：

```kotlin
val handles: List<JobHandle> =
    ScheduledRegistrations.registerProfileMaintenance(scheduler, maintenance)
```

生成函数按声明顺序调用 `scheduler.schedule(ScheduledJob(...))` 并返回句柄列表；任一注册失败时取消本次已注册的句柄后重新抛出原异常，重复 ID 由 `JobScheduler.schedule` 在运行期拒绝。任务沿用 scheduler 的 Cron 日历、并发、超时、重试退避、取消与报告语义，生成代码只把服务方法包在 `Job` 中直接调用，不捕获业务异常或取消。若方法同时带授权、缓存、审计等声明，需由调用方显式传入对应的 `Declarative<服务名>` 包装实例，生成注册器不会自动包装。调度器时钟与虚拟时间由调用方注入（`JobScheduler(..., nowMillis = ...)`），示例见 [ProfileMaintenance](../../samples/user-service/src/commonMain/kotlin/io/kotandem/feature/user/service/usecase/ProfileMaintenance.kt) 与 [ScheduledProfileMaintenanceTest](../../samples/user-service/src/commonTest/kotlin/io/kotandem/feature/user/service/usecase/ScheduledProfileMaintenanceTest.kt)。

## 固定调用顺序

1. **授权**：方法含 `@RequireRole` 或 `@RequirePermission` 时核对当前 `RequestContext.principal` 的角色/权限（至少满足一个；缺少身份为 `UNAUTHENTICATED`，不满足为 `FORBIDDEN`）。失败时不进入限流、缓存或事务。
2. **限流**：键包含方法全名、`scope` 与主体或自定义维度；超限抛 `RpcFailure(RATE_LIMITED)`，并发生在缓存命中判断之前。
3. **缓存**：`@Cacheable` 生成缓存键并委托 `DeclarativeRuntime.cached`/`cachedOrNull`。命中直接返回（不重复执行业务、事务与审计）；未命中在加载器中执行 4–7 步，加载成功后再回填缓存。
4. **事务**：`@Transactional` 使用注解原选项；`@CacheEvict(afterCommit = true)` 而没有 `@Transactional` 时生成器隐式使用默认 `REQUIRED` 事务，保证提交后回调存在。未要求的缓存/审计不额外开启事务。
5. **业务**：直接调用注入的 `_service`；不经过 `Transactional<Name>` 包装。
6. **缓存失效**：`afterCommit = true` 在业务成功后调用 `SqlSession.afterCommit { evict }`，随外层事务提交一次性执行、回滚丢弃；`afterCommit = false` 在业务返回后立即失效（若存在事务则在事务内、提交前失效）。
7. **审计**：事务提交完成后记录 `SUCCESS`；业务异常（非取消）记录 `FAILURE` 后重新抛出，取消不写审计。成功路径的审计出口失败会向调用方传播；失败路径的审计出口错误作为 suppressed 附在原业务异常上，不替换原异常，也不会被记为成功。

`@Cacheable` 与 `@Audit` 组合时审计位于缓存加载器内，因此缓存命中不重复审计。`@Cacheable` 与 `@CacheEvict` 作用于同一缓存名和键时，加载器内登记的提交后失效会让这次加载不再回填：旧值被删除，下一次调用重新加载；写方法推荐只声明 `@CacheEvict`。`@CacheEvict` 使用的事务与 `@Transactional` 相同，不再在外层套 `Transactional<Name>`；同一服务包不要同时登记 `transactions` 与 `declaratives` 生成两套包装。

## 运行期构造

在模块 `commonMain` 加入 `implementation(project(":kotandem-declarative"))`（该模块 `api` 暴露 `contract`、`core`、`cache`、`data`、`scheduler` 与序列化类型）。入口显式构造 runtime，再构造生成的包装类：

```kotlin
val runtime = DeclarativeRuntime(
    database = database,                         // @Transactional/@CacheEvict 所需
    cache = DeclarativeCache(store = cacheStore), // 可按 TTL 复用 cache 模块的两层缓存
    rateLimits = InMemoryRateLimitBackend(),      // 可替换为共享 RateLimitBackend
    audit = AuditLog(auditSink),
)
val service = DeclarativeUserService(
    runtime,
    userService,
    JsonCacheCodec(UserDto.serializer()),
)
```

`DeclarativeRuntime` 的所有能力均可注入：`database`（`data.Database`）、`cache`（`DeclarativeCache`，构造时可注入 `CacheStore`、时钟、观察器与失效发布器）、`rateLimits`（`RateLimitBackend`，其返回 `RateLimitDecision`；默认仅进程内固定窗口，不共享跨实例额度）和 `audit`（`core.audit.AuditLog`）。缺少所需配置时在对应调用处明确失败；错误与协程取消原样传播。`@CacheEvict` 的提交后回调由 `cache` 模块的 `Cache.invalidate` 执行，L2 不可用时按缓存模块约定降级/抛出 `CacheUnavailable`。

`DeclarativeCache` 按注解的 `ttlSeconds` 延迟创建独立 `Cache` 实例，共用同一个 `CacheStore`；失效遍历已创建的实例，尚无本地实例时会直接删除共享存储中的键并广播。远端失效通道的订阅回调应调用 `DeclarativeCache.invalidateLocal(keys)`，它只清理本地各 TTL 层，不会再次广播。

限流 scope 未内建 `IP`、`DEVICE`、`TENANT`：`RequestContext` 只提供已验证主体与过程标识。租户/设备维度可用 `scope = CUSTOM` 的 `key` 模板从方法参数取值（键片段会做长度前缀编码），IP 需由调用方作为已校验参数传入或通过自定义 `RateLimitBackend` 扩展；不要直接把未校验的原始输入拼进键。

## Gradle DSL 与生成任务

在根工程的 `kotandem { }` 中登记服务包：

```kotlin
kotandem {
    declaratives(project(":user-service"), "io.kotandem.feature.user.service.usecase")
}
```

`declaratives(target, packageName)` 注册 `generate<模块>Declaratives`（`JavaExec`，生成器类路径只存在于构建期），输入为目标模块 `src/commonMain/kotlin/<包路径>` 的 Kotlin 文件，输出固定为 `<target>/build/generated/kotandem/declaratives/` 下的 `GeneratedDeclaratives.kt` 与 `GeneratedSchedules.kt`，并自动加入目标模块 `commonMain`。任务依赖、配置缓存与输出缓存沿用其它生成任务；生成结果按文件名、接口声明序稳定排序，重复执行内容不变，只清理输出目录中带本生成器文件头的旧 `.kt` 文件，不删除手写文件。两个文件都位于输出根目录并以 `package` 声明登记包，不要把生成文件复制到源码目录。

生成器源码位于 [`kotandem-codegen`](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Declaratives.kt) 与 [`Scheduled.kt`](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Scheduled.kt)，不会进入运行时依赖。运行期位于 [`kotandem-declarative`](../../kotandem-declarative)。

## 验证

```sh
./gradlew -PkoTarget=jvm checkStandards
./gradlew -PkoTarget=jvm :kotandem-codegen:jvmTest :kotandem-declarative:jvmTest :kotandem-scheduler:jvmTest :user-service:jvmTest
./build.sh test jvm
./build.sh one kotandem-declarative macosArm64
```

生成器测试覆盖金文本、调用顺序、显式导入与拒绝规则；运行期测试覆盖缓存加载/主体隔离、提交后失效与回滚、限流错误、审计字段、取消/失败不污染缓存、事务选项与生成包装类的真实调用顺序（示例 [user-service](../../samples/user-service/src/commonTest/kotlin/io/kotandem/feature/user/service/usecase/DeclarativeProfileQueriesTest.kt)）。`@Scheduled` 另有金文本、重复 ID、非法声明拒绝与临时源码编译检查；用户服务示例用固定 epoch 时钟加虚拟时间验证生成注册器的每日触发、取消、超时、重试退避上限与运行期重复 ID 拒绝。`kotandem-declarative` 的 jvmTest 还会在当前运行期类路径上编译生成器输出。
