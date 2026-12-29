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
  <a href="https://kairowan.github.io/KoTandem/debugger/"><img src="https://img.shields.io/badge/Playground-Online%20Debugger-4f46e5?style=flat-square&logo=githubpages&logoColor=white" alt="Online Debugger" /></a>
  <a href="https://kairowan.github.io/KoTandem/initializer/"><img src="https://img.shields.io/badge/Wizard-Project%20Initializer-6366f1?style=flat-square&logo=githubpages&logoColor=white" alt="Project Initializer" /></a>
  <img src="https://img.shields.io/badge/Kotlin-2.4.10-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.4.10" />
  <img src="https://img.shields.io/badge/Runtime-Kotlin%2FNative%20(Zero%20JVM)-0f766e?style=flat-square" alt="Zero JVM Backend" />
</p>

<p align="center">
  <strong>一份 Kotlin 共享契约，同时驱动无 JVM 原生后端与全平台客户端（Android · iOS · Native · Web）</strong><br/>
  编译期代码生成 · 零运行时反射 · 强类型 RPC / HTTP / WebSocket / SSE · 离线优先与三库持久化
</p>

<p align="center">
  <a href="https://kairowan.github.io/KoTandem/docs/">📖 分步实战教程</a> ·
  <a href="https://kairowan.github.io/KoTandem/debugger/">🧪 在线调试台</a> ·
  <a href="https://kairowan.github.io/KoTandem/initializer/">🚀 全栈初始化向导</a> ·
  <a href="https://kairowan.github.io/KoTandem/architecture/">🗺️ 矢量架构图册</a> ·
  <a href="docs/benchmarks.md">⚡ 性能基准</a>
</p>

---

## 核心亮点

