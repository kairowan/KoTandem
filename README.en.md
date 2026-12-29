<p align="center">
  <img src="docs/assets/hero.jpg" alt="KoTandem — Native Backend. Shared Kotlin. No JVM." width="88%" />
</p>

<h1 align="center">KoTandem</h1>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>

<p align="center">
  <a href="https://github.com/kairowan/KoTandem/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/kairowan/KoTandem/ci.yml?branch=main&style=flat-square&label=CI" alt="CI Status" /></a>
  <a href="https://kairowan.github.io/KoTandem/?lang=en"><img src="https://img.shields.io/badge/Docs-Tutorial%20Portal-0d9488?style=flat-square&logo=githubpages&logoColor=white" alt="Docs Portal" /></a>
  <a href="https://kairowan.github.io/KoTandem/debugger/?lang=en"><img src="https://img.shields.io/badge/Playground-Online%20Debugger-4f46e5?style=flat-square&logo=githubpages&logoColor=white" alt="Online Debugger" /></a>
  <a href="https://kairowan.github.io/KoTandem/initializer/?lang=en"><img src="https://img.shields.io/badge/Wizard-Project%20Initializer-6366f1?style=flat-square&logo=githubpages&logoColor=white" alt="Project Initializer" /></a>
  <img src="https://img.shields.io/badge/Kotlin-2.4.10-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.4.10" />
  <img src="https://img.shields.io/badge/Runtime-Kotlin%2FNative%20(Zero%20JVM)-0f766e?style=flat-square" alt="Zero JVM Backend" />
</p>

<p align="center">
  <strong>One shared Kotlin contract driving a zero-JVM native backend and multiplatform clients (Android · iOS · Native · Web)</strong><br/>
  Compile-time codegen · Zero runtime reflection · Strongly typed RPC / HTTP / WebSocket / SSE · Offline-first &amp; tri-database persistence
</p>

<p align="center">
  <a href="https://kairowan.github.io/KoTandem/docs/?lang=en">📖 Interactive Tutorials</a> ·
  <a href="https://kairowan.github.io/KoTandem/debugger/?lang=en">🧪 Online Debugger</a> ·
  <a href="https://kairowan.github.io/KoTandem/initializer/?lang=en">🚀 Project Initializer</a> ·
  <a href="https://kairowan.github.io/KoTandem/architecture/?lang=en">🗺️ Architecture Gallery</a> ·
  <a href="docs/benchmarks.md">⚡ Benchmarks</a>
</p>

---

## Key Highlights

