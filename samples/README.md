# KoTandem 接入示例（samples）

本目录包含一套完整的端到端业务样例，演示如何基于同一份共享契约构建 Kotlin/Native 后端、桌面原生 CLI 客户端以及可选 Android 客户端。框架模块绝不反向依赖这里的示例。

## 模块一览

| 模块 | 职责 | 目标平台 |
|---|---|---|
| [user-contract](user-contract) | 共享 DTO、请求模型、`UserApi` / `UserUpdates` / `AccountApi` / `SessionApi` 契约与兼容性基线（`contract.json`、`contract-runtime.json`） | 全部 KMP 目标（JVM / Native / iOS / JS） |
| [user-service](user-service) | 纯业务用例层（`UserService`），依赖业务契约与仓储端口，不直接依赖具体数据库驱动 | JVM / 服务端 Native |
| [backend](backend) | 正式后端装配入口：接入认证会话、内存/PostgreSQL/SQLite/MySQL 仓储、Redis 缓存与限流、实时订阅广播、OTLP 导出、健康探针与配置/连接池热重载 | 服务端 Native（`macosArm64` / `linuxX64` / `linuxArm64`）与 JVM 测试 |
| [user-client](user-client) | 共享客户端代理、离线资料仓储/写队列/同步逻辑，以及桌面 Native CLI 入口（支持离线模式与 macOS 钥匙串/Linux Secret Service） | 共享层支持全部客户端目标；CLI 入口面向桌面 Native |
| [android-client](android-client) | 可选 Android 业务封装（`AndroidProfiles`），接入 `kotandem-offline-room` 与 `user-client`，通过 `-PkoAndroid=true` 启用 | Android（API 23+） |

## 快速体验

在仓库根目录执行：

```sh
# 1. 运行 JVM 共享测试与契约兼容检查
./build.sh test

# 2. 构建并运行本机 Native 后端与客户端完整冒烟联调
./build.sh smoke

# 3. 验证临时 SQLite / PostgreSQL / Redis / 实时同步场景
python3 tools/test_backend_databases.py macosArm64
./build.sh postgres
./build.sh sync
./build.sh redis
```

详细手动调用命令、账号登录、离线写队列与多实例同步步骤见 [根项目 README](../README.md)。