- **无 JVM 原生服务端 + 可选 Rust 传输**：基于 Kotlin/Native + Ktor CIO 直接编译为 Linux / macOS 独立原生二进制，约 25–35 MB 内存占用、毫秒级冷启动，内置静态 DI 装配、配置/连接池热重载与健康探针；样例后端已提供[可选 Rust 多线程传输](docs/guide/reference.md)（`KOTANDEM_RUST_WORKERS`，支持 1–4 线程，默认 2），进一步拉近与 Go 的底层吞吐和尾延迟。本地 SDK 生成的工程可[按需链接预编译 Rust 运行库](docs/guide/reference.md#新工程的原生服务端运行库)，默认不引入 Rust。
- **一份契约，编译期零反射贯通全端**：在 `contract` 模块定义一次 `@RpcMethod` / `@Get` / `@StreamMethod` 接口、校验约束、API 版本与 `BusinessError`，构建期自动生成强类型客户端代理、服务端路由绑定、`contract.json` 兼容门禁、OpenAPI 3.1 规范及 TypeScript / Swift SDK。
- **原生三库持久化与 Redis**：共享类型化仓储与 `@DataSource` 读写路由支持 PostgreSQL（异步 `libpq`、流式查询、COPY、`LISTEN/NOTIFY`、Outbox/Inbox）、SQLite 3 与 MySQL 8 / MariaDB，搭配原生 Redis 缓存、分布式限流与跨实例失效。
- **移动端离线优先 & 开箱后台同步**：提供账户隔离的 `OfflineRepository`、有序幂等 `OfflineWriteQueue`、批量化 Android `RoomLocalStore`、Refresh Token 单飞自动轮换、`WorkManager` 崩溃恢复与前台礼让，以及 Apple Keychain / Linux Secret Service / 浏览器存储适配。
- **全栈一键脚手架**：一条命令创建原生后端 + 共享契约 + KMP 离线库 + 共享 Compose UI + Android / Xcode 工程，并支持一键生成完整垂直业务切片（契约 + Service / Repository / SQL + 离线客户端 + 双端测试）。

## 一眼看懂 KoTandem

```kotlin
// 1. 共享契约（:contract）：声明一次接口与策略，编译期自动生成双端代码，零运行时反射
interface ProductApi {
    @RpcMethod("v1.product.get")
    @ReadOnly
    suspend fun getProduct(id: String): ProductDto
}

// 2. Kotlin/Native 后端（:server）：无 JVM 独立二进制，内置鉴权、幂等、事务与热重载
fun main(args: Array<String>) = kotandemApplication(args) {
    install { installGeneratedModules() }
    routes(authenticate = ::verifySession) { services ->
        bindProductApi { services[productKey] }
    }
}

// 3. KMP 客户端（Android / iOS / Native / Web）：挂起函数直调 + 断网自动回退本地缓存
val product = productClient.cachedProduct(
    account = "alice",
    id = "sku-1",
    policy = FetchPolicy.NETWORK_FIRST,
)
```

<p align="center">
  <a href="https://kairowan.github.io/KoTandem/architecture/">
    <img src="docs/architecture/01-architecture.svg" alt="KoTandem 总体架构图" width="96%" />
  </a>
</p>

## 实测性能速览

在同机回环 8 并发长连接查询下（最新第 33 轮基准，完整测试口径、4/8/64/128/256 并发数据与复现命令见 **[性能基准与对比](docs/benchmarks.md)**）：

| 场景与实现 | 吞吐 (RPC/s) | P99 延迟 (ms) | 峰值 / 测后内存 (MB) | 说明 |
|---|---:|---:|---:|---|
| **Linux ARM64 · 4 并发 PG 查询** — KoTandem（Rust 传输） | **23,465** | **0.424** | **28.85** (VmHWM) | 4/4 轮达标 `< 1 ms` & `< 30 MB`（同批 Go `pgx` 为 `26,680` / `0.335 ms` / `18.5 MB`） |
| **Linux ARM64 · 8 并发 PG 查询** — KoTandem（Rust 传输） | **26,619** | **0.970** | **26.73** (VmHWM) | 同批 CIO 为 `7,666` / `7.935 ms` / `41.3 MB`；Go `pgx` 为 `38,276` / `0.449 ms` / `18.5 MB` |
| **macOS M4 · 8 并发内存查询** — KoTandem（Rust 传输） | **34,124** | **0.534** | **23.49** (RSS) | **3.5×** 于 Ktor JVM（`9,628` / `254 MB`）、**6.6×** 于 FastAPI（`5,204`）；Go 为 `43,079` |
| **macOS M4 · 8 并发 PG 查询** — KoTandem（Rust 传输） | **20,685**（2 线程复测 23,704） | **0.880**（复测 0.630） | **33.70** (RSS) | **1.9×–2.2×** 于 Ktor JVM（`10,682` / `280 MB`）、**6×+** 于 FastAPI（`3,356`）；Go 为 `35,443` |

> [!NOTE]
> 上表为同机回环短测结果；Go / Java / Ktor JVM / FastAPI 参考服务仅实现固定令牌单接口查询，不含 KoTandem 的完整治理、追踪与监控链路。默认发布包沿用 Ktor CIO，Rust 传输目前作为样例后端的可选传输演进。

## 30 秒体验全栈工程

从 [GitHub Releases](https://github.com/kairowan/KoTandem/releases) 下载 SDK 压缩包和校验文件，校验并解压后，在 SDK 根目录执行以下命令。

```sh
# 1. 一键生成后端 + 共享契约 + KMP 离线库 + Compose Android & iOS 工程
./kotandem init ../my-shop --package dev.example.shop --preset fullstack
cd ../my-shop

# 2. 生成临时令牌并启动无 JVM 原生后端
export KOTANDEM_TOKEN="$(openssl rand -hex 16)"
./build.sh run
```

在另一个终端验证服务端，或直接启动移动端示例（环境要求、Android Studio / Xcode 与模拟器配置详见 [教程 01：快速上手](docs/tutorials/01-quickstart.md)）：

```sh
curl http://127.0.0.1:18080/healthz   # 服务端健康探针
./build.sh run-android                # 启动 Android 示例（需已启动模拟器）
./build.sh run-ios                    # 启动 iOS 示例（Apple Silicon Mac）
```

> 也可以直接打开 [**在线初始化向导**](https://kairowan.github.io/KoTandem/initializer/) 可视化挑选预设、数据库与移动端宿主，或在仓库根目录运行 `./build.sh test && ./build.sh smoke` 跑通端到端冒烟验收。

## 教程、在线门户与文档导航

完整教程、代码讲解与交互式工具部署在 **[kairowan.github.io/KoTandem](https://kairowan.github.io/KoTandem/)**：

| 章节 / 入口 | 内容与体验 | 在线阅读 | 仓库源码 |
|---|---|---|---|
| **教程 01 · 快速上手** | 5 分钟跑通全栈应用（原生后端 + Android + iOS） | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/01-quickstart.md) | [01-quickstart.md](docs/tutorials/01-quickstart.md) |
| **教程 02 · 共享契约** | RPC、HTTP 分组、零反射校验、`BusinessError`、OpenAPI 与 SDK | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/02-shared-contract.md) | [02-shared-contract.md](docs/tutorials/02-shared-contract.md) |
| **教程 03 · 数据与缓存** | 三库持久化、显式 SQL 迁移、流式查询与原生 Redis | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/03-database-and-cache.md) | [03-database-and-cache.md](docs/tutorials/03-database-and-cache.md) |
| **教程 04 · 实时同步** | WebSocket / SSE 订阅、游标续传与多实例分区通知 | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/04-realtime-sync.md) | [04-realtime-sync.md](docs/tutorials/04-realtime-sync.md) |
| **教程 05 · 移动离线** | Room 批量队列、Refresh Token 单飞轮换与 WorkManager 恢复 | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/05-mobile-offline.md) | [05-mobile-offline.md](docs/tutorials/05-mobile-offline.md) |
| **教程 06 · 生产运维** | 配置预检、连接池热重载、可观测性与无 JVM 单文件部署 | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/06-production-ops.md) | [06-production-ops.md](docs/tutorials/06-production-ops.md) |
| **在线调试台** | 契约浏览器、RPC / HTTP / WebSocket 调试与本地队列诊断 | [打开调试台](https://kairowan.github.io/KoTandem/debugger/) | [dev_console.py](tools/dev_console.py) |
| **性能基准报告** | 最新多语言对比（Go / Java / Ktor JVM / FastAPI）、高并发稳态与复现 | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=benchmarks.md) | [benchmarks.md](docs/benchmarks.md) |
| **技术参考手册** | 全部配置项、环境变量、CLI 细节、数据库与验收命令 | [在线阅读](https://kairowan.github.io/KoTandem/docs/?doc=guide/reference.md) | [reference.md](docs/guide/reference.md) |

## 模块架构一览

| 层级 | 核心模块 | 职责 |
|---|---|---|
| **契约与协议** | `kotandem-core` · `kotandem-contract` · `kotandem-rpc` · `kotandem-sync` | 共享契约模型、响应编解码、零反射校验、订阅协议与上下文 |
| **原生服务端** | `kotandem-server` · `kotandem-config` · `kotandem-auth` · `kotandem-declarative` · `kotandem-scheduler` | 无 JVM 原生运行时、配置热重载、鉴权、声明式包装与调度 |
| **数据与缓存** | `kotandem-data` · `kotandem-data-postgres` · `kotandem-data-sqlite` · `kotandem-data-mysql` · `kotandem-cache` · `kotandem-cache-redis` · `kotandem-file` | 类型化仓储、三库原生驱动、Redis 缓存/限流与断点续传 |
| **多端与离线** | `kotandem-client` · `kotandem-offline` · `kotandem-offline-room` | KMP 客户端、离线缓存/写队列/游标、平台钥匙串与 Android Room |
| **观测与工程** | `kotandem-monitoring` · `kotandem-monitoring-otlp` · `kotandem-audit` · `kotandem-test` · `kotandem-cli` · `kotandem-gradle-plugin` · `kotandem-codegen` | 日志/指标/OTLP、审计、测试助手、CLI、Gradle 插件与代码生成 |

## 项目状态与延伸阅读

> [!NOTE]
> KoTandem 处于持续演进阶段：Linux x64、macOS ARM64 与 Android API 35 模拟器已接入自动化 CI 回归，支持三平台原生发布包与 Maven BOM；生产上线前仍需结合目标物理机压测与移动端真机验收。详见 **[路线图与能力成熟度](docs/engineering/roadmap-status.md)**。

- **文档总目录**：[docs/README.md](docs/README.md) · **性能基准**：[docs/benchmarks.md](docs/benchmarks.md) · **CLI 手册**：[kotandem-cli/README.md](kotandem-cli/README.md) · **接入样例**：[samples/README.md](samples/README.md)
- **架构与规范**：[矢量架构图册](docs/architecture/README.md) · [工程架构规范](docs/engineering/README.md) · [强制代码与分包规范](docs/engineering/coding.md)
- **发布与部署**：[原生发布包与部署](deploy/README.md) · [GitHub Releases 与 SDK 安装](docs/release/README.md)