- **Zero-JVM Native Server + Optional Rust Transport**: Powered by Kotlin/Native + Ktor CIO, compiling directly to standalone Linux / macOS native binaries (~25–35 MB RSS, millisecond cold start) with compile-time DI assembly, hot-reloadable config & connection pools, and health probes. The sample backend also ships an [optional multi-worker Rust transport](docs/guide/reference.md) (`KOTANDEM_RUST_WORKERS`, 1–4 workers, default 2) to close the gap with Go on throughput and tail latency. Projects generated with the local SDK can [opt into a prebuilt Rust runtime](docs/guide/reference.md#新工程的原生服务端运行库) on the Native server.
- **One Contract, Zero Reflection Across Every Platform**: Declare `@RpcMethod` / `@Get` / `@StreamMethod` interfaces, validation rules, API versions, and `BusinessError` once in `contract` — build-time generation produces typed client proxies, server route bindings, `contract.json` compatibility gates, OpenAPI 3.1 specs, and TypeScript / Swift SDKs.
- **Native Tri-Database Persistence & Redis**: Shared typed repositories and `@DataSource` read/write routing support PostgreSQL (async `libpq`, streaming, COPY, `LISTEN/NOTIFY`, Outbox/Inbox), SQLite 3, and MySQL 8 / MariaDB, paired with a native Kotlin/Native Redis driver for caching, distributed rate limiting, and cross-instance invalidation.
- **Mobile Offline-First & Background Sync Out of the Box**: Account-scoped `OfflineRepository`, ordered idempotent `OfflineWriteQueue`, batched Android `RoomLocalStore`, single-flight Refresh Token rotation, `WorkManager` crash recovery & foreground yielding, plus Apple Keychain / Linux Secret Service / Browser storage adapters.
- **One-Command Full-Stack Scaffolding**: Generate backend + shared contract + KMP offline library + shared Compose UI + Android & Xcode projects in one command, plus vertical feature slices (contract + Service / Repository / SQL + offline client + dual-end tests).

## KoTandem at a Glance

```kotlin
// 1. Shared contract (:contract): declare interface & policies once; compile-time codegen, zero reflection
interface ProductApi {
    @RpcMethod("v1.product.get")
    @ReadOnly
    suspend fun getProduct(id: String): ProductDto
}

// 2. Kotlin/Native backend (:server): standalone zero-JVM binary handling auth, idempotency & transactions
fun main(args: Array<String>) = kotandemApplication(args) {
    install { installGeneratedModules() }
    routes(authenticate = ::verifySession) { services ->
        bindProductApi { services[productKey] }
    }
}

// 3. KMP client (Android / iOS / Native / Web): suspend calls + automatic offline cache fallback
val product = productClient.cachedProduct(
    account = "alice",
    id = "sku-1",
    policy = FetchPolicy.NETWORK_FIRST,
)
```

<p align="center">
  <a href="https://kairowan.github.io/KoTandem/architecture/?lang=en">
    <img src="docs/architecture/01-architecture.svg" alt="KoTandem Overall Architecture" width="96%" />
  </a>
</p>

## Benchmark Snapshot

Same-host loopback keep-alive queries from our latest Round 33 benchmark (see **[Benchmarks](docs/benchmarks.md)** for full methodology, 4/8/64/128/256-concurrency results, and reproduction commands):

| Scenario & Implementation | Throughput (RPC/s) | P99 Latency (ms) | Peak / Post-run Memory (MB) | Context |
|---|---:|---:|---:|---|
| **Linux ARM64 · 4-worker PG query** — KoTandem (Rust transport) | **23,465** | **0.424** | **28.85** (VmHWM) | 4/4 rounds `< 1 ms` & `< 30 MB` (Go `pgx`: `26,680` / `0.335 ms` / `18.5 MB`) |
| **Linux ARM64 · 8-worker PG query** — KoTandem (Rust transport) | **26,619** | **0.970** | **26.73** (VmHWM) | CIO: `7,666` / `7.935 ms` / `41.3 MB`; Go `pgx`: `38,276` / `0.449 ms` / `18.5 MB` |
| **macOS M4 · 8-worker In-Memory** — KoTandem (Rust transport) | **34,124** | **0.534** | **23.49** (RSS) | **3.5×** Ktor JVM (`9,628` / `254 MB`), **6.6×** FastAPI (`5,204`); Go: `43,079` |
| **macOS M4 · 8-worker PG query** — KoTandem (Rust transport) | **20,685** (2-worker recheck 23,704) | **0.880** (recheck 0.630) | **33.70** (RSS) | **1.9×–2.2×** Ktor JVM (`10,682` / `280 MB`), **6×+** FastAPI (`3,356`); Go: `35,443` |

> [!NOTE]
> Reference Go / Java / Ktor JVM / FastAPI servers implement a minimal fixed-token single-endpoint query without KoTandem's full tracing, logging, and governance stack. Default release bundles continue to ship with Ktor CIO while the optional Rust transport matures.

## 30-Second Full-Stack Quickstart

Download the SDK archive and its checksum from [GitHub Releases](https://github.com/kairowan/KoTandem/releases). Verify and extract it, then run these commands from the SDK directory.

```sh
# 1. Scaffold backend + shared contract + KMP offline library + Compose Android & iOS apps
./kotandem init ../my-shop --package dev.example.shop --preset fullstack
cd ../my-shop

# 2. Generate a temporary token and launch the zero-JVM native server
export KOTANDEM_TOKEN="$(openssl rand -hex 16)"
./build.sh run
```

In a second terminal, probe the server or launch the mobile clients (see [Tutorial 01: Quickstart](docs/en/tutorials/01-quickstart.md) for Android Studio / Xcode and emulator setup):

```sh
curl http://127.0.0.1:18080/healthz   # Health endpoint
./build.sh run-android                # Launch Android sample (with emulator running)
./build.sh run-ios                    # Launch iOS sample (Apple Silicon Mac)
```

> Or open the [**Online Project Initializer**](https://kairowan.github.io/KoTandem/initializer/?lang=en) to preview presets and file trees visually, or run `./build.sh test && ./build.sh smoke` in this repository for an end-to-end smoke check.

## Interactive Tutorials & Documentation

Step-by-step tutorials, code walkthroughs, and browser tools are live at **[kairowan.github.io/KoTandem](https://kairowan.github.io/KoTandem/?lang=en)**:

| Chapter / Tool | What You Will Learn or Explore | Live Portal | Source |
|---|---|---|---|
| **Tutorial 01 · Quickstart** | Build & run a full-stack app (Native Backend + Android + iOS) in 5 minutes | [Read Online](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/01-quickstart.md&lang=en) | [01-quickstart.md](docs/en/tutorials/01-quickstart.md) |
| **Tutorial 02 · Shared Contract** | RPC, HTTP groups, zero-reflection validation, `BusinessError`, OpenAPI & SDKs | [Read Online](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/02-shared-contract.md&lang=en) | [02-shared-contract.md](docs/en/tutorials/02-shared-contract.md) |
| **Tutorial 03 · Data & Cache** | Tri-database persistence, explicit SQL migrations, streaming & native Redis | [Read Online](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/03-database-and-cache.md&lang=en) | [03-database-and-cache.md](docs/en/tutorials/03-database-and-cache.md) |
| **Tutorial 04 · Realtime Sync** | WebSocket / SSE subscriptions, cursor resume & partitioned `LISTEN/NOTIFY` | [Read Online](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/04-realtime-sync.md&lang=en) | [04-realtime-sync.md](docs/en/tutorials/04-realtime-sync.md) |
| **Tutorial 05 · Mobile Offline** | Batched Room queue, single-flight Refresh Token rotation & WorkManager recovery | [Read Online](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/05-mobile-offline.md&lang=en) | [05-mobile-offline.md](docs/en/tutorials/05-mobile-offline.md) |
| **Tutorial 06 · Production Ops** | Config preflight, hot-reloadable pools, observability & zero-JVM deployment | [Read Online](https://kairowan.github.io/KoTandem/docs/?doc=tutorials/06-production-ops.md&lang=en) | [06-production-ops.md](docs/en/tutorials/06-production-ops.md) |
| **Online Debugger** | Contract explorer, live RPC / HTTP / WebSocket testing & local diagnostics | [Open Debugger](https://kairowan.github.io/KoTandem/debugger/?lang=en) | [dev_console.py](tools/dev_console.py) |
| **Benchmarks** | Latest multi-language numbers (Go / Java / Ktor JVM / FastAPI) & repro steps | [Read Online](https://kairowan.github.io/KoTandem/docs/?doc=benchmarks.md&lang=en) | [benchmarks.md](docs/benchmarks.md) |
| **Reference Manual** | Full config schema, environment variables, CLI reference & release checks (zh-CN) | [Read Online](https://kairowan.github.io/KoTandem/docs/?doc=guide/reference.md&lang=en) | [reference.md](docs/guide/reference.md) |

## Module Architecture Overview

| Layer | Core Modules | Responsibility |
|---|---|---|
| **Contract & Protocol** | `kotandem-core` · `kotandem-contract` · `kotandem-rpc` · `kotandem-sync` | Shared contract metadata, codecs, validation, subscription protocol & context |
| **Native Server** | `kotandem-server` · `kotandem-config` · `kotandem-auth` · `kotandem-declarative` · `kotandem-scheduler` | Zero-JVM server runtime, config hot reload, auth, declarative interceptors & scheduler |
| **Data & Cache** | `kotandem-data` · `kotandem-data-postgres` · `kotandem-data-sqlite` · `kotandem-data-mysql` · `kotandem-cache` · `kotandem-cache-redis` · `kotandem-file` | Typed repositories, tri-database native drivers, Redis cache/rate-limit & resumable files |
| **Multiplatform & Offline** | `kotandem-client` · `kotandem-offline` · `kotandem-offline-room` | KMP client, offline cache/queue/cursor, platform keystores & Android Room |
| **Observability & Tooling** | `kotandem-monitoring` · `kotandem-monitoring-otlp` · `kotandem-audit` · `kotandem-test` · `kotandem-cli` · `kotandem-gradle-plugin` · `kotandem-codegen` | Logs/metrics/OTLP, audit trail, test helpers, CLI, Gradle plugin & codegen |

## Project Status & Further Reading

> [!NOTE]
> KoTandem is actively evolving: Linux x64, macOS ARM64, and Android API 35 emulators are covered by automated CI regression, with tagged native release bundles and Maven BOM publishing. Production rollout should still be validated with target-host load testing and physical mobile device checks. See **[Roadmap & Capability Maturity](docs/engineering/roadmap-status.md)**.

- **Docs Index**: [docs/README.md](docs/README.md) · **Benchmarks**: [docs/benchmarks.md](docs/benchmarks.md) · **CLI Manual**: [kotandem-cli/README.md](kotandem-cli/README.md) · **Samples Guide**: [samples/README.md](samples/README.md)
- **Architecture & Standards**: [Architecture Diagrams](docs/architecture/README.md) · [Engineering Specs](docs/engineering/README.md) · [Coding Standards](docs/engineering/coding.md)
- **Release & Deployment**: [Native Release & Deploy](deploy/README.md) · [GitHub Releases and SDK setup](docs/release/README.md)
