# kotandem-cli

可直接使用 [GitHub Releases SDK](../docs/release/README.md) 中的预编译 CLI 和框架制品。以下源码构建步骤用于框架开发。

KoTandem 的命令行工程工具，负责独立项目初始化、业务切片/仓储/迁移生成、离线健康诊断、契约预览，以及 OpenAPI 3.1 与 TypeScript / Swift 客户端 SDK 生成。

CLI 仅在开发机与 CI 上使用 JVM（JDK 17+）运行，不进入任何运行时或原生服务端依赖。项目初始化核心已抽离为纯规格规划接口（[ProjectSpec.kt](src/main/kotlin/io/kotandem/cli/project/ProjectSpec.kt) 与 [ProjectGenerator.kt](src/main/kotlin/io/kotandem/cli/project/ProjectGenerator.kt)），便于 CLI、Web 向导与后续 IDE 插件复用同一套模板。

## 快速运行

在仓库根目录直接调用包装脚本 [kotandem](../kotandem)（仅在源码或配置变更时自动重建分发包）：

```sh
./kotandem --version
./kotandem --help
```

也可在任意目录配置别名使用：

```sh
alias kotandem="/path/to/KoTandem/kotandem"
```

## 命令一览

| 命令 | 用途 |
|---|---|
| `kotandem init DIR [options]` | 创建独立 Gradle 工程（支持最小原生、数据库后端、KMP 共享库、以及一次生成后端 + 共享 Compose UI + Android App + iOS Xcode 工程的 `fullstack` 预设） |
| `kotandem generate feature NAME [--http] [--full]` | 生成共享 `Api` / `Dto`、服务端实现并自动写入 RPC、装配与路由接线；`--http` 生成 HTTP 路由；`--full` 一次补齐实体/仓储、接入仓储接口的服务端 CRUD 实现、SQL 建表迁移、KMP 客户端门面与测试 |
| `kotandem generate repository NAME` | 在服务端持久化包生成 `@Entity` 与 `@Repository` 接口并补齐 `kotandem-data` 依赖 |
| `kotandem generate offline NAME` | 在 KMP `:client` 模块为现有功能生成包含 `OfflineRepository` 与 `OfflineWriteQueue` 的离线客户端门面及单测 |
| `kotandem generate test NAME` | 为现有功能生成服务端与 KMP 客户端单元测试骨架 |
| `kotandem migration create NAME` | 追加下一个三位连续编号的 `BEGIN; ... COMMIT;` 事务 SQL 脚本 |
| `kotandem migration status [--json] [--connect]` | 离线列出迁移版本、字节数、语句数、SHA-256 与连续性（`--connect` 仅检查配置存在性并明确报告 `SKIP`） |
| `kotandem migration preview [VERSION\|NAME] [--json] [--sql]` | 只读检查迁移事务包络与危险语句警告（`DROP` / `TRUNCATE` / 无 `WHERE` 的 `DELETE`/`UPDATE`） |
| `kotandem inspect SELECTOR [--json] [--contract FILE]` | 按路由、API 名或方法名预览 `contract.json` 策略、参数、约束与可达 DTO |
| `kotandem contract check\|update` | 在快速 JVM 路径上执行契约兼容检查（`check`）或同步最新清单回 `contract.json` 基线（`update`） |
| `kotandem openapi [--contract FILE] [--out FILE] [--check]` | 校验契约清单并生成或比对 OpenAPI 3.1.0 文档 |
| `kotandem sdk --language typescript\|swift --out DIR [--contract FILE] [--check] [--force]` | 生成 TypeScript（fetch + SSE/WebSocket）或 Swift（URLSession + SSE/WebSocket）客户端 |
| `kotandem doctor [--database] [--json]` | 离线检查 SDK、Java、Gradle Wrapper、工程结构、配置键与凭证占位符、SQL 编号和契约基线 |
| `kotandem dev [--fast] [--run [--watch]] [--once] [--target TARGET] [--task TASK]` | 委托 Gradle Wrapper（默认开启配置缓存）执行单轮或 `--continuous` 构建；`--fast` 走 JVM 极速编译与双端单测循环，`--run` 在 JVM 上秒级启动开发态本地后端（加 `--watch` 保存自动增量编译并热重启），均不触发原生链接 |

## 复用和补齐生成的功能

在工程根目录运行 `kotandem generate feature product --full`。已有基础版 `product` 时，保留原来的 `--http` 选项，CLI 只会替换与当前基础模板完全一致的服务和测试。再次执行相同命令会复用已有文件和迁移编号。手动修改过的文件与目标内容冲突时，整次生成在写入前停止。`migration create` 仍拒绝同名迁移。

默认只公开 `getProduct`。内存仓储初始为空，服务端测试演示如何保存和删除记录。接入数据库前需要审核并执行 SQL，再向 `ProductService` 注入 `GeneratedProductRepository(database)`。KMP 项目可以用 `./build.sh fast` 运行生成的测试。

## `init` 预设与参数组合

