<p align="center">
  <img src="docs/assets/hero.jpg" alt="KoTandem — Native Backend. Shared Kotlin. No JVM." width="88%" />
</p>

<h1 align="center">KoTandem</h1>

<p align="center">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <a href="https://github.com/kairowan/KoTandem/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/kairowan/KoTandem/ci.yml?branch=main&style=flat-square&label=CI" alt="CI Status" /></a>
  <a href="https://kairowan.github.io/KoTandem/"><img src="https://img.shields.io/badge/Docs-Tutorial%20Portal-0d9488?style=flat-square&logo=githubpages&logoColor=white" alt="Docs Portal" /></a>
  <a href="https://kairowan.github.io/KoTandem/debugger/"><img src="https://img.shields.io/badge/Playground-Online%20Debugger-4f46e5?style=flat-square" alt="Online Debugger" /></a>
  <a href="https://kairowan.github.io/KoTandem/initializer/"><img src="https://img.shields.io/badge/Wizard-Project%20Initializer-6366f1?style=flat-square" alt="Project Initializer" /></a>
  <img src="https://img.shields.io/badge/Kotlin-2.4.10-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.4.10" />
  <img src="https://img.shields.io/badge/Runtime-Kotlin%2FNative%20(Zero%20JVM)-0f766e?style=flat-square" alt="Zero JVM Backend" />
</p>

<p align="center">
  <strong>一份 Kotlin 共享契约，同时驱动无 JVM 原生后端与全平台客户端（Android · iOS · Native · Web）</strong><br/>
  编译期代码生成 · 零运行时反射 · 强类型 RPC/HTTP/WebSocket/SSE · 离线优先与三库持久化
</p>

<p align="center">
  <a href="https://kairowan.github.io/KoTandem/docs/">📖 分步实战教程</a> ·
  <a href="https://kairowan.github.io/KoTandem/debugger/">🧪 在线调试台 &amp; 契约浏览器</a> ·
  <a href="https://kairowan.github.io/KoTandem/initializer/">🚀 全栈项目初始化向导</a> ·
  <a href="https://kairowan.github.io/KoTandem/architecture/">🗺️ 14 页矢量架构图册</a>
</p>

---

## 核心亮点

- **无 JVM 原生服务端**：基于 Kotlin/Native + Ktor CIO，直接编译为 Linux / macOS 独立原生可执行程序，极低内存占用、秒级冷启动，内置静态模块装配、连接池与配置热重载及健康探针。
- **一份契约，编译期零反射贯通双端**：在 `contract` 模块定义一次 `@RpcMethod` / `@Get` / `@StreamMethod` 接口、校验约束与 `BusinessError`，构建时自动生成客户端代理、服务端路由绑定、`contract.json` 兼容门禁、OpenAPI 3.1 及 TypeScript / Swift SDK。
- **原生三库持久化与 Redis**：共享类型化仓储支持 PostgreSQL（异步 `libpq`、流式查询、COPY、LISTEN/NOTIFY、Outbox/Inbox）、SQLite 3 与 MySQL/MariaDB，搭配原生 Redis 缓存、共享限流与跨实例失效。
- **移动端离线优先 & 开箱后台同步**：提供账户隔离的 `OfflineRepository`、有序幂等 `OfflineWriteQueue`、批量化 `RoomLocalStore`、Refresh Token 单飞自动轮换、Android `WorkManager` 崩溃恢复与前台礼让，以及 Apple Keychain / Linux Secret Service / 浏览器存储适配。
- **全栈一键脚手架**：一条命令同时生成后端 + 共享契约 + KMP 离线库 + Android App + iOS SwiftUI 壳，并支持一条命令生成全栈业务切片（契约 + Service/Repository/SQL + 客户端 + 双端测试）。

## 一眼看懂 KoTandem

```kotlin
// 1. 共享契约（contract）：写一次接口与策略，编译期自动生成双端代码，零反射
interface ProductApi {
    @RpcMethod("v1.product.get")
    @ReadOnly
    suspend fun getProduct(id: String): ProductDto
}

// 2. Kotlin/Native 后端（server）：编译为无 JVM 原生二进制，独立完成鉴权、幂等与事务
fun main(args: Array<String>) = kotandemApplication(args) {
    install { installGeneratedModules() }
    routes(authenticate = ::verifySession) { services ->
        bindProductApi { services[productKey] }
    }
}

// 3. KMP 客户端（Android / iOS / Native / Web）：挂起函数直调 + 断网自动回退本地缓存
val product = productClient.cachedProduct(account = "alice", id = "sku-1", policy = FetchPolicy.NETWORK_FIRST)
```

<p align="center">
  <a href="https://kairowan.github.io/KoTandem/architecture/">
    <img src="docs/architecture/01-architecture.svg" alt="KoTandem 总体架构图" width="94%" />
  </a>
</p>

## 30 秒体验全栈脚手架

