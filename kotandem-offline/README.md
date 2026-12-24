# kotandem-offline

第十二阶段的 KMP 客户端离线能力。通用逻辑位于 `commonMain`，平台文件读写通过 `expect/actual` 提供。通用逻辑不导入 `java.*`、`javax.*`、`android.*`
或平台包；没有引入 serialization 编译器插件。模块依赖 `kotandem-sync` 的 `Change<T>`、协程、JSON 树和
Okio。接入口应在应用层选择 `LocalStore`、凭证存储和时钟实现，并在登录/登出或账号切换时按账户隔离数据。

## 包与职责

| 包 | 职责 |
|---|---|
| `io.kotandem.offline.store` | `LocalStore`、`InMemoryLocalStore`、`JsonFileLocalStore`、`BrowserLocalStore`、`SecureCredentialStore`、事务端口、内存、Apple Keychain 和 Linux Secret Service 实现 |
| `io.kotandem.offline.cache` | `FetchPolicy`、`OfflineCodec`、`OfflineRepository`、缓存条目和 `OptimisticHandle` |
| `io.kotandem.offline.queue` | `OfflineMutation`、`MutationResult`、`ConflictResolution` 与持久化 `OfflineWriteQueue` |
| `io.kotandem.offline.sync` | `OfflineCursorStore` 与按版本应用的 `OfflineSync` |

## 存储与凭证

- `LocalStore` 是按命名空间隔离的字符串/字节 KV 端口，提供 `getString`/`putString`、`getBytes`/`putBytes`、
  `list(namespace, prefix)` 和 `delete`。命名空间和键不能为空白；`list` 返回按字典序升序的键。字符串键与字节键
  不会互相冒充；字节输入和输出在边界复制。端口声明挂起方法，内存和 JSON 实现用互斥锁串行化实例内并发访问。
