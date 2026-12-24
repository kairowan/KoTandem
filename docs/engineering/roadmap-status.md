# 路线图实现状态（2026-12）

本页总结当前已落地并可回归的改动，不代表六阶段路线图已全部完成。未完成项仍需后续实现和目标环境验证。十项改动的使用方式与验收命令见[离线业务与运维](offline-operations.md)。

## 第一阶段 P0 正确性
已完成契约兼容性参数绑定比较、OpenAPI 响应/流式路由、组级流策略、MySQL UPSERT/更新返回、租户幂等、默认文件拒绝、SQLite 迁移与 schema 校验等专项；保留默认拒绝回归测试。

## 第二阶段：契约、DSL、错误
- 清单包含角色组/权限组、API 版本与废弃元数据；兼容性检查、OpenAPI 与 SDK 都读取这些字段。
- 业务错误 `BusinessError`/`BusinessFailure` 已贯通单次、批量、WebSocket、SSE 与文件传输客户端；`BusinessErrorRegistry` 可校验错误定义。
- CLI 生成 TypeScript fetch 与 Swift URLSession 客户端（单次 RPC/HTTP、SSE、单订阅 WebSocket、标准响应、错误解析），已用 Node 22 与 Swift 6.3.3 本地回环验证。
- `kotandemApplication` 提供 `server { ... }` 启动前配置覆盖；客户端提供熔断与舱壁 `ClientPlugin` 包装。
- `kotandem-test` 提供真实测试服务、测试身份、`withClient`、`RecordingPlugin` 和扩展测试选项。
- **未完成**：完整 i18n 错误文案、带契约参数的长期应用 DSL、参数转换器全集、自动为 `BusinessError` 生成类型化客户端错误、SDK 的连接复用和自动重连。

