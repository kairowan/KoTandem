# 路线图实现状态（2026-12）

本页总结当前已落地并可回归的改动，不代表六阶段路线图已全部完成。未完成项仍需后续实现和目标环境验证。

## 第一阶段 P0 正确性
已完成契约兼容性参数绑定比较、OpenAPI 响应/流式路由、组级流策略、MySQL UPSERT/更新返回、租户幂等、默认文件拒绝、SQLite 迁移与 schema 校验等专项；保留默认拒绝回归测试。

## 第二阶段：契约、DSL、错误
- 清单包含角色组/权限组、API 版本与废弃元数据；兼容性检查、OpenAPI 与 SDK 都读取这些字段。
- 业务错误 `BusinessError`/`BusinessFailure` 已贯通单次、批量、WebSocket、SSE 与文件传输客户端；`BusinessErrorRegistry` 可校验错误定义。
- CLI 生成 TypeScript fetch 与 Swift URLSession 客户端（单次 RPC/HTTP、SSE、标准响应、错误解析），已用 Node 22 与 Swift 6.3.3 本地回环验证。
- `kotandemApplication` 提供 `server { ... }` 启动前配置覆盖；客户端提供熔断与舱壁 `ClientPlugin` 包装。
- `kotandem-test` 提供真实测试服务、测试身份、`withClient`、`RecordingPlugin` 和扩展测试选项。
- **未完成**：完整 i18n 错误文案、带契约参数的长期应用 DSL、参数转换器全集、自动为 `BusinessError` 生成类型化客户端错误、WebSocket Swift SDK。

## 第三阶段：数据库
- 共享仓储、查询构建器与连接池事务会话已按 `RepositoryContext.dialect` 生成 SQL；PostgreSQL 保留 `$n`/`RETURNING`，SQLite 使用 `?`/`RETURNING`/`ON CONFLICT`，MySQL 使用 `?`/反引号/原生 `ON DUPLICATE KEY UPDATE`，无 `RETURNING` 时在事务内按受影响行数回读。SQLite 与 MySQL 驱动不再替换共享仓储的 PostgreSQL 时间表达式。
- 新增 `kotandem-test` 的 `RepositoryCompatibilitySuite` 共享三库兼容性检查（CRUD、批量、upsert、分页、乐观锁、逻辑删除、回滚、保存点和 REQUIRED 事务），并已在 SQLite、PostgreSQL 17、Oracle MySQL 8.4.13 临时实例通过；MySQL 目录查询已修复 8.4 保留字 `generated`。
- `@DataSource` 路由、轮转副本、数据源健康检查与路由关闭已落地；新增活动事务的连接池标记，事务内读取固定在当前库、写入口仍要求本路由主库，跨数据源隐式调用抛出 `CrossDataSourceTransactionException`。样例后端尚未完整跑 MySQL/SQLite。
- **未完成**：示例后端通过配置完整切换三个数据库、跨数据源调用的显式业务示例、CI 中的三库持续矩阵。此前 MariaDB 13.1.2 验收继续保留；Oracle MySQL 8.4.13 是一次性隔离实例验收，不是持续矩阵。

## 第四阶段：生产能力
- OTLP JSON HTTP 传输、一次性快照导出、可取消周期导出和增量批处理已提供；`OtlpBatchExporter` 具备有界队列、有界重试、失败隔离、关闭排空与统计，样例后端已按 `monitoring.otlp.*` 配置接入资源生命周期。
- `FileAuditSink` 支持 JSON Lines、可选 `maxFileBytes` 单备份轮转。
- `FileJobStore` 持久化 Job 定义，`JobScheduler.restore` 可重绑并重新调度；没有跨进程文件锁或错过时刻补偿。
- 续传上传新增可选目录持久化：`FileUploadSessions` 可在启动时按当前会话数、总字节和空闲期限恢复连续前缀；元数据原子替换、分块追加，完成、取消、过期会清理文件。后端路由与测试覆盖了真实重启后继续上传、完成并删除文件；目录仍只支持单实例，未加密，无跨进程锁。
- `tenantAccess` 已覆盖单次、批量、WebSocket、SSE 与文件路由；SSE 现在也安装 RequestContext/TenantContext。
- **未完成**：配置重载的自动触发和资源重建业务接入（已接入正式入口 API、候选提交前应用回调和失败保留旧快照）、真实 OTLP Collector 的持续验收、缓存一致性业务接线、长时间 soak 与生产压测、续传目录的多实例协调和加密。

## 第五阶段：开发者体验
- CLI 支持契约检查、OpenAPI 与 SDK 生成；`kotandem-test` 测试助手已扩展。
- **未完成**：开发控制台、契约兼容性断言辅助、SSE/WebSocket 测试断言、Repository 替身与临时数据库助手。

## 第六阶段：多端能力
- 离线缓存、写队列、同步模块已有基础实现与测试；跨三端运行时验收、自动业务集成、安全平台存储的实际设备验证、弱网/冲突/多设备同步尚未完成。