- 批量操作包括 `getStrings`、`getAllStrings`、`putStrings`、`deleteAll` 和 `deleteNamespace`。普通文本查询忽略字节值。写队列使用 `readTextNamespace`，遇到非文本记录立即停止，防止跳过损坏的队首。自定义存储可沿用默认实现，批量写入的原子性取决于存储实现。
- `InMemoryLocalStore` 只用于测试或显式选择非持久化会话，不保证跨进程、跨实例共享。
- `BrowserLocalStore(name)` 用同源 Web Locks 与 localStorage 事务保存小型明文数据。浏览器凭证由宿主管理，详情见[浏览器离线测试](../docs/engineering/offline-operations.md#浏览器离线测试)。
- `JsonFileLocalStore(path)` 用 Okio `FileSystem.SYSTEM` 把全部命名空间写入一个带格式版本的 JSON 文件，每次修改
  先写同目录的 `.tmp` 文件再原子移动。它不依赖 JVM API，可供桌面和 Native 使用；浏览器等没有文件系统的平台
  不应在运行时构造它。互斥锁只覆盖同一实例：不支持多个进程同时写同一文件，也没有文件锁。文件内容为明文，
  不能保存凭证。实例首次访问时读取文件，损坏或格式不匹配会抛异常而不是悄悄清空数据。
- `SecureCredentialStore` 是独立于普通 `LocalStore` 的凭证端口，提供 `get`/`put`/`remove`。
  macOS ARM64 的 `MacKeychainCredentialStore(service, keychainPath = null)` 按服务和账号隔离凭证。默认使用当前用户的默认钥匙串，可指定已有钥匙串的绝对路径。系统拒绝访问时操作失败。见[账号客户端示例](../docs/guide/reference.md#macos-钥匙串与离线登录)。
  `InMemorySecureCredentialStore` 仅用于测试，明文保存在进程内，重启丢失。
  iOS 提供 `IosKeychainCredentialStore`，Linux 桌面提供 `LinuxSecretStore`。Android 使用可选的 [Room 与 Keystore 适配器](../kotandem-offline-room)。Web 需由宿主提供。
- `TransactionalLocalStore` 支持在共享实例内事务提交缓存和游标，见[接入与验收](../docs/engineering/offline-operations.md)。

应用层用账户派生独立命名空间：缓存为 `offline.cache:<account>`，写队列为 `offline.queue:<account>`，
游标为 `offline.cursor:<account>`。命名空间作为完整字符串使用，不按分隔符解析，所以账户或键里含冒号也不会
串账户；测试覆盖了 `a:b`/`c` 与 `a`/`b:c` 的组合。

## 读取策略与缓存

`OfflineRepository<T>(store, codec, clock, defaultTtlMillis)` 用 `OfflineCodec<T>` 把业务值编码为文本，并在
JSON 包装中保存 `writtenAt`、`version`、可选 `ttlMillis` 和 `payload`。`StringOfflineCodec` 是恒等编码；
`JsonOfflineCodec<T>` 接收 `(T) -> JsonElement` 与 `(JsonElement) -> T`，使用 JSON 树而不要求
`@Serializable`。版本非负，TTL 必须是正毫秒数；到期边界为 `writtenAt + ttlMillis`。

`observe(account, key, policy, fetch)` 返回冷流，每次收集重新执行策略；`read(...)` 返回单次读取的最终值。
两者都在开始前拒绝空白账户/键或订阅。[FetchPolicy] 的具体行为：

| 策略 | `observe` | `read` |
|---|---|---|
| `NETWORK_ONLY` | 只调用网络；成功写穿缓存或删除缓存，失败不读缓存并传播原异常 | 同左，返回网络值 |
| `CACHE_ONLY` | 只读未过期缓存；未命中/过期/损坏抛 `OfflineCacheMissException`，不调用网络 | 同左，但成功返回该值，调用方不收集流 |
| `CACHE_FIRST` | 有有效缓存就直接返回缓存；否则调用网络并按结果写穿 | 有有效缓存直接返回，否则网络 |
| `NETWORK_FIRST` | 先调用网络；只有网络非取消失败才回退有效缓存；无缓存时传播原异常 | 同左 |
| `CACHE_AND_NETWORK` | 先发射有效缓存再调用网络；成功时写穿并按值去重；有缓存时网络非取消失败正常结束，无缓存时传播原异常 | 返回网络值，网络失败时回到有效缓存 |

补充约定：

- 网络成功返回 `null` 表示资源已不存在：删除缓存，`observe` 不发射 `null`（即使此前已发射缓存）。
- 流内用业务值的 `equals` 去重；`CACHE_AND_NETWORK` 中缓存与网络结果相同只发射一次。
- 没有有效缓存的 `NETWORK_FIRST`、`CACHE_FIRST`、`CACHE_AND_NETWORK` 和 `NETWORK_ONLY` 原样传播网络异常；
  `CACHE_ONLY` 缺失时抛出不含账户和键的稳定 `OfflineCacheMissException`。
- 取消在等待网络或存储时传播，不会被当作缓存回退；`CACHE_AND_NETWORK` 只吞掉已发射缓存后的非取消网络异常。
- 自动网络写入的版本为 0，TTL 使用构造函数的默认值；要保存服务端版本或指定 TTL，使用
  `writeThrough(account, key, value, version, ttlMillis)` 或 `OfflineSync`。显式传 `ttlMillis = null` 表示不过期。
- 过期或无法解码的条目按策略视为未命中并删除。仓库实例内用互斥锁原子化读取、删除和写入；跨实例不提供比较
  并交换，同一键并发写的最终值按最后完成写入决定，不会产生半条 JSON 或错解码内容。
- 策略不属于缓存键：同一账户和键在切换策略时共享同一条缓存；不同账户始终位于不同命名空间。

`optimisticUpdate(account, key, transform)` 在有效缓存上同步计算新值并返回 `OptimisticHandle<T>`，其中
`previous` 是前值条目（无前值或已过期为 null），`value` 是乐观值（null 表示删除）。调用方提交成功后调用
`commit()` 关闭回滚；网络失败或冲突时调用 `rollback()`。`rollback()` 仅在缓存仍等于本次预期记录时恢复前值，
若已被后续写入覆盖则返回 `false` 并保留较新值；重复提交/回滚返回 `false`。新条目沿用前值的版本和 TTL，
无前值时版本为 0 并使用默认 TTL。乐观写入不会自动回写网络或自动处理冲突。

## 离线写队列

`OfflineWriteQueue(store, clock, idGenerator)` 在账户命名空间中保存 `OfflineMutation`。记录包含随机 `id`、
`account`、`operation`、调用方原文 `payload`、原始 `idempotencyKey`、`createdAt`、`attempts`、`state` 和
账户内递增 `sequence`。可选 `expectedVersion` 用于服务端版本检查。首次尝试前写入 `firstAttemptAt`。默认每账户最多 1024 项且载荷合计不超过 8 MiB，先去重再校验容量，超限抛出 `QueueCapacityExceeded`。

- `enqueue(account, operation, payload, idempotencyKey)` 在提交前持久化并直接保留调用方密钥。同一账户、操作和
  幂等键已有记录时返回原始记录，不覆盖 payload、幂等键或 attempts，也不会创建重复项。空账户、操作或幂等键
  被拒绝，payload 可为任意文本。
- `pending(account)` 是 PENDING；`retrying(account)` 是 RETRY；`conflicts(account)` 是 CONFLICT；
  `rejected(account)` 是 REJECTED；`all(account)` 返回全部未完成记录，均按 `sequence` 升序。
- `flush(account, submit)` 在当前快照上按入队顺序串行提交 PENDING 和 RETRY 项。每次调用 `submit` 前先把
  `attempts + 1` 且状态为 PENDING 的记录落盘。`submit` 返回结果后：Applied 删除记录，Conflict 保存为
  CONFLICT，Retryable 保存为 RETRY，Rejected 保存为 REJECTED。同一轮每个快照项最多提交一次；已知结果后的
  状态持久化使用不可取消上下文完成。
- `flushInOrder(account, submit)` 适合连续修改同一对象。首个非 Applied 结果持久化后立即停止，已有 CONFLICT
  或 REJECTED 记录也会阻止后续项越过它。无依赖的写入仍可使用上面的 `flush`。
- `submit` 抛出取消或普通异常时，当前记录保持 PENDING 且 attempts 已递增，本轮不继续后续项；再次 `flush`
  会使用原幂等键重试。`retry(account, id)` 把 RETRY、CONFLICT 或 REJECTED 恢复为 PENDING（幂等键、payload、
  attempts 和 sequence 不变）；已 PENDING 或不存在返回 `false`。`discard(account, id)` 永久删除任意状态记录。
- CONFLICT 不会自动重试或覆盖；调用方必须通过 `resolveConflict(account, id, resolution, payload = null)` 选择：
  `KEEP_SERVER` 或 `DISCARD` 从队列移除记录，前者表示接受服务器状态、需要调用方回滚乐观缓存并刷新，后者表示
  放弃本地意图；`REAPPLY` 恢复 PENDING，保留原幂等键、attempts 和 sequence，并可替换 payload 以基于服务器
  状态重新提交。队列本身不读写缓存或服务端，选择不会被隐式执行。
- 每个账户用独立互斥锁串行化 enqueue、查询、flush、冲突处理和重试；不同账户互不阻塞。`submit` 在持有该账户
  锁时执行，不能在回调里调用同一队列的同一账户方法。并发 flush 不会同时提交同一条记录，Applied 后立即删除。
- 队列语义是至少一次提交：如果服务端已经处理但本地还没保存结果时进程崩溃、被取消或网络结果未知，下一次
  flush 会重发原记录，必须依靠**原始 `idempotencyKey`** 在服务端去重。队列不启动后台调度，调用方按平台
  网络/应用生命周期决定何时 `flush`。记录可能含业务载荷，不要写入凭证。

## 游标与增量同步

`OfflineCursorStore(store)` 的 `save(account, subscription, cursor)`、`load(...)` 和 `clear(...)` 按账户命名
空间 + 订阅键持久化非负 Long 游标；空标识被拒绝，损坏值抛出 `IllegalStateException`，不会静默续传到错误位置。

`OfflineSync<T>(repository, cursorStore)` 的
`applyChanges(account, key, subscription, changes: Iterable<Change<T>>)` 按顺序应用增量并返回最终游标：

- 快照（`snapshot = true`）是服务端授权重置：写入缓存、把版本设为 revision 并重置游标，无论原游标或缓存版本
  是什么；重复快照仍按快照处理。
- 非快照必须从已有游标继续：`revision <= cursor` 的重复/过期项被忽略；没有游标抛 `OfflineSyncException`；
  `revision != cursor + 1` 抛 `OfflineSyncGapException`（不推进游标、不写缓存、不跳过缺口）。
- 每项先比较缓存条目版本：缓存版本不低于传入 revision 时保留较新缓存值，只推进游标；否则写穿缓存后保存游标。
  共享同一事务存储时，缓存和游标一起提交。其他存储先写缓存再保存游标。整批变更不是事务，后续变更失败时此前已保存的进度保留；重放靠游标和版本
  保持幂等。负 revision 被拒绝。
- 同一实例内按账户和订阅串行应用，避免并发消费推进同一游标。跨实例同时消费同一订阅需要上层分区或租约；
  `LocalStore` 不提供跨进程事务或 CAS。

[桌面客户端的资料示例](../docs/guide/reference.md#离线资料与写队列)将 `OfflineRepository`、`flushInOrder` 和
`OfflineSync` 接入实际 RPC 和单订阅 WebSocket。重新连接前比对缓存版本与持久化游标，普通 RPC 不推测服务端版本。

## 验证范围

以下检查分别覆盖 JVM、原生平台和 JS 编译。

- `./gradlew -PkoTarget=jvm checkStandards :kotandem-offline:jvmTest`：规范检查通过；单元测试
  通过，覆盖所有策略与回退、编码、TTL/版本、账户/键/策略隔离、并发写、存储重启、队列持久化/取消/重试/
  幂等键/冲突、乐观提交与回滚、游标和增量去重。
- `DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer ./gradlew -PkoTarget=macosArm64 :kotandem-offline:macosArm64Test`：
  原生测试通过，覆盖 commonTest、Okio Native 文件和临时钥匙串的读写、覆盖、隔离与移除。
- [浏览器离线测试](../docs/engineering/offline-operations.md#浏览器离线测试)在 Chrome Headless 159 上运行。JS 目标可选 `BrowserLocalStore`，通过 Web Locks 与 localStorage 保存小型明文缓存、队列和游标。测试验证同源页面重载与事务回滚。

在临时 Debian 12 ARM64 虚拟机内，ARM64 与 QEMU 用户模式下的 x64 均通过 34 项离线模块测试、3 项 Secret Service 测试和账号客户端离线登录联调。iOS 27.2 模拟器通过 34 项离线模块测试及真实 Keychain 读写隔离测试。平台运行命令见[凭证存储验收](../docs/engineering/offline-operations.md#平台凭证存储验收)。

Android API 35 模拟器已验证 Room、Keystore 和 WorkManager 跨进程恢复。仍需验证 iOS 与 Android 真机、生产服务端、跨进程同时访问
`JsonFileLocalStore`、系统回收和省电生命周期。未进行多实例同时写同一游标、同一缓存键的分布式一致性验收。