```sh
# 1. 一条命令生成：共享契约 + 原生 SQLite 后端 + KMP 离线库 + Android App + iOS SwiftUI 壳
./kotandem init ../my-shop --package dev.example.shop --preset fullstack
cd ../my-shop

# 2. 一条命令生成完整业务切片（契约 + Service/Entity/Repository/SQL + 离线客户端 + 双端测试）
../KoTandem/kotandem generate feature product --full

# 3. 分别构建原生后端、Android 调试 APK 与 iOS XCFramework
./build.sh              # 原生服务端 server.kexe + 契约兼容检查 + KMP 客户端单测
./build.sh android      # 打包 Android 调试 APK（需 Android SDK）
./build.sh xcframework  # 在 macOS 上导出 XCFramework 供 Xcode / SwiftUI 接入
```

> 也可以直接打开 [**在线初始化向导**](https://kairowan.github.io/KoTandem/initializer/) 可视化勾选预设、数据库和移动端宿主并实时预览文件树；或在仓库根目录运行 `./build.sh test && ./build.sh smoke` 跑通内置端到端冒烟验收。

## 交互式教程与在线门户

所有详细教程、代码讲解、配置参考与在线工具均已部署至 **[kairowan.github.io/KoTandem](https://kairowan.github.io/KoTandem/)**：

| 章节 / 入口 | 你将学到或体验到 | 在线阅读 | 仓库源码 |
|---|---|---|---|
| **教程 01 · 快速上手** | 5 分钟跑通全栈应用（后端 + Android + iOS） | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/01-quickstart.md) | [01-quickstart.md](docs/tutorials/01-quickstart.md) |
| **教程 02 · 共享契约** | RPC、HTTP 分组、零反射校验、业务错误与 OpenAPI/SDK | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/02-shared-contract.md) | [02-shared-contract.md](docs/tutorials/02-shared-contract.md) |
| **教程 03 · 数据与缓存** | 三库持久化、显式 SQL 迁移、流式查询与原生 Redis | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/03-database-and-cache.md) | [03-database-and-cache.md](docs/tutorials/03-database-and-cache.md) |
| **教程 04 · 实时同步** | WebSocket / SSE 订阅、游标续传与多实例分区通知 | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/04-realtime-sync.md) | [04-realtime-sync.md](docs/tutorials/04-realtime-sync.md) |
| **教程 05 · 移动离线** | Room 批量队列、Refresh Token 单飞轮换与 WorkManager 恢复 | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/05-mobile-offline.md) | [05-mobile-offline.md](docs/tutorials/05-mobile-offline.md) |
| **教程 06 · 生产运维** | 配置预检、连接池热重载、可观测性与无 JVM 单文件部署 | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/06-production-ops.md) | [06-production-ops.md](docs/tutorials/06-production-ops.md) |
| **在线调试台** | 契约浏览器、RPC/HTTP/WebSocket 调试与日志/队列诊断 | [打开调试台](https://kairowan.github.io/KoTandem/debugger/) | [dev_console.py](tools/dev_console.py) |
| **完整参考手册** | 全部配置项、环境变量、CLI 细节、数据库与发布验收命令 | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=guide/reference.md) | [reference.md](docs/guide/reference.md) |

## 模块架构一览

| 层级 | 核心模块 | 说明 |
|---|---|---|
| **契约与协议** | `kotandem-core` · `kotandem-contract` · `kotandem-rpc` · `kotandem-sync` | 共享契约模型、响应编解码、校验、订阅协议与上下文 |
| **原生服务端** | `kotandem-server` · `kotandem-config` · `kotandem-auth` · `kotandem-declarative` · `kotandem-scheduler` | 无 JVM 原生运行时、配置热重载、鉴权、声明式拦截与调度 |
| **数据与缓存** | `kotandem-data` · `kotandem-data-postgres` · `kotandem-data-sqlite` · `kotandem-data-mysql` · `kotandem-cache` · `kotandem-cache-redis` · `kotandem-file` | 类型化仓储、三库原生驱动、Redis 缓存/限流与断点续传 |
| **多端与离线** | `kotandem-client` · `kotandem-offline` · `kotandem-offline-room` | KMP 客户端、离线缓存/写队列/游标、平台钥匙串与 Android Room |
| **观测与工程** | `kotandem-monitoring` · `kotandem-monitoring-otlp` · `kotandem-audit` · `kotandem-test` · `kotandem-cli` · `kotandem-gradle-plugin` · `kotandem-codegen` | 日志/指标/OTLP、审计、测试助手、CLI、Gradle 插件与代码生成 |

## 项目状态与进一步阅读

> [!NOTE]
> KoTandem 处于持续演进阶段：Linux x64、macOS ARM64 与 Android Room 已接入自动化回归，支持标签构建三平台原生发布包与本地/暂存 Maven BOM；真实生产上线仍需结合目标环境完成压测与移动端真机验收。详细进展见 **[路线图实现状态](docs/engineering/roadmap-status.md)**。

- **文档总目录**：[docs/README.md](docs/README.md) · **CLI 手册**：[kotandem-cli/README.md](kotandem-cli/README.md) · **接入样例**：[samples/README.md](samples/README.md)
- **架构与规范**：[目标架构图册](docs/architecture/README.md) · [工程架构规范](docs/engineering/README.md) · [强制代码与分包规范](docs/engineering/coding.md)
- **发布与部署**：[原生发布包与部署](deploy/README.md) · [Maven 构件与 BOM](docs/release/README.md)
