# 路线图与能力成熟度（2026-12）

本页以**能力成熟度**维度总览 KoTandem 当前已落地范围、实验性能力与后续规划，区分「已验证实现」与「待目标环境验收」。完整基准数据见 [性能基准与对比](../benchmarks.md)，长稳与多端验收细节见 [离线业务与运维](offline-operations.md)。

---

## 能力成熟度矩阵

| 领域 | 稳定可用（已接入回归） | 实验性 / 可选启用 | 规划中 / 待真机与生产验收 |
|---|---|---|---|
| **契约与协议** | `@RpcMethod` / `@Get` / `@Post` / `@StreamMethod`、零反射校验、`@Group` 嵌套权限与响应信封、`BusinessError`、`@ApiVersion` / `@DeprecatedApi`、`contract.json` 兼容门禁、OpenAPI 3.1、TypeScript & Swift SDK | — | 完整 i18n 错误文案、自动生成类型化客户端业务错误、SDK 连接复用与自动重连 |
| **原生服务端** | Kotlin/Native + Ktor CIO（无 JVM）、编译期 DI 装配、`kotandemApplication` 启动 DSL、配置/OTLP/连接池热重载、健康探针、租户上下文、目录持久化断点续传、**安全静态资源托管（`StaticFilesPlugin` / SPA 回退 / ETag 304）** | **可选 Rust 多线程传输引擎**（`KOTANDEM_RUST_WORKERS` 1–4，样例后端支持，4 并发 PG 达标 `< 1 ms / < 30 MB`） | Rust 传输转正为默认引擎、原生 Linux x64 独占机压测、多实例续传文件协调与加密 |
| **持久化与缓存** | 三库方言与类型化仓储（PostgreSQL 异步 `libpq` / SQLite 3 / MySQL 8.4）、显式 SQL 迁移与目录校验、声明式 `@Transactional`、`@DataSource` 读写路由、原生 Redis 缓存与分布式限流、**多库 `SqlOutboxStore` / 持久化 `OutboxJobQueue` / 数据库分布式锁 `SqlJobLock`、纯原生 S3/R2/MinIO `S3FileStorage`（SigV4 + Multipart + Presigned URL）** | PostgreSQL 资料写入会话复用与预编译计划、Outbox/Inbox 跨实例缓存失效（默认关闭） | 跨数据源补偿业务示例、Linux 环境 MySQL 持续 CI 回归 |
| **实时同步** | WebSocket / SSE 订阅、游标续传与去重、ACK 背压、在线撤权、PostgreSQL 分区 `LISTEN/NOTIFY`、MySQL/SQLite 轮询补读 | — | 外部消息队列转发器、高负载订阅长稳压测 |
| **多端与离线** | `OfflineRepository`、`OfflineWriteQueue`（幂等重放与冲突确认）、**`SyncHealthMonitor` 状态机、`AutoConflictResolver` 三路自动合并闭环、编译期 `@SyncedQuery` 生成**、Android `RoomLocalStore` + `WorkManager` 崩溃恢复与前台礼让、Refresh Token 单飞轮换、macOS/iOS Keychain、Linux Secret Service、`BrowserLocalStore` | — | Android / iOS 真机系统回收与弱网长稳、多物理设备并发联调 |
| **可观测与工具** | 结构化白名单日志、Prometheus `/metrics`、`OtlpBatchExporter`（OTLP HTTP JSON）、`FileAuditSink`、`FileJobStore`、**`DevStudioPlugin` 内嵌 `/_dev` 诊断台（开发/测试环境专用）**、`kotandem-cli` 全栈脚手架、`kotandem-test`、三平台原生发布包与 Maven BOM | 本地只读诊断台（[dev_console.py](../../tools/dev_console.py)） | 中央仓库签名发布、高负载 24 小时发布版长稳验收 |

---

## 近期关键里程碑（已验证）

1. **自动化 CI 覆盖**：Linux x64、macOS ARM64 与 Android API 35 模拟器 CI 覆盖规范检查、JVM/Native 单测、三库兼容性套件（PostgreSQL 17 / SQLite 3 / MySQL 8.4）、Redis 共享限流、Android Room 批量写队列与 WorkManager 恢复、Linux Secret Service、Apple Keychain、Chrome Headless 浏览器离线持久化与真实 OTLP Collector 0.128.0 联调。
2. **性能突破（第 33 轮）**：样例后端可选 Rust 传输在 Linux ARM64 虚拟机 4 并发 PG 查询 4/4 轮通过 `< 1 ms` 且 `< 30 MB` 门槛，8 并发达到 `26.6k–27.5k RPC/s`（约为同批 Go `pgx` 的 70%），64/128/256 并发热点读写零错误；详见 [benchmarks.md](../benchmarks.md)。
3. **24 小时低速 HTTP 长稳**：macOS ARM64 调试构建在临时 PostgreSQL 下连续运行 24 小时，完成 170,368 次读写请求零错误（低负载参数，尚不能替代发布构建高压长稳）。
4. 本地 SDK 已支持[原生服务端构建档位](../guide/reference.md#新工程的原生服务端运行库)。默认 CIO，按需链接 Rust HTTP 与 PostgreSQL 读等待。三平台九个问候服务产物通过[体积检查](archive/performance-history.md#第三十四轮-新生成工程的服务端体积与内存)，Linux ARM64 默认 CIO 有一轮问候服务峰值超过 30 MB。

---

## 诚实边界（当前尚未完成）

- **部署验收**：端口与数据库连接身份变更仍需重启；发布工作流和 `systemd`/`nginx` 示例不能替代目标生产机的上线与回滚演练。
- **移动端真机**：当前移动端验证基于 Android API 35 模拟器、iOS 模拟器与 Chrome Headless；真机省电策略、后台进程回收和弱网长稳仍需在物理设备上完成。
- **高并发长尾**：热点写入与 256 并发下的写尾延迟仍受数据库行锁与连接池排队约束，Rust 传输入口的 24 小时长稳与独占物理机基线待补齐。