```sh
# 1. 最小原生演示工程（contract + Native server + Native CLI client，单根 build.gradle.kts）
./kotandem init ../hello-world --package dev.example.hello

# 2. 一次性生成全栈移动 + 后端工程（contract + Native SQLite server + KMP 离线共享库 + 共享 Compose UI + Android App + iOS Xcode 工程）
./kotandem init ../shop-app --package dev.example.shop --preset fullstack

# 3. 生成 KMP 移动工程，默认包含 Android 与 iOS
./kotandem init ../mobile-app --package dev.example.mobile --preset kmp-mobile

# 仅生成共享客户端库和后端
./kotandem init ../sdk-app --client kmp-shared --db sqlite --offline

# 4. 后台数据库工程（支持 sqlite / postgres / mysql）
./kotandem init ../service-app --package dev.example.service --preset backend --db postgres

# 5. Maven/BOM 依赖模式 + 仅预览文件清单与 JSON 输出（不写磁盘）
./kotandem init ../cloud-app --preset fullstack --sdk-mode maven --sdk-version 0.0.1 --dry-run --json
```

| 预设 (`--preset`) | 默认 `--client` | 默认 `--db` | 默认 `--offline` | 移动端宿主 (`--android-app` / `--ios-app`) | 构建布局 |
|---|---|---|---|---|---|
| `minimal`（默认） | `native-cli` | `none` | `false` | 无 | 经典单根 `build.gradle.kts` |
| `backend` | `native-cli` | `sqlite` | `false` | 无 | 分模块 `build.gradle.kts` + `kotandem.yaml` |
| `kmp-mobile` | `kmp-shared` | `sqlite` | `true` | 共享 `:mobile` 的 Android 与 iOS 应用 | 分模块 `build.gradle.kts` + `kotandem.yaml` + XCFramework |
| `fullstack` | `kmp-shared` | `sqlite` | `true` | 共享 `:mobile` 的 Android 与 iOS 应用 | 分模块全栈布局，支持 `./build.sh run-android` 和 `./build.sh run-ios` |

显式传入 `--client`、`--db`、`--offline`、`--android-app`、`--ios-app`、`--sdk-mode`、`--sdk-version`、`--maven-repo` 会覆盖预设默认值。其中 `--offline`、`--android-app`、`--ios-app` 需配合 `kmp-shared` 使用，`--maven-repo` 需配合 `--sdk-mode maven` 使用。

## 运行 Android 与 iOS

`--preset kmp-mobile` 和 `--preset fullstack` 默认生成两端。显式指定 `--android-app` 或 `--ios-app` 可只生成对应平台。`--sdk-mode maven` 默认从 Maven Central 使用 `io.github.kairowan` 的 `0.0.1`，指定私有 `--maven-repo` 时沿用 `io.kotandem` 坐标。离线模板在初始化时复用 SDK 的 Room 与 Keystore 源码，应用自行编译这两个适配器。

```sh
./kotandem init ../my-shop --package dev.example.shop --preset fullstack
cd ../my-shop
export KOTANDEM_TOKEN="$(openssl rand -hex 16)"
printf '%s' "$KOTANDEM_TOKEN" | pbcopy  # macOS
./build.sh run
```

保留第一终端。在第二终端进入同一个 `my-shop` 目录，选择平台运行。两端共用 `mobile/src/commonMain` 下的 Compose 页面。

- **Android** 在 Android Studio 用 **File → Open** 打开含 `settings.gradle.kts` 的工程根目录。安装 SDK Platform 37 和 Platform-Tools，等待同步并用 Device Manager 启动模拟器。执行 `./build.sh run-android` 自动转发、安装和启动。使用 IDE 的 Run 按钮时，先执行 `adb reverse tcp:18080 tcp:18080`，然后选择 `android` 模块。
- **iOS** 在 Apple Silicon Mac 上安装完整 Xcode 并创建 iPhone 模拟器。执行 `./build.sh run-ios`，或直接打开 `ios/MyShop.xcodeproj`，选择 iPhone 模拟器后按 **⌘R**。

把同一个临时令牌粘贴到应用，点击 **Call backend**。可用 `curl http://127.0.0.1:18080/healthz` 检查本地后端。Linux 上可用 `wl-copy` 代替 `pbcopy`。

旧工程可在空目录生成同包名的参考工程，比较根构建、版本目录、`mobile/`、`android/`、`ios/` 与启动脚本，保留既有业务代码和本地配置。初始化不会覆盖非空目录。

## 退出码与安全边界

- **退出码**：`0` 成功（或含 `SKIP` 的离线检查）；`1` 运行期/检查失败；`2` 参数错误。
- **不覆盖用户代码**：除 `sdk --force` 明确覆盖其自身生成文件外，所有写入命令对冲突内容直接拒绝，并拒绝穿越符号链接。
- **不打开数据库连接、不泄露凭证**：`doctor`、`migration status/preview` 均保持离线，只报告配置键名和环境变量名，绝不打印密码或连接串。

## 构建与测试

```sh
./build.sh one kotandem-cli jvm
./gradlew -p kotandem-cli check
python3 tools/test_cli.py --no-build
./build.sh scaffold
```

## Native 服务端体积控制

本地 SDK 创建的工程默认使用 CIO。使用预编译包时，在生成工程中指定 Gradle 属性 `koRuntime`、`koRuntimeBundle` 和 `koRuntimeSha256`。详见[构建档位、按需链接和体积检查](../docs/guide/reference.md#新工程的原生服务端运行库)。