## 第三阶段：数据库
- 共享仓储、查询构建器与连接池事务会话已按 `RepositoryContext.dialect` 生成 SQL；PostgreSQL 保留 `$n`/`RETURNING`，SQLite 使用 `?`/`RETURNING`/`ON CONFLICT`，MySQL 使用 `?`/反引号/原生 `ON DUPLICATE KEY UPDATE`，无 `RETURNING` 时在事务内按受影响行数回读。SQLite 与 MySQL 驱动不再替换共享仓储的 PostgreSQL 时间表达式。
- 新增 `kotandem-test` 的 `RepositoryCompatibilitySuite` 共享三库兼容性检查（CRUD、批量、upsert、分页、乐观锁、逻辑删除、回滚、保存点和 REQUIRED 事务），并已在 SQLite、PostgreSQL 17、Oracle MySQL 8.4.13 临时实例通过；MySQL 目录查询已修复 8.4 保留字 `generated`。
- `@DataSource` 路由、轮转副本、数据源健康检查与路由关闭已落地；新增活动事务的连接池标记，事务内读取固定在当前库、写入口仍要求本路由主库，跨数据源隐式调用抛出 `CrossDataSourceTransactionException`。
- [示例后端](database-adapters.md#示例后端切换数据库)已在 macOS ARM64 运行 PostgreSQL 17、SQLite 和 Oracle MySQL 8.4.8 隔离实例。覆盖并发迁移、重复迁移、历史冲突、资料读写、订阅、账号与会话、跨重启幂等和回滚。MySQL 与 SQLite 通过仓储写入历史并轮询补读，保留 PostgreSQL 的专用通知路径。
- **未完成**　跨数据源调用与补偿的显式业务示例。CI 工作流已增加 Linux 和 macOS 的 PostgreSQL、SQLite、MySQL 后端测试，远程运行结果与 Linux MySQL 验收仍待确认。

## 第四阶段：生产能力
- OTLP JSON HTTP 传输、一次性快照导出、可取消周期导出和增量批处理已提供；`OtlpBatchExporter` 具备有界队列、有界重试、失败隔离、关闭排空与统计，样例后端已按 `monitoring.otlp.*` 配置接入资源生命周期。
- `FileAuditSink` 支持 JSON Lines、可选 `maxFileBytes` 单备份轮转。
- `FileJobStore` 持久化 Job 定义，`JobScheduler.restore` 可重绑并重新调度；没有跨进程文件锁或错过时刻补偿。
- 续传上传新增可选目录持久化：`FileUploadSessions` 可在启动时按当前会话数、总字节和空闲期限恢复连续前缀；元数据记录已确认偏移与前缀校验和，读取前检查额度，校验后裁去未提交尾部。最终保存失败可重试，成功、取消或过期后清理文件。后端路由与测试覆盖了真实重启后继续上传、完成并删除文件；目录仍只支持单实例，未加密，无跨进程锁。
- `tenantAccess` 已覆盖单次、批量、WebSocket、SSE 与文件路由；SSE 现在也安装 RequestContext/TenantContext。
- 正式入口支持候选提交前应用回调、失败保留旧快照和可选轮询。示例后端通过 `monitoring.otlp.reloadIntervalMillis` 启用 OTLP HTTP 客户端切换，原生 smoke 使用两个本地接收端验证端点热更新和静态字段变化拒绝。
- PostgreSQL 资料更新可选接入[跨实例缓存失效](../guide/reference.md#可选的跨实例资料缓存失效)。Outbox 随资料与幂等记录提交，Inbox 按消费者和消息去重。临时 PostgreSQL 与 Redis 双实例回归覆盖写入回滚、主题隔离、删除与广播重试、本地缓存清理、重启重投。默认关闭，外部操作允许重复。
- 持久化后端允许热更新连接池容量和超时，旧池在最后一个借用者退出后关闭。PostgreSQL 增加发件箱统计、死信和收件记录的显式分批归档。真实 OTLP Collector 0.128.0 已在 macOS ARM64 验证追踪 ID 与 RPC 名。
- 2026-12-23 至 24 日，macOS ARM64 调试构建通过临时 PostgreSQL 的 [24 小时 HTTP 长稳](offline-operations.md#6-回归与长稳)。两个工作线程每轮暂停 2 秒，共 170,368 次成功请求，读写各 85,184 次，错误和就绪检查失败均为 0，P95 为 19.318 毫秒，P99 为 21.886 毫秒。结果仅适用于启动时的构建和这组低负载参数。
- **待验收**　远程 CI、发布构建的生产负载、订阅长稳与积压。端口和数据库连接身份变更仍需重启，续传目录仍需多实例协调、加密与物理断电验证。

## 第五阶段：开发者体验
- CLI 支持契约检查、OpenAPI 与 SDK 生成；`kotandem-test` 测试助手已扩展。
- [本地控制台](../../tools/dev_console.py)提供只读的服务、契约和离线队列摘要。新增 SSE、WebSocket 和流前缀断言。生成的 Swift 与 TypeScript WebSocket 客户端已各自收到真实服务的资料快照并确认，随后收到改名增量。
- **未完成**　契约兼容性断言辅助、Repository 替身与通用临时数据库助手。

## 第六阶段：多端能力
- [桌面客户端资料](../guide/reference.md#离线资料与写队列)已接入按端点和用户隔离的缓存、有序改名队列与单订阅游标恢复。macOS ARM64 的临时 PostgreSQL 测试覆盖断网回退、客户端与服务重启、原键重放、连续增量与快照重置。JS 与 iOS ARM64 模拟器客户端通过编译。
- macOS ARM64 账号客户端可选用[钥匙串模式](../guide/reference.md#macos-钥匙串与离线登录)。临时钥匙串与 PostgreSQL 验证了跨进程离线读取、排队、恢复提交、拒绝后重新登录和注销。仅保留短期访问凭证，满 14 分钟需要联网登录。
- 资料写入支持首次尝试期限、容量限制、服务端版本检查、人工冲突处理和可取消的前台重试。桌面 SQLite 与 Android Room 对每条订阅变更事务提交。Android API 35 模拟器已验证 Room 回滚、Keystore、重新打开、临时 PostgreSQL 登录、离线排队、恢复提交、订阅和注销。
- Android 示例支持[WorkManager 后台提交](offline-operations.md#android-后台提交)。宿主可通过 `recoverBackgroundSync()` 恢复已入队但未调度的写入。前台占用期间保留原任务，调度失败尝试还原任务描述。Android 用 Keystore 保护令牌，并发续期只发起一次轮换，结果未知时禁止重放旧刷新令牌。
- Android API 35 模拟器与临时 PostgreSQL 已验证 620 条 Room 批量操作、前台占用、服务不可达时原键重试、账号清理隔离、双会话版本冲突和人工确认。进程重启测试覆盖未调度与已提交但未确认两种情况，访问令牌过期后均只轮换一次，数据库各保留一条改名记录。队列批量读取遇到非文本记录会停止。
- [Android 扩展验收](offline-operations.md#6-回归与长稳)已在两台独立 API 35 模拟器和临时 PostgreSQL 上验证。断网退避后进入深度 Doze，恢复连接、强制停止并重启测试应用后，原 WorkManager 任务只提交一次。跨设备用例验证重启后按游标补读两条连续改名、旧版本写入冲突、人工确认和另一端缓存更新。
- [平台凭证存储验收](offline-operations.md#平台凭证存储验收)在 Debian 12 ARM64 虚拟机通过。ARM64 与 QEMU 用户模式下的 x64 客户端和后端均通过 GNOME Keyring、libsecret 和临时 PostgreSQL 联调，覆盖跨进程读写、服务不可用时保留凭证、排队、重启提交、重新登录和注销。数据库和钥匙串服务运行在 ARM64。macOS 临时钥匙串与 iOS 27.2 模拟器（iPhone 18 Pro 和 iPhone Duo）均通过按服务和账号隔离、覆盖与删除检查。
- [浏览器离线测试](offline-operations.md#浏览器离线测试)在 Chrome Headless 159 运行，覆盖 `BrowserLocalStore` 同源重载、回滚、原键重放与游标恢复。JS 本机文件存储不受支持。
- 验证分支 `ee4e948` 的 [Linux x64、macOS ARM64 与 Android 模拟器 CI](https://github.com/kairowan/KoTandem/actions/runs/51507733401) 已全部通过，覆盖 Android Room 与 WorkManager 恢复、Linux Secret Service、PostgreSQL 离线登录、Chrome 持久化、三库回归、Collector 和 Apple 钥匙串。macOS ARM64 发布构建通过[短时 HTTP 负载与断线重连](offline-operations.md#发布构建与订阅重连)检查。
- **待验收**　iOS 真机钥匙串、Android 真机系统回收与省电策略、弱网长稳和多台物理设备联调。冲突保留人工确认，不自动合并。
