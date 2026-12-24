# KoTandem 文档中心

本目录汇集 KoTandem 的目标架构、工程规范、框架能力说明、发布指南与路线图状态。阅读前请注意区分**长期架构规划**与**当前已验证实现**。

## 1. 实战教程（推荐按顺序阅读）

| 章节 | 内容 |
|---|---|
| [教程 01：5 分钟跑通全栈应用](tutorials/01-quickstart.md) | 一次性创建原生后端 + KMP 共享库 + Android App + iOS SwiftUI 壳并完成首次调用 |
| [教程 02：只写一份契约](tutorials/02-shared-contract.md) | `@RpcMethod`、HTTP `@Group`/`@Get`、零反射校验、`BusinessError`、契约门禁与 OpenAPI/SDK |
| [教程 03：三库持久化与 Redis](tutorials/03-database-and-cache.md) | `@Entity`/`@Repository`、显式 SQL 迁移、异步流式查询与原生 Redis 跨实例失效 |
| [教程 04：实时订阅与多实例同步](tutorials/04-realtime-sync.md) | `@StreamMethod`、WebSocket/SSE 协议、游标续传、ACK 背压与 PostgreSQL 分区通知 |
| [教程 05：移动端离线优先与自动续期](tutorials/05-mobile-offline.md) | `OfflineRepository`、`OfflineWriteQueue`、Room 批量查询、Refresh Token 单飞轮换与 WorkManager 恢复 |
| [教程 06：可观测性与无 JVM 原生部署](tutorials/06-production-ops.md) | 配置预检、连接池热重载、结构化日志/OTLP、诊断台与单二进制原生发布 |

## 2. 总览与参考手册

| 文档 | 内容 |
|---|---|
| [根项目 README](../README.md) | 项目定位、核心亮点、30 秒全栈起步与在线门户入口 |
| [完整技术参考手册](guide/reference.md) | 全部配置项、环境变量、手动命令演练、数据库/Redis/账号/协议扩展与验收命令 |
| [KoTandem CLI](../kotandem-cli/README.md) | 脚手架预设（`minimal` / `backend` / `kmp-mobile` / `fullstack`）、代码生成、离线诊断、OpenAPI 与 TS/Swift SDK |
| [接入示例导览](../samples/README.md) | `user-contract`、`user-service`、`backend`、`user-client`、`android-client` 五个样例模块说明 |
| [路线图实现状态](engineering/roadmap-status.md) | 六阶段能力落地进展、实测范围与待验收清单 |

## 2. 架构与工程规范

| 文档 | 内容 |
|---|---|
| [目标架构图册](architecture/README.md) | 总体架构、核心依赖、能力地图、调用时序、部署拓扑与设计取舍（附 SVG/PNG/PDF） |
| [工程架构与分层规范](engineering/README.md) | 模块依赖方向、作用域与插件生命周期、单编译/全量编译、产物与日志采集（附六页图册） |
| [强制代码与分包规范](engineering/coding.md) | KDoc 格式、可见性、包路径映射、编码要求与 Gradle 自动检查规则 |
| [独立工程验证示例](../examples/engineering/README.md) | 四模块最小工程的构建期生成与插件生命周期演示 |

## 3. 框架专题指南

| 文档 | 内容 |
|---|---|
| [框架通用能力](engineering/framework-capabilities.md) | 请求上下文、声明式契约、异步数据库、缓存、订阅多路复用、韧性、健康探针、文件传输、离线与导出 |
| [路由分组与响应格式](engineering/routing-and-responses.md) | HTTP `@Get`/`@Post`、`@Group`、参数绑定、`Bindings.group` 与双端一致响应信封 |
| [业务错误](engineering/business-errors.md) | `BusinessError` / `BusinessFailure` 定义、注册校验与跨传输传播 |
| [API 生命周期](engineering/api-lifecycle.md) | API 版本、废弃元数据、契约清单与 OpenAPI / SDK 透出 |
| [数据库方言与适配器](engineering/database-adapters.md) | PostgreSQL、SQLite、MySQL/MariaDB 方言差异、迁移、目录校验与 `@DataSource` 多数据源路由 |
| [声明式业务开发](engineering/declarative.md) | `@RequireRole` / `@RateLimit` / `@Cacheable` / `@Transactional` / `@Audited` / `@Scheduled` 编译期包装 |
| [文件审计存储](engineering/audit-storage.md) | `AuditLog` 与 `FileAuditSink` 的白名单字段与单备份轮转 |
| [离线业务与运维](engineering/offline-operations.md) | 离线写队列、多设备版本冲突、Android Room/Keystore、前台同步与 WorkManager 后台提交、连接池重载、消息归档与控制台 |
| [测试服务助手](engineering/testing.md) | `kotandem-test` 进程内测试服务、身份、SSE/WebSocket 断言与三库仓储兼容性套件 |

## 4. 模块专题说明

- 构建与工具：[kotandem-cli](../kotandem-cli/README.md) · [kotandem-gradle-plugin](../kotandem-gradle-plugin/README.md) · [kotandem-codegen](../kotandem-codegen/README.md)
- 核心与通信：[kotandem-core](../kotandem-core/README.md) · [kotandem-contract](../kotandem-contract/README.md) · [kotandem-server](../kotandem-server/README.md) · [kotandem-client](../kotandem-client/README.md)
- 数据与存储：[kotandem-data](../kotandem-data/README.md) · [kotandem-file](../kotandem-file/README.md)
- 离线与多端：[kotandem-offline](../kotandem-offline/README.md) · [kotandem-offline-room](../kotandem-offline-room/README.md)
- 可观测性：[kotandem-monitoring](../kotandem-monitoring/README.md)

## 5. 发布与部署

| 文档 | 内容 |
|---|---|
| [Maven 构件与 BOM](release/README.md) | 框架模块坐标、`kotandem-bom`、`maven-publish` 命令与未发布范围 |
| [原生发布包与部署指南](../deploy/README.md) | `build.sh package` 产物结构、动态库、`systemd` / `nginx` 示例、探针与回滚步骤 |
