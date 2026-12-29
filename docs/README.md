# KoTandem 文档中心

本目录汇集 KoTandem 的实战教程、性能基准、矢量架构图册、工程规范、专题指南与发布说明。阅读前请注意区分**长期架构规划**与**当前已验证实现**。

## 1. 实战教程（推荐按顺序阅读）

| 章节 | 内容 |
|---|---|
| [教程 01：5 分钟跑通全栈应用](tutorials/01-quickstart.md) | 一次性创建原生后端 + KMP 共享库 + 共享 Compose UI + Android App + iOS Xcode 工程并完成首次调用 |
| [教程 02：只写一份契约](tutorials/02-shared-contract.md) | `@RpcMethod`、HTTP `@Group`/`@Get`、零反射校验、`BusinessError`、契约门禁与 OpenAPI / SDK |
| [教程 03：三库持久化与 Redis](tutorials/03-database-and-cache.md) | `@Entity`/`@Repository`、显式 SQL 迁移、异步流式查询与原生 Redis 跨实例失效 |
| [教程 04：实时订阅与多实例同步](tutorials/04-realtime-sync.md) | `@StreamMethod`、WebSocket / SSE 协议、游标续传、ACK 背压与 PostgreSQL 分区通知 |
| [教程 05：移动端离线优先与自动续期](tutorials/05-mobile-offline.md) | `OfflineRepository`、`OfflineWriteQueue`、Room 批量查询、Refresh Token 单飞轮换与 WorkManager 恢复 |
| [教程 06：可观测性与无 JVM 原生部署](tutorials/06-production-ops.md) | 配置预检、连接池热重载、结构化日志/OTLP、诊断台与单二进制原生发布 |

## 2. 总览、基准与参考手册

| 文档 | 内容 |
|---|---|
| [根项目 README](../README.md) | 项目定位、核心亮点、30 秒全栈起步与在线门户入口 |
| [性能基准与对比](benchmarks.md) | 最新多语言基准（Go / Java / Ktor JVM / FastAPI）、Rust 传输对照与复现命令 |
| [路线图与能力成熟度](engineering/roadmap-status.md) | 已稳定能力、实验性特性与待真机/生产验收清单 |
| [完整技术参考手册](guide/reference.md) | 全部配置项、环境变量、手动命令演练、数据库/Redis/账号/协议扩展与验收命令 |
| [KoTandem CLI](../kotandem-cli/README.md) | 脚手架预设（`minimal` / `backend` / `kmp-mobile` / `fullstack`）、代码生成、离线诊断、OpenAPI 与 TS/Swift SDK |
| [接入示例导览](../samples/README.md) | `user-contract`、`user-service`、`backend`、`user-client`、`android-client` 五个样例模块说明 |

## 3. 架构与工程规范

| 文档 | 内容 |
|---|---|
| [矢量架构图册](architecture/README.md) | 总体架构、编译期代码生成与模块分层、实时与离线数据流、原生部署拓扑（4 张高清 SVG） |
| [工程架构与分层规范](engineering/README.md) | 模块依赖方向、作用域与插件生命周期、构建流水线、规范门禁与日志脱敏（2 张高清 SVG） |
| [强制代码与分包规范](engineering/coding.md) | KDoc 格式、可见性、包路径映射、编码要求与 Gradle 自动检查规则 |
| [独立工程验证示例](../examples/engineering/README.md) | 四模块最小工程的构建期生成与插件生命周期演示 |

## 4. 框架专题指南

| 文档 | 内容 |
|---|---|
| [框架通用能力](engineering/framework-capabilities.md) | 请求上下文、声明式契约、异步数据库、缓存、订阅多路复用、韧性、健康探针、文件传输、审计存储与离线能力 |
| [路由分组、响应格式与错误/版本](engineering/routing-and-responses.md) | HTTP `@Get`/`@Post`、`@Group`、`Bindings.group`、双端一致响应信封、`BusinessError` 与 `@ApiVersion`/`@DeprecatedApi` |
| [数据库方言与适配器](engineering/database-adapters.md) | PostgreSQL、SQLite、MySQL/MariaDB 方言差异、迁移、目录校验与 `@DataSource` 多数据源路由 |
| [声明式业务开发](engineering/declarative.md) | `@RequireRole` / `@RateLimit` / `@Cacheable` / `@Transactional` / `@Audited` / `@Scheduled` 编译期包装 |
| [离线业务与运维](engineering/offline-operations.md) | 离线写队列、多设备版本冲突、Android Room/Keystore、WorkManager 后台提交、连接池重载与长稳验收 |
| [测试服务助手](engineering/testing.md) | `kotandem-test` 进程内测试服务、SSE/WebSocket 断言、内存仓储替身、录屏数据库与契约兼容性断言 |

## 5. 核心模块说明

- **构建与工具**：[kotandem-cli](../kotandem-cli/README.md) · [kotandem-gradle-plugin](../kotandem-gradle-plugin/README.md) · [kotandem-codegen](../kotandem-codegen/README.md)
- **核心与通信**：[kotandem-core](../kotandem-core/README.md) · [kotandem-contract](../kotandem-contract/README.md) · [kotandem-server](../kotandem-server/README.md) · [kotandem-client](../kotandem-client/README.md)
- **数据与存储**：[kotandem-data](../kotandem-data/README.md) · [kotandem-file](../kotandem-file/README.md)
- **离线与多端**：[kotandem-offline](../kotandem-offline/README.md) · [kotandem-offline-room](../kotandem-offline-room/README.md)
- **可观测性**：[kotandem-monitoring](../kotandem-monitoring/README.md)

## 6. 发布与部署

| 文档 | 内容 |
|---|---|
| [Maven 构件与 BOM](release/README.md) | 框架模块坐标、`kotandem-bom`、`maven-publish` 命令与未发布范围 |
| [原生发布包与部署指南](../deploy/README.md) | `build.sh package` 产物结构、动态库、`systemd` / `nginx` 示例、探针与回滚步骤 |
| [性能演进历史日志（归档）](engineering/archive/performance-history.md) | 第 1–36 轮调优实验与采样记录 |
