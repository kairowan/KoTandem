# KoTandem 完整技术参考手册

本手册收录 KoTandem 的完整命令参数、配置项、环境变量、PostgreSQL / SQLite / MySQL / Redis 接入细节、协议扩展、模块依赖与发布验收说明。

> 新手入门建议优先阅读[分步实战教程](../tutorials/01-quickstart.md)，或返回[项目总览](../../README.md)。

## 先跑一次完整调用

在仓库根目录执行。使用 JDK 17、仓库自带的 Gradle Wrapper 和 Python 3。首次 Native 构建需要联网下载工具链。Apple Silicon 需要 Xcode。以下命令适合 macOS ARM64 或 Linux x64 开发机。

```sh
./build.sh test
./build.sh smoke
```

第一条在 JVM 运行共享测试。第二条构建本机的两个 Native 进程，生成临时凭证，在回环地址的随机端口启动服务，执行配置预检、读写、订阅、错误处理和权限检查，结束后回收进程。成功时输出 `Native client/server checks passed`。

## 创建自己的项目

在 SDK 根目录使用 [KoTandem CLI](../../kotandem-cli/README.md) 创建项目。默认命令会在仓库旁边生成一个独立的最小 Gradle 工程（`minimal` 预设），包含共享接口 `contract`、原生服务端 `server` 和原生客户端 `client`；也可以通过 `--preset`（`minimal` / `backend` / `kmp-mobile` / `fullstack`）、`--client`、`--db`、`--offline`、`--android-app`、`--ios-app`、`--sdk-mode` 一次性生成包含后端、KMP 共享库、共享 Compose UI、Android App（Room + Keystore + WorkManager）和 iOS Xcode 工程的全栈工程（完整参数与预设说明见 [kotandem-cli/README.md](../../kotandem-cli/README.md)）：

```sh
./kotandem init ../hello-world --package dev.example.hello
./kotandem init ../my-shop --package dev.example.shop --preset fullstack
./kotandem init ../mobile-app --package dev.example.mobile --preset kmp-mobile
./kotandem init ../service-app --package dev.example.service --preset backend --db postgres
cd ../hello-world
./build.sh
```

项目目录必须为空或尚未创建，目录名以小写字母开头，可包含小写字母、数字和连字符，最长 63 个字符。省略 `--package` 时，上例使用 `io.kotandem.example.helloworld`。包名至少两段，每段以小写字母开头，只使用小写字母和数字，不能使用 Kotlin 保留字。新项目自带 Gradle Wrapper 和 `checkStandards`，按照应用包名、模块和职责检查手写源码。`--dry-run` 仅预览将生成的文件清单而不落盘，`--json` 输出稳定的 `kotandem-init` v1 JSON 结果，便于自动化脚本或未来的 IDE 插件复用。

本地模式（`--sdk-mode local`，默认）优先使用 [GitHub Release SDK](../release/README.md) 内置的预编译制品，源码检出时使用 Gradle 复合构建，生成工程的 `.kotandem-home` 存放本机路径并已加入忽略列表。换机器或在 CI 构建时，设置 `KOTANDEM_HOME` 指向对应版本的 SDK 根目录。`--sdk-mode maven` 默认使用 Maven Central 上的 `io.github.kairowan:kotandem-bom:0.0.1` 与同版本插件。显式指定 `--maven-repo` 时沿用 `io.kotandem` 坐标，可通过 `KOTANDEM_HOME` 本地加载插件。插件、CLI 和生成器仅在构建机使用 JVM。

CLI 的完整命令列表为 `init`、`generate feature|repository|offline|test`、`migration create|status|preview`、`inspect`、`openapi`、`sdk`、`doctor`、`dev`、`--version` 和 `--help`：

```sh
./kotandem init DIRECTORY [--package io.example.app] [--preset minimal|backend|kmp-mobile|fullstack] [--client native-cli|kmp-shared] [--db none|sqlite|postgres|mysql] [--offline] [--android-app] [--ios-app] [--sdk-mode local|maven] [--sdk-version VERSION] [--maven-repo URL] [--dry-run] [--json]
./kotandem generate feature NAME [--http] [--full]
./kotandem generate repository NAME
./kotandem generate offline NAME
./kotandem generate test NAME
./kotandem migration create NAME | status [--json] [--connect] | preview [VERSION|NAME] [--json] [--sql]
./kotandem inspect SELECTOR [--json] [--contract FILE]
./kotandem openapi [--contract FILE] [--out FILE] [--check]
./kotandem sdk --language typescript|swift --out DIR [--contract FILE] [--check] [--force]
./kotandem doctor [--database] [--json]
./kotandem dev [--once] [--target TARGET] [--task TASK]
./kotandem --version
./kotandem --help
```

### 命令行诊断与契约预览

在工程根目录或其子目录运行以下只读命令。它们不启动 Gradle 或服务，也不打开数据库连接；已有 `init`、`generate`、`migration create`、`doctor` 和 `dev` 的参数保持不变。

```sh
./kotandem doctor
./kotandem doctor --database
./kotandem migration status --json
./kotandem migration preview add_user_email --sql
./kotandem inspect v1.user.get
./kotandem inspect io.kotandem.app.contract.api.UserApi --json --contract contract/contract.json
```

- `doctor` 保留原有离线检查。`doctor --database` 追加数据源声明的存在性检查（只输出配置键名、文件名和环境变量名，不输出连接串或密码）、迁移清单连续性、`BEGIN; ... COMMIT;` 包络以及 `DROP`、`TRUNCATE`、缺少 `WHERE` 的 `DELETE`/`UPDATE` 警告。数据库连接始终报告 `SKIP`，不会伪装通过；真实状态仍由后端二进制的 `--migration-status` 或 `--migrate` 在显式配置下检查。
- `migration status [--json] [--connect]` 列出模块 `sql/` 的版本、字节数、语句数与 SHA-256，清单不连续或文件名无效时退出码为 1。`--connect` 只检查数据源配置是否存在，并仍报告 `SKIP`：该 JVM CLI 不包含数据库驱动，也不打开连接。
- `migration preview [VERSION|NAME] [--json] [--sql]` 只读预览所选迁移；省略选择器预览全部。输出事务包络、语句数量与危险操作，`--sql` 才附带脚本文本。格式错误退出码为 1，仅有危险操作警告时为 0。
- `inspect SELECTOR [--json] [--contract FILE]` 解析 `contract.json`：优先工程根目录的 `contract/contract.json`，否则查找工程内唯一的 `contract.json`；也可用 `--contract` 指定，例如 `samples/user-contract/contract.json`。`SELECTOR` 可写路由（如 `v1.user.get`）、API 全名或简单名，或唯一的方法名。输出访问策略（匿名、只读、幂等、流式）、角色和权限、参数、返回类型、递归可达的 DTO 字段和校验约束；`--json` 为稳定的 `kotandem-inspect` v1 对象（`migration status`/`preview` 分别为 `kotandem-migration-status`/`kotandem-migration-preview` v1）。
- 退出码：0 成功或仅含 `SKIP` 提示，1 检查失败或选择器／迁移未命中，2 参数错误。`SKIP` 表示没有执行该检查，不代表通过。

### OpenAPI 与轻量 SDK 生成

CLI 可以直接从版本 1 源码级契约清单生成文档和只含类型与协议的客户端骨架，不启动 Gradle 或服务，也不修改契约基线。

```sh
./kotandem openapi --contract contract/contract.json --out openapi.json
./kotandem openapi --contract contract/contract.json --check --out openapi.json
./kotandem sdk --contract contract/contract.json --language typescript --out sdk/typescript
./kotandem sdk --contract contract/contract.json --language swift --out sdk/swift
```

- `openapi [--contract FILE] [--out FILE] [--check]` 严格校验 `format`、`version`、API/路由/字段重名、递归类型引用、HTTP 元数据和约束边界；省略 `--contract` 时沿用 `inspect` 的清单查找规则。省略 `--out` 时只把 OpenAPI 3.1.0 JSON 写到 stdout；`--check` 需要 `--out`，只比较已有文件而不写入，缺失或过期时退出码为 1。输出拒绝覆盖输入契约清单，也拒绝通过符号链接写入。错误信息只包含清单路径、JSON 字段路径和结构原因，不回显清单中的值。
- OpenAPI 约定：没有 HTTP 元数据的 RPC 路由映射为 `POST /rpc/<route>`，其参数映射为 JSON 请求体对象；带 `httpMethod`/`httpPath` 的条目使用声明的 HTTP 方法、路径以及参数的 `path`/`query`/`body` 绑定和外部名（没有 binding 的旧清单按参数名匹配路径占位符）。DTO、枚举和 opaque 类型放在 `components.schemas`，以类型全名为键：`required` 只包含无默认值字段，有默认值的字段带 `x-kotandem-has-default`；可空类型使用 OpenAPI 3.1 的 `anyOf` 加 `type: "null"`；`List`/`Set` 为数组（`Set` 加 `uniqueItems`），`Map` 为带 `additionalProperties` 的对象，`enum` 为字符串枚举。`length`、`size`、`range`、`matches` 映射到对应的 JSON Schema 关键字，全部约束保留在 `x-kotandem-constraints`；`signature` 类型和 raw 类型退化为带说明的 object。API 全名、方法名、稳定路由、策略（匿名、只读、幂等、流式、角色、权限及角色组／权限组）、传输类型、响应 codec 以及 API 版本／废弃信息放在 `x-kotandem-*` 扩展中。路径、schema、字段和枚举项按稳定顺序输出；循环 DTO 只使用 `$ref`，不会展开递归。流式条目分别描述 `GET /events/<route>`（SSE）与 `GET /sync/<route>`（WebSocket 升级），不再映射为普通 `POST /rpc/<route>`。标准响应在 200 中生成 code／message／data／requestId／timestamp 信封，并生成带 ErrorBody 或标准错误结构的 400、401、403、404、409、413、415、429、500、502、503、504 响应；其他 codec 保持原始返回类型。
- `sdk --language typescript|swift --out DIR [--contract FILE] [--check] [--force]` 生成类型、API 客户端和传输接口。TypeScript 输出 `kotandem-client.ts`：DTO、枚举、请求类型、API 接口、`KotandemTransport`、`createKoTandemFetchTransport`（fetch 单次 RPC/HTTP 与 SSE、WebSocket 订阅的运行时实现，支持 token、routePrefix、标准响应信封和 `KotandemHttpError`）。Swift 输出 `KotandemClient.swift`，包含 DTO/请求 struct、API 协议、`KotandemURLSessionTransport` 与 `KotandemClient` 适配器，支持单次 RPC/HTTP、SSE 和 WebSocket。两个 SDK 的[单订阅 WebSocket](../engineering/offline-operations.md#10-控制台sdk-和测试助手)需显式开启。尚未支持游标续传、自动重连、连接复用或会话刷新。DTO 字段可空、集合、枚举和嵌套引用会保留；TypeScript 属性名用 JSON 字符串保持原键，Swift 用 `CodingKeys` 保留原始键，并在保留字或重名时改用安全属性名。非 ASCII 或可能破坏生成代码的标识符会被拒绝，错误只报告 JSON 字段路径。
- SDK 输出目录中内容相同的文件保持不变；内容不同的既有文件默认拒绝（退出码 1），只有显式 `--force` 才覆盖生成器自己的文件，目录内其他文件不受影响；符号链接和契约清单不会被覆盖。`--check` 只比较、不写入，也不能与 `--force` 同时使用。Swift 输出已在 macOS Swift 6.3.3 上通过 `swiftc -typecheck` 与本地 URLSession 回环验证；其他目标平台的编译和运行仍需接入方验证。

构建结束会打印两个可执行文件路径。以下以 Apple Silicon 为例，Linux 用户将 `macosArm64` 换成输出中的目标名。在同一终端启动服务，看到 `server.ready` 后再调用客户端。

```sh
export KOTANDEM_TOKEN="$(openssl rand -hex 32)"
server/build/bin/macosArm64/debugExecutable/server.kexe 8080 &
pid=$!
# 等待 server.ready
client/build/bin/macosArm64/debugExecutable/client.kexe 8080 KoTandem
# Hello, KoTandem!
kill "$pid"
unset KOTANDEM_TOKEN
```

模板中的令牌只供本机演示，服务监听 `127.0.0.1`。改动 `GreetingApi` 和 `GreetingService` 后重新构建，代理、绑定和装配会自动更新。也可以在 SDK 根目录运行 `./build.sh scaffold`，由[验收脚本](../../tools/test_scaffold.py)在临时目录完成初始化、规范检查、增量构建、认证与跨进程调用。

## 环境配置与启动预检

服务端默认读取工作目录中的 [config/application.yaml](../../config/application.yaml)，客户端只读取 [config/client.yaml](../../config/client.yaml)。框架提供 `kotandemApplication` 入口与 `ReloadableConfiguration`（带版本快照、提交前应用回调与可选轮询，样例后端支持 OTLP 端点及[数据库连接池参数热重载](../engineering/offline-operations.md#7-连接池重载)；监听端口、数据库驱动与连接身份等静态项变更仍需重启）。新项目的[服务端模板](../../kotandem-cli/src/main/resources/templates/server.kt.tpl)只需声明模块、认证和路由，入口还可调用一次 `server { host = "0.0.0.0"; port = 8080; maxRequestBytes = 131072; … }`，用与配置加载相同的校验调整监听与额度设置，然后在启动时覆盖原配置值。

```kotlin
fun main(args: Array<String>) = kotandemApplication(args) {
    val token = configuration.demoToken(server)
    install { installGeneratedModules() }
    routes(authenticate = { if (it == token) Principal("demo") else null }) { services ->
        bindGreetingApi { services[greetingKey] }
    }
}
```

[原生入口](../../kotandem-server/src/commonMain/kotlin/io/kotandem/server/application/KoTandemApplication.kt)支持 `install(plugin)` 和 `install { … }`。正式启动时先启动插件，再按依赖顺序运行模块工厂。退出时逆序释放。需要管理数据库监听协程的后端使用 `start { … }` 自定义服务入口。应用通过 `fields` 声明扩展字段，未识别的文件键会导致预检失败。

后端启动时读取一次[配置](../../samples/backend/src/commonMain/kotlin/io/kotandem/app/backend/config/BackendConfig.kt)，按实际选项登记[模块工厂](../../samples/backend/src/nativeMain/kotlin/io/kotandem/app/backend/bootstrap/BackendModules.kt)。默认监听 `127.0.0.1`。演示模式仅接受该地址或 `localhost`。账号模式可指定 IPv4 或 DNS 名，服务端当前提供明文 HTTP，外部流量需要受保护的传输层。

**配置文件选择**

- 服务端使用 `--config path`、`KOTANDEM_CONFIG`、默认文件的顺序选择一份基础文件。客户端可通过 `KOTANDEM_CLIENT_CONFIG` 单独指定。显式指定的文件不存在时启动失败。默认文件缺失时兼容原有的环境变量模式。
- 支持 `.yaml`、`.yml`、`.json`，单文件上限 256 KiB。根键为 `kotandem`，只允许声明过的嵌套映射与标量。环境由 `KOTANDEM_ENV`、基础文件的 `application.environment`、默认 `development` 依次决定。覆盖文件禁止改变环境。
- 以 `config/application.yaml` 为例，先读取基础文件，再按字段覆盖 `application-{environment}.yaml`，只有开发环境继续加载 `application-local.yaml`。自定义文件沿用相同文件名与扩展名规则。客户端使用 `client-*.yaml`，只读取 `client.scheme`、`client.host`、`client.port` 及环境选择。远程客户端要求 HTTPS。
- 参考 [application-local.example.yaml](../../config/application-local.example.yaml) 配置数据库和 Redis。将所需字段写入已忽略的 `config/application-local.yaml`。账号模式需完成数据库迁移并移除演示令牌。文件内的密码、完整连接串和令牌只接受整值 `${ENV_NAME}`，缺失的必需引用会阻止启动。不会递归解析或执行表达式。
- 数据源字段为 `datasource.default` 下的 `driver`、`host`、`port`、`database`、`username`、`password`，对应 `KOTANDEM_PG_DRIVER/HOST/PORT/DATABASE/USERNAME/PASSWORD`（各项都使用 `KOTANDEM_PG_` 前缀）。单独设置连接池参数不会启用数据库。PostgreSQL 的完整连接串 `KOTANDEM_POSTGRES` 或 `datasource.default.connection` 优先于分项配置。MySQL 和 SQLite 拒绝混用该连接串。三种驱动沿用同一组字段，配置示例及独立迁移命令见[示例后端切换数据库](../engineering/database-adapters.md#示例后端切换数据库)。

构建完成后，可在独立终端中预览内存演示的配置和模块启动顺序。以下示例使用临时令牌，其他宿主机替换目标名即可。

```sh
server=./samples/backend/build/bin/macosArm64/debugExecutable/backend.kexe
KOTANDEM_ENV=test KOTANDEM_TOKEN="$(python3 -c 'import secrets; print(secrets.token_hex(32))')" \
    "$server" --check-config
```

预检成功返回 `config.valid` 和预定启动顺序，内存模式的模块为 `["profiles","updates","idempotency"]`。配置错误返回 `config.invalid` 和选项名，退出码为 2。预检不会输出令牌、连接串、套接字路径和命名空间，也不会连接外部服务、加载数据库驱动或开放端口。受管迁移的版本可通过 [--migration-status](#结构校验与版本迁移) 单独查询。服务可达性与端口占用需在实际启动时验证。

**OTLP 端点热更新**　示例后端已启用 OTLP 时，可在启动前设置 `monitoring.otlp.reloadIntervalMillis` 或 `KOTANDEM_OTLP_RELOAD_INTERVAL_MS`。默认值为 0，设为 1 到 3600000 毫秒后，入口在资源就绪后开始轮询。开启轮询时，`monitoring.otlp.endpoint` 只接受 HTTP 或 HTTPS 的 IPv4 或 DNS 主机、可选端口和可选末尾斜杠，例如 `http://127.0.0.1:4318`。建议原子替换配置文件。持久化后端也可独立启用[连接池重载](../engineering/offline-operations.md#7-连接池重载)。两者同时开启时轮询间隔须一致，同一次变更多种资源会拒绝整次重载。预检仅输出轮询间隔和是否已启用 OTLP，不输出端点。详见[配置重载](../engineering/framework-capabilities.md#配置重载)。

**覆盖顺序**　以测试环境端口为例，命令行端口优先，其次为 `KOTANDEM_TEST_PORT`、`KOTANDEM_PORT`、测试环境文件、基础文件和默认值。其他后端选项同样优先使用环境变量。显式空串会进入校验。只有端口支持命令行覆盖，例如 `"$server" --check-config 8081`。环境选择器 `KOTANDEM_ENV` 直接读取，取值如下。

| 环境 | 默认端口 | 认证 |
|---|---|---|
| `development`（默认） | 8080 | 默认 demo，可切换 accounts |
| `test` | 0，由系统分配 | 默认 demo，可切换 accounts |
| `production` | 8080 | 只允许 accounts，要求持久化数据库，禁止演示令牌 |

| 通用选项 | 默认值 | 允许范围 |
|---|---|---|
| `KOTANDEM_HOST` | 127.0.0.1 | 服务端监听地址，客户端使用独立的 `KOTANDEM_CLIENT_HOST`、`KOTANDEM_CLIENT_PORT` 和 `KOTANDEM_CLIENT_SCHEME` |
| `KOTANDEM_PORT` | 依环境选择 | 0 至 65535 |
| `KOTANDEM_MAX_REQUEST_BYTES` | 65536 | 1 至 16777216，控制服务端 HTTP 请求体和 WebSocket 接收帧大小 |
| `KOTANDEM_MAX_REQUESTS` | 256 | 1 至 1000000，普通 RPC 同时执行数 |
| `KOTANDEM_MAX_PENDING_REQUESTS` | 128 | 0 至 1000000，等待执行名额的有界队列长度，0 表示不排队 |
| `KOTANDEM_MAX_SUBSCRIPTIONS` | 1000 | 1 至 1000000，实例级订阅总数上限 |
| `KOTANDEM_MAX_SUBSCRIPTIONS_PER_USER` | 5 | 1 至 1000000，每个已验证主体已占用的订阅数 |
| `KOTANDEM_REQUEST_TIMEOUT_MS` | 10000 | 1 至 2147483647，单次 RPC 的总执行期限 |
| `KOTANDEM_QUEUE_TIMEOUT_MS` | 500 | 0 至 2147483647，取得执行或逐方法名额的排队期限 |
| `KOTANDEM_PG_COMBINE_PROFILE_RENAME` | false | 仅供 test 环境的合并写入实验，要求同时开启资料事务复用，修改后重启 |
| `KOTANDEM_PG_REUSE_PROFILE_TRANSACTION` | false | 仅限已审核的 PostgreSQL 直连资料写事务，修改后重启。见[会话复用条件](#资料写事务的会话复用) |
| `KOTANDEM_PG_PREPARE_PROFILE_TRANSACTION` | false | 对已审核的普通资料写入启用连接级具名计划，须先开启[会话复用](#资料写事务的会话复用)，修改后重启 |
| `KOTANDEM_PG_POOL_SIZE` | 4 | 1 至 256，不含独立监听连接 |
| `KOTANDEM_PG_ACQUIRE_TIMEOUT_MS` | 5000 | 1 至 60000 毫秒，仅限制等待连接名额的时间 |
| `KOTANDEM_PG_IDLE_TIMEOUT_MS` | 600000 | 0 至 2147483647 毫秒，0 关闭空闲回收 |
| `KOTANDEM_PG_MAX_LIFETIME_MS` | 1800000 | 0 至 2147483647 毫秒，0 关闭总寿命限制 |
| `KOTANDEM_PG_TRANSACTION_TIMEOUT_MS` | 0 | 0 至 2147483647 毫秒，0 表示不额外限制事务执行时间 |
| `KOTANDEM_PG_MONITORING_ENABLED` | true | 开启数据库指标和事件，关闭后其余三个监控选项不生效 |
| `KOTANDEM_PG_SLOW_QUERY_MS` | 200 | 0 至 2147483647 毫秒，0 只关闭慢 SQL 判定 |
| `KOTANDEM_PG_LOG_STATEMENTS` | false | 逐条记录执行元数据，始终隐藏 SQL 和参数值 |
| `KOTANDEM_PG_TRACE_TRANSACTIONS` | false | 额外记录成功提交和保存点释放 |
| `KOTANDEM_LOG_CAPACITY` | 256 | 1 至 65536 条事件 |
| `KOTANDEM_RUST_WORKERS` | 2 | Rust 入口的网络线程数，整数 1 至 4，修改后重启。CIO 不使用此值 |
| `KOTANDEM_GC_TRIGGER_PERCENT` | 60 | 示例 Native 后端启动并发回收的目标堆百分比，整数 51 至 100，修改后重启 |

示例后端启动时将 `kotandem.runtime.gcTriggerPercent` 除以 100 后写入进程级 `GC.heapTriggerCoefficient`。当前 Kotlin/Native 自动调堆的目标利用率为 50%，示例将下限设为 51 以留出余量。保留自动调堆和超出目标堆时的暂停保护。设为 90 并重启可恢复当前运行时的默认触发点。该设置不限制 RSS，提前回收可能增加 CPU 开销，部署前应在目标机器上复测。框架库、迁移和配置预检不会更改运行时参数。

认证、演示令牌、PostgreSQL 和 Redis 设置也支持环境前缀。比如 `KOTANDEM_PRODUCTION_POSTGRES` 覆盖 `KOTANDEM_POSTGRES`。各选项独立取值，部署时应隔离不同环境的凭证、数据库及 Redis 命名空间。原生驱动路径 `KOTANDEM_LIBPQ`、`KOTANDEM_LIBCRYPTO` 和测试工具路径继续使用各自的全局名称。客户端 CLI 独立读取登录信息和端点，不继承后端数据源配置。

**PostgreSQL 连接池**　以下是 [application.yaml](../../config/application.yaml) 中的默认配置。只需调整文件或对应的环境变量，服务启动时自动装配。`--check-config` 可离线核对生效的数值。

```yaml
kotandem:
  datasource:
    default:
      monitoring:
        enabled: true
        slowQueryMillis: 200
        logStatements: false
        traceTransactions: false
      transaction:
        timeoutMillis: 0
      pool:
        maximumSize: 4
        acquireTimeoutMillis: 5000
        idleTimeoutMillis: 600000
        maxLifetimeMillis: 1800000
```

- 连接按需创建。每次归还后重新计算空闲时间，物理连接的总寿命从建连成功起计算。任一启用的期限到达后，连接池在后台回收空闲连接，借出前也会检查。正在使用的连接可完成事务，到期后归还即关闭。
- PostgreSQL 在复用前检查连接状态，默认用 `DISCARD ALL` 清理会话。示例的独立主键读取及[可选的资料写事务](#资料写事务的会话复用)有额外复用条件。此时发现断线会更换连接。事务或独立查询一旦开始就不会自动重试。监听通知使用独立连接，迁移命令沿用相同的超时设置并限制为一个连接。

**实际装配**　未配置数据库时创建内存仓储。启用 PostgreSQL 后检查版本表和触发器，按数据库能力启用订阅。配置 Redis 后默认由同一个适配器提供缓存和账号限流，可单独关闭资料缓存。账号模式检查账号表后才注册会话路由。工厂只在应用启动时执行一次，用户服务按调用创建。详见[模块装配与生命周期](../engineering/README.md#应用模块装配)。

## 手动调用

在同一个终端执行以下命令。示例只监听 `127.0.0.1`。Linux x64 将目标改为 `linuxX64`。

```sh
unset KOTANDEM_AUTH KOTANDEM_LOGIN
target=macosArm64
./build.sh all "$target"
export KOTANDEM_TOKEN="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
server="./samples/backend/build/bin/$target/debugExecutable/backend.kexe"
client="./samples/user-client/build/bin/$target/debugExecutable/user-client.kexe"
"$server" 8080 &
server_pid=$!
```

看到 `server.ready` 后查询并修改用户资料。

```sh
"$client" 8080
"$client" 8080 "林音"
"$client" 8080
```

第三次调用返回以下公开数据。

```json
{"id":"10001","username":"林音"}
```

样例凭证仅代表用户 `10001`。服务端重启后内存资料还原。切勿将演示凭证方案直接用于生产。实际部署需要可信的身份提供方、TLS、限流、审计、持久化与故障恢复验证。

## 订阅用户资料

保持上文的服务运行，在同一终端启动订阅。订阅收到第二条数据就退出，省略条数则持续监听。

```sh
"$client" --watch 8080 2 &
watch_pid=$!
```

等订阅打印当前资料后，再改名并等待订阅结束。改名调用和订阅各返回一次新资料。

```sh
"$client" 8080 "Han"
wait "$watch_pid"
```

完成手动测试后停止演示服务并清除临时凭证。

```sh
kill "$server_pid"
unset KOTANDEM_TOKEN
```

在 Kotlin 客户端中，复用已配置凭证的连接即可收集 [UserUpdates](../../samples/user-contract/src/commonMain/kotlin/io/kotandem/feature/user/contract/api/UserUpdates.kt) 的冷流。每个收集者拥有独立连接和游标。取消收集会关闭订阅，连接的创建者负责最后关闭客户端。

```kotlin
RemoteUserUpdates(connection).observeUser(id).collect { user ->
    render(user)
}
```

- **身份与传输**　客户端连接 `/sync/v1.user.observe`，通过首个 JSON 文本帧提交令牌、输入和可选游标。禁止将令牌写入 URL 或日志。仅本机回环允许明文连接，远程客户端使用 HTTPS 对应的 WSS。每轮查询校验当前身份和用户归属，发送前复核会话。固定令牌失效时结束订阅。使用可轮换会话时，客户端收到 `unauthenticated` 后刷新并按游标续传，成功确认数据或心跳前最多刷新一次。撤销、刷新失败或权限不足时终止。
- **交付与恢复**　首次返回快照，随后按用户版本号交付。收集者处理完一条后才确认，服务端收到确认再发送下一条。空闲约 3 秒发送心跳，首帧和确认限时 15 秒。传输 I/O 故障连续重试最多 5 次，退避上限从 250 毫秒逐次翻倍至 4 秒，每次在上限的约 75% 至 100% 之间随机等待。成功交付业务数据或发出有效心跳的确认后重置失败次数，心跳不改变游标。只有握手成功时不重置。CLI 耗尽网络重试后输出 `network_error` 并以状态码 1 退出。重连携带已交付游标，丢弃重复增量。普通订阅的游标只在本次收集期间有效，重新收集从快照开始。跨进程恢复见[离线资料与写队列](#离线资料与写队列)。
- **留存与负载**　内存与 PostgreSQL 都按用户保留最近 128 个版本。历史不足或游标超前时返回当前快照。内存重启会丢失历史。PostgreSQL 触发器在更新事务内保存公开资料，回滚不会产生可读事件。历史表包含旧用户名与头像，管理备份和访问权限时一并考虑。等待确认时不占用事务连接。安装通知迁移后，空闲订阅在收到通知或心跳到期时复查。
- **专项测试**　`./build.sh sync` 包含下文 PostgreSQL 验收，另需当前 Python 环境提供 `websockets`（已验证 13.1）。[协议测试](../../tools/test_sync.py)覆盖回滚、确认、心跳、断线补发、去重、过期游标、跨用户拒绝和会话撤销。它还会启动两个独立服务实例，在临时数据库中断开一条监听连接并模拟通知缺失。常规 `smoke` 和 `postgres` 不需要这个 Python 包。

### 多实例同步

两个服务实例共用同一个 PostgreSQL 数据库，各自维护连接到本实例的 WebSocket。客户端协议和版本游标不变。数据库脚本由运维人员按顺序应用，服务在启动时检测可用能力。

| 已应用的脚本 | 启动事件 | 空闲订阅的行为 |
|---|---|---|
| 仅 `001` 或未启用版本触发器 | `sync.disabled` | 保留原有 HTTP 调用，不注册订阅 |
| `001`、`003`，或直接使用内存模式 | `sync.polling` | 每约 300 毫秒检查一次，内存模式仅本实例可见 |
| `001`、`003`、`004`，两个触发器均启用 | `sync.listening` | 提交后唤醒各实例的所有订阅 |
| 上述脚本再追加 `005` | `sync.listening` | 提交后只唤醒各实例中同分区的订阅 |

账号模式还需要 `002`。每个启用通知的进程在默认 4 条事务池连接之外另用 1 条长期连接。该连接需要保持同一个 PostgreSQL 会话。监听首次就绪或恢复时会唤醒所有订阅重新检查版本。两种监听模式均保留约 3 秒一次的心跳补读。

1. [原通知触发器](../../samples/backend/sql/004_user_notifications.sql)发送空载荷。[分区迁移](../../samples/backend/sql/005_user_update_partitions.sql)沿用同一频道，载荷仅含版本和分区号（`v1:0` 至 `v1:63`），不发送用户标识、用户名或头像。回滚不触发交付。
2. [原生监听器](../../kotandem-data-postgres/src/nativeMain/kotlin/io/kotandem/data/postgres/connection/Notifications.kt)使用 [libpq 异步通知](https://www.postgresql.org/docs/17/libpq-notify.html)。每个实例只监听一次，同一批次内按分区合并唤醒。空载荷、未知格式或越界分区号触发全量补读，旧版服务仍可忽略载荷。通知可以合并或丢失，服务端始终从已提交的版本记录恢复。
3. [订阅处理器](../../kotandem-server/src/commonMain/kotlin/io/kotandem/server/transport/Subscriptions.kt)先取得等待句柄，再验证身份并查询。即使通知恰好在查询和等待之间到达，也能继续读取。监听断线记录 `sync.disconnected`，重试间隔从 500 毫秒递增至 30 秒。业务连接可用期间，心跳继续补读。

示例只允许订阅本人资料，按已验证的用户标识选择分区。同分区用户仍会一起补读，分区号不参与授权。新增跨用户订阅时需按实际资源调整路由或沿用全量唤醒。尚未验证跨主机网络故障、数据库主从切换和生产负载。

## 离线资料与写队列

[Android 示例](../../samples/android-client)通过 Room 持久化资料、队列与订阅游标，使用 Keystore 保护访问令牌和刷新令牌，支持[WorkManager 后台提交与启动恢复](../engineering/offline-operations.md#android-后台提交)。接入和验收步骤见[离线业务与运维](../engineering/offline-operations.md)。

桌面示例客户端通过 `--offline <文件> <端口> <命令> [参数]` 显式启用。普通命令不读写离线文件。沿用[手动调用](#手动调用)的 `client` 和 `KOTANDEM_TOKEN`，在服务运行时先取得一次资料。以下命令逐条执行，每次都启动新进程。

```sh
state="$(mktemp -d)/profiles.json"
"$client" --offline "$state" 8080 get
"$client" --offline "$state" 8080 watch 1
# 演示模式断网后仍可执行下面三条命令
"$client" --offline "$state" 8080 cached
"$client" --offline "$state" 8080 queue "Han"
"$client" --offline "$state" 8080 status
# 恢复原服务后依次提交，再查询当前资料
"$client" --offline "$state" 8080 flush
```

- **读资料**　`get` 先访问服务器，仅网络故障或超时才回退到 24 小时内的已确认资料。`cached` 直接读取，未命中返回 `not_found`。资料调用收到未认证、禁止访问或资源不存在时清理缓存和游标，保留未提交写入。
- **改名**　`queue` 用共享契约校验后入队，缓存仍显示已确认的资料。`status` 只显示本地记录 ID、状态和尝试次数。`flush` 按顺序提交，遇到失败立即停止。恢复后再次执行可复用原始幂等键。服务端确认后重新查询最新资料，避免旧的幂等回放响应覆盖其他设备的新值。如果最后查询失败，可用 `status` 确认队列，再用 `get` 刷新。
- **处理阻塞**　首次尝试前持久化时间戳。重试时距首次尝试满 24 小时、时钟回退到该时刻之前、缺少预期版本或服务端版本已变化时进入 `CONFLICT`，防止在服务端去重记录过期后盲目重放。遇到 `CONFLICT` 或 `REJECTED` 时先核实服务端资料。用 `latest` 联网核对资料和版本。确认仍要覆盖冲突时，用 `reapply <本地记录ID>@<版本>` 生成新幂等键。确认放弃时用 `discard <本地记录ID>` 移除阻塞的队首，后继项需要重新核对。再执行 `flush` 或 `sync`。跨重启去重依赖服务端持久化幂等记录，内存后端重启会丢失记录。
- **续传**　`watch [条数]` 首次获得快照。重启后从已保存版本的下一条开始，没有新变化时等待。若缓存过期、缓存和游标不匹配、更新已确认或查询返回不同版本，则重新请求快照。服务端历史不足时也会返回快照。单订阅 WebSocket 的 `observeChanges` 保留版本与快照标记，[资料仓储](../../samples/user-client/src/commonMain/kotlin/io/kotandem/app/client/repository/OfflineProfiles.kt)保存缓存和游标后再输出资料。以 `.sqlite` 结尾的桌面文件对每条变更使用事务，其余文件沿用 JSON 顺序写入。命令退出后没有后台任务。

**存储边界**　使用当前用户独占的可信目录。CLI 持有同目录的 `.lock` 文件锁，锁忙时拒绝进入。同一文件只允许一个写入者，内容为明文，包含公开资料、待提交名称和幂等键。文件按服务地址、登录模式和用户 ID 分区，不保存密码或令牌。切换到同地址的新部署时使用新文件。账号使用 `--offline` 时每次启动都要联网登录。macOS ARM64 和 Linux 桌面可改用[钥匙串模式](#macos-钥匙串与离线登录)在短期内离线操作。`./build.sh sync` 使用临时 PostgreSQL 和独立文件验证服务停机、顺序重放、幂等恢复和游标续传。

## 日志与监控

[Monitoring 插件](../../kotandem-monitoring/src/commonMain/kotlin/io/kotandem/monitoring/lifecycle/Monitoring.kt)由后端入口注入。框架通过[事件接口](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/logging/RuntimeEvent.kt)提交有限字段，示例异步写入 stdout，每行一条 JSON。事件记录 UTC 时间、等级和累计计数。原始请求、用户标识、令牌、通知载荷、连接串和原始异常不进入事件。

| 事件或指标 | 含义 |
|---|---|
| `server.ready`、`rpc.completed` | 实际监听端口，或单次 RPC 状态码与耗时 |
| `sync.closed` | 单次订阅的结束状态、时长和确认数。心跳与未确认的末帧不计入确认数 |
| `rpc_total`、`rpc_5xx_total` | 已完成调用数及其中的服务端错误数 |
| `subscriptions_closed_total`、`acknowledged_total` | 已关闭订阅数及其已确认业务帧数 |
| `notifications_total`、`disconnects_total` | 监听唤醒批次和监听故障次数，不能用来统计写入行数 |
| `cache_hits_total`、`cache_misses_total`、`cache_failures_total` | 资料缓存命中、未命中和故障计数。损坏或用户不匹配的值同时计入故障和未命中 |
| `dropped_total`、`write_failures_total` | 事件未入队次数与出口抛出普通异常的次数 |

`Monitoring.snapshot()` 返回本实例的累计计数，重启后归零。默认队列容量为 256，队列满时丢弃本次日志并计数。通知只累计批次，随下一条日志输出。采集器、告警、持久化审计和跨进程追踪仍由部署环境另行配置。

### 数据库监控

后端使用 PostgreSQL 时自动装配。修改上方 `kotandem.datasource.default.monitoring` 后重启生效，布尔值只接受 `true` 和 `false`。用 `--check-config` 离线查看 `pg_monitoring_enabled`、`pg_slow_query_ms`、`pg_log_statements` 和 `pg_trace_transactions`。内存模式、迁移命令和独立通知监听连接不接入这一出口。

默认只为慢 SQL、失败、取消、回滚和连接异常输出明细。排查一次请求中的多条 SQL 时，可同时开启 `logStatements` 和 `traceTransactions`，按进程内的 `transaction_id` 关联。两个开关独立生效，启用逐条日志会增加队列压力。

| 事件 | 触发条件与字段 |
|---|---|
| `sql.slow`、`sql.completed` | 单调时钟测得的驱动耗时达到正阈值时只发前者。保留 `operation`、`parameter_count`、`duration_us`、`outcome`、`depth`。独立主键读取没有显式事务编号 |
| `transaction.completed` | 物理事务从开始到提交或清理结束。查看 `transaction_status` 区分已提交、已回滚、开启失败、回滚失败和提交结果未知。遇到 `COMMIT_UNKNOWN` 需先核实业务结果，禁止直接重试 |
| `transaction.savepoint` | 嵌套事务复用编号并增加深度。保存点释放不计为提交。`REQUIRED` 复用外层边界，`REQUIRES_NEW` 使用新编号并携带 `parent_transaction_id` |
| `pool.timeout`、`pool.open_failed` | 等待名额超时或物理建连失败。等待耗时不含建连和复用检查 |

普通查询、具名结果和仓储主键读取各在驱动调用处计时一次。SQL 耗时不含借用连接、拦截器、业务映射和事务控制命令。驱动返回成功后发生的映射错误仍可导致事务回滚。操作类型只按首词识别 `SELECT`、`INSERT`、`UPDATE`、`DELETE`、`WITH`，其余及注释开头的语句归入 `OTHER`。任何开关下，[事件](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/logging/DatabaseEvent.kt)与拦截器均收不到 SQL 原文、绑定值、结果行、异常正文或连接串。

**读取指标**　`monitor.snapshot().database` 汇总同一出口下的连接池。JSON 日志的 `database` 是写出时的快照，未接入时省略。计数先于日志入队，丢弃明细不影响统计。

| 关注点 | 快照字段 |
|---|---|
| SQL 数量与耗时 | `sql_total`、`sql_slow_total`、`sql_failed_total`、`sql_cancelled_total`、`sql_duration_us_total`、`sql_max_us`。慢查询与失败可重叠。平均耗时为总微秒数除以非零执行次数 |
| 物理事务与保存点 | `transactions_total`、`transaction_duration_us_total`、`commits_total`、`rollbacks_total`、`transaction_errors_total`、`transaction_timeouts_total`、`savepoints_total`、`savepoint_rollbacks_total`。控制命令异常与正常业务回滚分开计数 |
| 连接池当前状态 | `pool_capacity`、`pool_active`、`pool_idle`、`pool_waiting`。占用数包括已取得名额且仍在建连的调用 |
| 连接池累计值 | `pool_acquired_total`、`pool_wait_us_total`、`pool_timeouts_total`、`pool_cancelled_total`、`pool_opened_total`、`pool_retired_total`、`pool_open_failures_total` |

**自定义拦截**　直接使用驱动的应用可在创建连接池时传入 [SqlTelemetry](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/statement/SqlTelemetry.kt)。下例使用应用已有的监控插件和配置，调用方负责关闭返回的数据库。

```kotlin
import io.kotandem.core.logging.SqlFinished
import io.kotandem.data.postgres.connection.postgres
import io.kotandem.data.statement.SqlInterceptor
import io.kotandem.data.statement.SqlTelemetry

val slowQueries = object : SqlInterceptor {
    override fun after(event: SqlFinished) {
        if (event.slow) onSlowQuery(event)
    }
}
val db = postgres(connectionInfo, telemetry = SqlTelemetry(monitor, interceptors = listOf(slowQueries)))
```

`onSlowQuery` 是应用提供的非阻塞回调。拦截器需线程安全，`before` 按注册顺序调用，`after` 按逆序调用，失败或取消也会触发。普通回调异常计入 `interceptor_failures_total`，不改变调用结果。直接构造 `postgres` 时省略 `telemetry` 即关闭采集。

## PostgreSQL 持久化

**一键验收**　在本机安装 PostgreSQL 服务端工具、libpq 5 和 OpenSSL 3 后，用普通用户运行以下命令。

```sh
./build.sh postgres
```

[验收脚本](../../tools/test_postgres.py)会在私有临时目录创建独立数据库，只监听该目录中的 Unix 套接字。它验证空库状态、并发迁移、历史冲突、结构不匹配、事务回滚、会话复用、错误脱敏、权限校验和服务重启后的数据，结束后停止临时实例。它不会使用 `KOTANDEM_POSTGRES` 指向的数据库。`./build.sh smoke` 固定使用内存模式。

| 配置 | 用途 |
|---|---|
| `KOTANDEM_PG_BIN` | 仅测试使用，指定含 `initdb`、`pg_ctl`、`psql` 的目录。默认从 PATH、pg_config 或 Homebrew 的 postgresql@17 查找 |
| `KOTANDEM_LIBPQ` | 可信的 libpq 动态库绝对路径。默认使用 macOS 的 `/opt/homebrew/opt/libpq/lib/libpq.5.dylib` 或 Linux 的 `libpq.so.5` |
| `KOTANDEM_LIBCRYPTO` | 账号模式和账号测试所用 libcrypto 3 的可信绝对路径。默认使用 macOS 的 `/opt/homebrew/opt/openssl@3/lib/libcrypto.3.dylib` 或 Linux 的 `libcrypto.so.3` |
| `KOTANDEM_POSTGRES` | 仅服务端使用的 [libpq 连接配置](https://www.postgresql.org/docs/17/libpq-connect.html)。也可使用文件中的分项配置。账号模式要求可用数据源，演示模式没有配置数据源时使用内存仓储。无法连接、缺少所需表或演示模式缺少种子用户时启动失败 |

### 结构校验与版本迁移

日常启动只读检查数据库结构，不会执行迁移。服务端打开 PostgreSQL 后，在提供用户仓储、启动 Redis 和监听端口之前，用 [生成的实体描述](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Repositories.kt) 对照 [PostgreSQL 系统目录](../../kotandem-data-postgres/src/nativeMain/kotlin/io/kotandem/data/postgres/schema/SchemaValidation.kt)。

- 对比模式、表、单列主键、映射列、空值约束及可写列是否由数据库生成。允许表中有实体未使用的额外列。`String` 对应 `text` 或 `varchar`，`Int` 对应 `integer`，`Long` 对应 `bigint`，`Boolean` 对应 `boolean`。
- 发现不兼容时输出 `schema.invalid`、映射字段及原因，退出码为 3。示例仅为 `kotandem.users` 生成实体描述。账号表保留具名列检查，订阅仍按版本表和触发器选择模式。长度限制、索引、外键、触发器实现、权限及任意 SQL 的语义仍需数据库集成测试。
- `--check-config` 保持离线。查看已记录版本用 `--migration-status`，该命令连接数据库但不建表，也不逐列检查实体。

**新建演示库**　准备一个独立的空数据库，按[本机配置示例](../../config/application-local.example.yaml) 设置数据源和对应环境变量。确认目标库允许创建模式。下面的 `--migrate` 需要 PostgreSQL 15 或以上，会应用 [001 至 014](../../samples/backend/sql)，包含演示用户、账号表、订阅版本、通知触发器、幂等记录表、带租约围栏的事务发件箱、持久化收件记录、归档表、有效会话视图和幂等查询函数。执行前应确认目标数据库，避免在业务库中写入演示数据。

```sh
./build.sh one backend macosArm64
server=./samples/backend/build/bin/macosArm64/debugExecutable/backend.kexe
"$server" --migration-status --config config/application.yaml
"$server" --migrate --config config/application.yaml
"$server" --migration-status --config config/application.yaml
```

两个命令复用服务器的配置优先级，无需提供演示令牌，不启动 HTTP、Redis 或订阅监听。首次执行成功返回 `{"event":"migration.complete","version":14,"applied":14,"pending":0}`，重复执行时 `applied` 为 0。

**历史和回滚**　[迁移执行器](../../kotandem-data-postgres/src/nativeMain/kotlin/io/kotandem/data/postgres/schema/Migrations.kt) 按数据库和模式取得事务级咨询锁，核对 `kotandem.kotandem_migrations` 中已应用的版本、名称和 SHA-256 摘要。仅当历史与当前清单的前缀一致时才继续。待执行脚本、历史记录和最终实体校验使用同一事务。执行失败时事务回滚，若提交时断线，先查状态再决定如何处理。没有自动降级或重放写入。

| 退出码 | 处理方式 |
|---|---|
| 2 | 根据 `config.invalid` 指出的配置键检查数据源或命令参数 |
| 3 | `migration.conflict` 的 `unmanaged` 表示模式已存在且没有受管历史表，`history` 表示历史不匹配。保留原库并核对历史脚本。`schema.invalid` 需检查实体映射和表定义 |
| 4 | `migration.failed` 表示数据库执行失败。核对连接、权限、锁和超时，输出不含 SQL 或连接串 |

**账号会话查询升级**　[013](../../samples/backend/sql/013_active_sessions.sql) 新建 `kotandem.active_sessions` 普通视图。它以唯一的 `access_hash` 为查找键，按数据库当前时间检查访问和刷新两个期限，从账号表读取当前角色。查询每次执行，未保存有效身份。独立读取省去显式 `BEGIN` 和 `COMMIT`，调用方已有事务时继续加入该事务。签发、刷新、注销和撤销仍使用原有事务。

视图采用 PostgreSQL 的 [security_invoker](https://www.postgresql.org/docs/15/sql-createview.html)，调用角色需要视图和底表的读取权限。迁移不会给应用角色自动授权。由可信的同一所有者管理账号表、会话表和视图，限制其他角色在该模式中的建表和修改对象权限。仅在需要时给后端角色授予该视图的 `SELECT` 权限，视图包含令牌摘要，不应向客户端开放。

[启动检查](../../samples/backend/src/commonMain/sql/auth/activeSessionsEnabled.sql)只在账号模式选择路径。未安装视图、权限不足、视图不是调用方权限模式、所有者不一致、底表不是普通表或已启用行级安全时，保留原联表查询。开启连接池热重载或设置正数的事务超时时也保留原路径。更改视图、策略或权限后应重启服务。运行中的查询失败会传播错误，不重试或复用旧身份。

受管库升级到 013 前先确认 PostgreSQL 版本。旧版本数据库可继续使用已安装的账号表和原认证查询，升级数据库后再执行迁移。手工管理的账号库需先有 002，再由表所有者单独执行一次 013。无需修改已执行的版本脚本。

**资料历史升级**　[012](../../samples/backend/sql/012_user_update_window.sql) 保留现有版本号和历史数据。同一用户的更新由用户行锁串行化。窗口满后，触发器按主键把刚过期的历史行更新为新版本，事务回滚时恢复原行。窗口未满、找不到过期行、写入角色没有历史表级的增删改权限或行级安全策略生效时，仍按原逻辑新增并清理，沿用原权限即可。每逢版本号是 128 的倍数也执行原逻辑。

此优化适用于由触发器独占维护的历史表。手工导入时需自行按用户清理窗口外的数据，额外的旧行可能保留到下次全量清理，用户不再写入时不会自动清除。直接审计或复制历史表的下游需能处理主键变化的 `UPDATE`。订阅仍按用户版本号恢复，通知和确认协议不变。

**新增版本**　根工程使用 `kotandem { migrations(project(":backend"), "io.kotandem.app.backend.migration") }`。在后端模块的 `sql/` 目录追加 `015_name.sql` 等新文件，使用三位正整数编号、唯一版本及小写名称。每个文件用 `BEGIN;` 和 `COMMIT;` 包裹，语句以分号结束。仅支持事务内的 CREATE、ALTER、INSERT、UPDATE、DELETE、DROP、COMMENT、GRANT 和 REVOKE，禁止嵌套事务或 psql 命令。脚本属于受信任的应用源码，不应包含凭证。已应用的文件保持不变，摘要包含注释和空白，CRLF 统一为 LF。

执行 `./gradlew -PkoTarget=jvm generateBackendMigrations` 可单独生成清单。修改脚本后要重新构建服务端，运行时不读取磁盘上的 SQL 文件。普通仓储查询仍放在 `src/commonMain/sql`。

### 手工管理迁移的数据库

已有手工建表的库可继续按原顺序升级和启动。迁移命令不会自动接管已有模式。选择手工管理时请勿和受管迁移混用。

**幂等查询升级**　[014](../../samples/backend/sql/014_idempotency_lookup.sql) 在 009 的租户主键基础上增加 `kotandem.lock_replay`。由幂等表所有者执行一次，函数沿用调用者权限。后端仍需要原来的表权限。固定连接池在启动时[检查函数](../../samples/backend/src/commonMain/sql/idempotency/replayLookupEnabled.sql)，要求所有者与幂等表相同、使用 `VOLATILE` 和调用者权限、当前角色有执行权。检查未通过或启用连接池热重载时保留原有两次往返。变更函数或授权后重启服务。已经启动的进程遇到数据库执行失败会回滚，不在同一请求中切换实现或重试。

**保留本机数据**　准备独立的空演示库和可建表的账户。下面假设本机已有 `kotandem_demo` 库，`psql` 可用且已配置本地认证。只在该演示库执行[初始化脚本](../../samples/backend/sql/001_users.sql)，再运行上文的手动调用命令。脚本不会覆盖已有的同 ID 用户。服务端本身不自动建表或写入种子数据。

```sh
export KOTANDEM_POSTGRES='dbname=kotandem_demo'
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/001_users.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/003_user_updates.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/004_user_notifications.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/005_user_update_partitions.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/006_idempotency.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/007_outbox.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/008_outbox_leases.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/009_idempotency_tenant.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/010_inbox.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/011_message_archive.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/012_user_update_window.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/014_idempotency_lookup.sql
```

手工管理的旧库按编号顺序补齐所需脚本。`012` 仅替换资料历史触发器函数，需先安装 `003`。`011` 支持[按批归档死信和收件记录](../engineering/offline-operations.md#消息归档)。`010` 添加收件记录与发件箱主题索引，启用资料缓存失效中继前必须先应用。`009` 为幂等表增加租户列并将其纳入主键；启用新版幂等服务端前必须先应用它。`008` 为发件箱表增加 `lease_id` 和 `version` 围栏列，使用新版发件箱适配器前必须先应用。部署新版服务后即可按分区唤醒，未升级数据库时仍支持空载荷广播。`v1.user.update` 的契约现在声明为 `@Idempotent`，升级服务端前必须先应用 `006`，否则写请求因缺少幂等表而失败。

重启时保持相同的连接配置，首次查询会读回上次保存的用户名。完成后用 `unset KOTANDEM_POSTGRES` 恢复内存模式。凭证通过受控配置或 libpq 的密码文件提供，避免放入命令行、源码及日志。

**事务边界**　[PostgresUsers](../../samples/backend/src/commonMain/kotlin/io/kotandem/app/backend/repository/PostgresUsers.kt) 实现业务侧的 `UserRepository`，将服务端实体转换为公开的 `UserDto`。授权与用户名校验仍由 `UserService` 执行。改名使用绑定参数和 `UPDATE … RETURNING`，单条语句返回修改后的记录。

### 事务传播与声明式事务

[内置连接池](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/pool/ConnectionPool.kt) 按池实例和协程 Job 识别事务。将同一个 `Database` 注入服务和生成仓储，仓储即可自动加入当前事务。不要在子协程中并发使用继承的会话，也不要把会话带出事务。不同池之间没有跨库原子性。

| `Propagation` | 已有事务时 | 内层失败被外层捕获时 |
|---|---|---|
| `REQUIRED`（默认） | 共用会话和提交边界 | 当前事务或所在保存点只能回滚 |
| `NESTED` | 在同一条连接上建立保存点 | 回滚到保存点并释放，外层可继续。保存点清理失败会阻止外层提交 |
| `REQUIRES_NEW` | 另借连接，独立提交或回滚 | 外层可以继续。已提交的内层结果不受外层回滚影响 |

没有外层事务时，三种模式都会新建事务。`REQUIRES_NEW` 会占用额外的连接名额，池满时受 `acquireTimeoutMillis` 限制。内层不应等待外层已锁定的记录。

```kotlin
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.Propagation

database.transaction(isolation = Isolation.REPEATABLE_READ, timeoutMillis = 2_000) {
    orders.insert(order)
    try {
        database.transaction(Propagation.NESTED) {
            bonuses.applyTo(order)
        }
    } catch (e: BonusUnavailable) {
        // 只处理可预期的业务失败，订单仍可提交。
    }
}
```

- `Isolation` 支持 `DEFAULT`、`READ_COMMITTED`、`REPEATABLE_READ`、`SERIALIZABLE`。加入已有事务或创建保存点时沿用外层隔离级别和时限。显式指定不同隔离级别或非零时限会在业务块执行前报错。
- `timeoutMillis` 为零时沿用 `datasource.default.transaction.timeoutMillis`。正数只覆盖本次新事务的执行时限。计时从 BEGIN 成功后开始，到提交前结束。协程等待可被取消，正在执行的同步 libpq 调用需等驱动返回，再检查期限并回滚。连接排队、独立主键单语句读取和提交阶段各有自己的边界。提交结果不明时不要自动重放。
- 自定义驱动可实现 `SqlConnection.begin(isolation)` 与 `SavepointConnection`。不支持的事务选项会明确报错。可运行用例见 [TransactionTest](../../kotandem-data/src/commonTest/kotlin/io/kotandem/data/pool/TransactionTest.kt) 与 [PostgresTest](../../kotandem-data-postgres/src/postgresTest/kotlin/io/kotandem/data/postgres/connection/PostgresTest.kt)。

**声明式调用**　服务端模块依赖 `kotandem-data`。在应用根工程已有的 `kotandem` 块中登记服务接口所在包，每个模块可登记一个目录。

```kotlin
kotandem {
    transactions(project(":backend"), "demo.order.service")
}
```

在 `src/commonMain/kotlin/demo/order/service` 定义顶层服务接口。以下示例省略 KDoc，`CreateOrder` 来自业务请求包。

```kotlin
package demo.order.service

import demo.order.request.CreateOrder
import io.kotandem.data.annotation.Transactional
import io.kotandem.data.transaction.Isolation

internal interface OrderService {
    @Transactional(isolation = Isolation.READ_COMMITTED)
    suspend fun createOrder(request: CreateOrder)
}
```

构建时生成 `TransactionalOrderService`。在装配入口将 `TransactionalOrderService(database, implementation)` 作为 `OrderService` 注入。业务实现可直接调用绑定同池的订单仓储和库存仓储，任一步骤抛错都会回滚。只有经过包装类的方法调用才建立事务，直接调用实现、实现内部自调用和未标注的方法不会自动开启事务。

生成器读取登记目录中的顶层非泛型接口，标注的方法须为无方法体、无接收者的挂起函数。使用显式导入，事务选项使用枚举成员与非负十进制毫秒常量。暂不支持继承、别名导入或运行时拦截。独立工程的生成、编译和回滚验证见 [脚手架测试](../../tools/test_scaffold.py)。

**声明式服务**　除事务外，`@Cacheable`、`@CacheEvict`、`@RateLimit`、`@Audit` 与 `@Scheduled` 的注解、固定调用顺序、`afterCommit` 提交后失效、限流隔离维度和运行期构造见[声明式业务开发](../engineering/declarative.md)。`declaratives(...)` 同时生成 `Declarative<接口名>` 包装类与 `ScheduledRegistrations` 注册器；应用显式构造 `DeclarativeRuntime`，并用生成的 `register<Service>(scheduler, service)` 注册定时任务。调度器仍是单进程内存实现，没有任务定义恢复循环。

### 多数据源、结构差异与执行计划

**多数据源与读写分离**　[DataSourceRegistry](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/transaction/DataSourceRouting.kt) 按启动时校验过的名称持有多个 [DatabaseRouting](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/transaction/DataSourceRouting.kt)。每个路由有一个主库和可选只读副本；路由的普通 `transaction`、`withSession` 始终委托主库，只有显式 `read { … }` 或 `forRead()` 才按调用顺序轮转副本，没有副本时回退主库。它不会解析 SQL 猜测可读性，读入口里出现写语句时由副本或数据库自身拒绝。副本通常异步复制：刚提交的数据可能尚不可见，多个副本之间也可能不一致；需要读己之所写或强一致时使用 `write`、`forWrite` 或主库。副本失败直接传播，不自动改投主库。`close()` 可重复调用，首次关闭全部数据库并汇总失败，`DatabaseRouting.close()` 负责其主库和全部副本的生命周期。

```kotlin
import io.kotandem.data.transaction.DataSourceRegistry

val sources = DataSourceRegistry()
sources.register("main", primary)
sources.register("reports", reportsPrimary, replicas = listOf(reportsReplica))

val users = sources.forRead("main")      // 没有副本，回退主库
sources.write("reports") { … }           // 主库事务
sources.routing("reports").read { … }    // 显式副本事务；调用方保证只读用途
```

注册表只保存 `Database` 端口，不持有或返回连接串、主机、密码等配置；名称限制为小写字母开头、最多 64 位的字母数字与 `_`/`-`，重名会被拒绝，关闭后不再接受登记。两个路由共享同一个 `Database` 时仍应协调关闭责任，不要在外部重复关闭。

**离线结构差异与迁移预览**　[SchemaDiff](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/schema/SchemaDiff.kt) 在 common 中比较实体生成的 `TableSchema` 与 `SchemaTableSnapshot`，列出缺失或额外表、缺失或额外列，以及类型、可空、主键和生成列差异。[ColumnSchema](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/schema/TableSchema.kt) 新增可选的 `generated` 期望值（默认 `false`），不改变原 `validateSchema` 的启动校验。PostgreSQL 的 [schemaSnapshot](../../kotandem-data-postgres/src/nativeMain/kotlin/io/kotandem/data/postgres/schema/SchemaSnapshot.kt) 只读系统目录构造快照（不读数据行），支持按表名和按 schema 枚举。比较结果为纯数据，安全字段只含类型名和布尔文本。

[MigrationPreview](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/schema/MigrationPreview.kt) 用纯内存词法掩码分析已拆分语句或受管 `Migration`，给出操作计数与风险标记：`NO_TRANSACTION`、`DROP_COLUMN`、`DROP_TABLE`、`DROP_OTHER`、`TRUNCATE`、`UPDATE_WITHOUT_WHERE`、`DELETE_WITHOUT_WHERE`、`TYPE_CHANGE` 与汇总的 `DATA_LOSS_CANDIDATE`；不保存 SQL 原文，也不把字符串、注释和引号标识符内的关键词当成 SQL。受管迁移清单只保存事务体语句（`BEGIN;`/`COMMIT;` 由解析器剥离、执行器统一包裹），因此 `MigrationPreview.of(migration)` 不产生 `NO_TRANSACTION`；`ofStatements` 对未包裹的原始语句维护该标记。风险是保守提示，删除表或列、无 WHERE 的 DML 和修改列类型仍需人工复核数据与锁，不能替代真实数据库验收。

**执行计划诊断**　PostgreSQL 适配器提供 [Database.explain](../../kotandem-data-postgres/src/nativeMain/kotlin/io/kotandem/data/postgres/query/Explain.kt)：SQL 须为单条可信的只读查询（以 `SELECT`、`WITH`、`VALUES` 或 `TABLE` 开头），外部值用 `SqlParameter` 绑定。它通过 `REQUIRES_NEW` 另开事务和连接，并先执行 `SET TRANSACTION READ ONLY`，因此不加入或影响调用方事务；`analyze = true` 会真实执行该查询（仍在只读事务中），`buffers` 只在 ANALYZE 时启用。默认五秒期限，原始 JSON 超过 `maxPlanBytes`（默认 256 KiB）或节点数超过 `maxPlanNodes`（默认 512）会失败，协程取消会传播。返回的 `QueryPlan` 只含节点类型、成本、计划与实际行数和时间、循环数、缓冲区及总耗时，不包含 SQL、参数值、关系名、过滤条件或服务器异常文本。该入口沿用传入 `Database` 的现有凭证和权限，调用方负责预先授权。

### 类型化查询与 SQL 生成

常用读写声明仓储接口，动态筛选复用生成的列，复杂查询单独写 SQL。三种方式都能在同一个 `SqlSession` 内执行。后端启动时根据配置创建数据库和仓储，业务服务无需接触连接参数或驱动。

**实体和仓储**　服务端模块依赖 `kotandem-data`。在根工程登记实体包和独立查询包，两项可以单独选用。

```kotlin
kotandem {
    repositories(project(":backend"), "io.kotandem.app.backend.persistence")
    sql(project(":backend"), "io.kotandem.app.backend.query")
}
```

[UserEntity](../../samples/backend/src/commonMain/kotlin/io/kotandem/app/backend/persistence/UserEntity.kt) 和 [UserRecords](../../samples/backend/src/commonMain/kotlin/io/kotandem/app/backend/persistence/UserRecords.kt) 使用 `io.kotandem.data.annotation` 下的注解。以下省略导入和 KDoc。

```kotlin
@Entity(table = "users", schema = "kotandem")
internal class UserEntity(
    @Id val id: String,
    @Writable val username: String,
    val avatar: String?,
)

@Repository(UserEntity::class)
internal interface UserRecords {
    suspend fun findById(id: String): UserEntity?
    suspend fun updateById(id: String, username: String): UserEntity?
}
```

构建时自动生成 `UserEntityTable` 和 `GeneratedUserRecords`。也可以运行 `./gradlew -PkoTarget=jvm generateBackendRepositories` 单独生成 `samples/backend/build/generated/kotandem/repositories/GeneratedRepositories.kt`。

```kotlin
// 在事务外，PostgreSQL 用单条 SELECT 完成主键读取，更新仍开启显式事务。
val records: UserRecords = GeneratedUserRecords(database)
val current = records.findById(id)
val updated = records.updateById(id, newName)

// 内置连接池会让已注入的仓储加入当前事务。
database.transaction {
    val user = records.findById(id)
    if (user != null) records.updateById(id, newName)
}
```

生成仓储的独立 `findById` 使用表映射提供的显式投影、主键绑定和逻辑删除条件。PostgreSQL 用单条语句的隐式事务读取并检查连接已回到空闲状态，省去单独的 `BEGIN` 和 `COMMIT`。未实现 `SingleReadConnection` 的驱动沿用显式事务。

[SqlTable.findById](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/repository/SqlRepository.kt) 按表映射和内置方言分别延迟构造主键查询，重复调用只重新绑定当前主键。自定义方言每次重新生成 SQL。结果列名和顺序完全一致时复用表映射的列索引，列顺序变化时按实际列名重新校验和映射。不会缓存主键值、结果行或登录身份。这项复用独立于 PostgreSQL 的连接级匿名语句。

`postgres` 和 `postgresAsync` 默认关闭 `reusePrimaryKeyReads`。示例后端直连自己的普通表及 013 的只读会话视图，显式开启此选项。首次读取或 SQL 改变时，同步驱动用 `PQexecParams`、异步驱动用 `PQsendQueryParams` 在同一次往返中解析并执行。只有上一条独立读取成功且 SQL 相同时才复用该连接的匿名语句，重新绑定本次参数。匿名语句的生命周期见 [PostgreSQL 扩展查询协议](https://www.postgresql.org/docs/17/protocol-flow.html#PROTOCOL-FLOW-EXT-QUERY)。主键读取仅在上次独立读取成功、会话空闲、套接字没有待读数据或错误时省去下一次借用的 `DISCARD ALL`。事务、其他 SQL 或失败会清除复用标记。借用后发生断线仍然不会自动重试。

只在可保证主键读取不修改会话的直连环境启用。使用事务级连接代理，或读取涉及可能改变会话的视图、函数或行级安全策略时保持关闭。基于示例接入这些环境时，移除 [BackendStorage.kt](../../samples/backend/src/nativeMain/kotlin/io/kotandem/app/backend/bootstrap/BackendStorage.kt) 中的显式开启。命名 SQL、写入和已有事务内的查询保持原有执行方式。

默认调用沿用 [REQUIRED 传播规则](#事务传播与声明式事务)。自定义 `Database` 可以显式使用 `GeneratedUserRecords(this)` 绑定当前 `SqlSession`。

- 每个模块登记一个 `src/commonMain/kotlin` 下的持久化包。只解析该包目录的顶层实体与接口，使用显式导入，不支持继承、泛型、别名和方法重载。编译工具不进入原生服务端。
- 实体使用主构造器 `val`，支持 `String`、`Int`、`Long`、`Boolean` 及可空形式。仅允许一个非空 `@Id`。属性名默认由驼峰转为小写下划线形式，可用 `@ColumnName("profile_image")` 指定列名。模式、表和列名使用小写字母开头的标识符。
- 只生成接口声明的挂起方法。按主键调用时，第一个参数与主键属性同名同类型。`findById`、`deleteById`、`updateById` 返回可空实体，`insert` 返回非空实体。新增可指定主键，更新至少传一个 `@Writable` 字段。除主键和旧版本外，单行写入参数必须与可写属性同名同类型。示例接口只开放查询和改名，头像只读。
- 按单字段等值分页使用 `findBy<Field>`，例如 `suspend fun findByUsername(username: String, limit: Int, offset: Long): List<UserEntity>`。空值匹配使用 `IS NULL`。需要组合条件时使用下方的动态查询。
- [生成器](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Repositories.kt) 在构建时校验声明、列名、方法签名和可写范围。编译不连接数据库，也不创建或迁移表。[数据库迁移](../../samples/backend/sql) 单独管理。新增时未提供的普通列由数据库默认值及约束决定。

**动态查询与分页**　[仓储](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/repository/SqlRepository.kt) 接受生成或手写的 `SqlTable`。普通列表用 `list(limit, offset)`，需要下一页位置时用 `page(size, offset)`。两者都接受同一套[筛选条件](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/repository/Selection.kt)。

```kotlin
val users = UserEntityTable
val page = database.transaction {
    repository(users.mapping).page(size = 20, offset = 0) {
        inList(users.id, listOf("10001", "10002"))
        or {
            like(users.username, "Ada%")
            isNull(users.avatar)
        }
        orderBy(users.username)
    }
}
val rows = page.items
val next = page.nextOffset
```

- 条件默认按 AND 连接，`and { }`、`or { }` 可嵌套，空组报错。支持 `eq`、`ne`、`gt`、`ge`、`lt`、`le`、`like`、`isNull`、`isNotNull` 及 `inList`。等值和不等值的空参数分别对应 IS NULL 和 IS NOT NULL。IN 最多接收 1000 个候选值，空集合不匹配任何记录，集合中的 null 会单独匹配空值。
- 页大小默认为 50，允许 1 至 1000，偏移量非负。按未显式排序的主键补足顺序。`page` 多读取一行判断是否还有下一页，末页的 `nextOffset` 为 null，不查询总数。跨请求写入可能改变偏移位置，需要游标时可按主键排序并用 `gt` 续读。
- 若要让生成仓储返回分页结果，显式导入 `io.kotandem.data.repository.Page`，把 `findBy<Field>` 的返回类型声明为 `Page<实体类型>`。原有的 `List` 签名仍有效。

**多表关联**　下例假设应用还声明了笔记实体 `NoteEntity`，其中 `userId` 与用户主键同为 `String`，`id` 是笔记主键。可运行的数据库用例见 [RepositoryQueryTest](../../kotandem-data-postgres/src/postgresTest/kotlin/io/kotandem/data/postgres/connection/RepositoryQueryTest.kt)。

```kotlin
val users = UserEntityTable
val notes = NoteEntityTable
val results = database.transaction {
    repository(users.mapping)
        .leftJoin(notes.mapping, users.id, notes.userId) {
            isNotNull(notes.body)
        }
        .page(size = 20) {
            eq(users.id, userId)
            orderBy(notes.id, descending = true)
        }
}
for ((user, note) in results.items) {
    // 没有符合条件的笔记时，仍会返回用户，note 为 null。
}
```

`innerJoin` 返回左右实体对，`leftJoin` 通过右表主键判断是否存在关联记录。连接块的附加条件进入 ON，列表或分页块中的条件进入 WHERE。按关联结果行分页，同一用户有多条笔记时会出现多行。可从任一已加入的表继续等值关联，连接键类型须一致，各表映射不能共用列对象。

**字段投影与统计**　假设投票实体 `VoteEntity` 的 `noteId` 指向笔记主键。下面按每篇笔记的投票数降序分页，无人投票时计为零。查询只取笔记编号和票数。

```kotlin
val votes = VoteEntityTable
val hits = countOf(votes.id)
val ranking = database.transaction {
    repository(users.mapping)
        .innerJoin(notes.mapping, users.id, notes.userId)
        .leftJoin(votes.mapping, notes.id, votes.noteId)
        .select(notes.id, hits) { this[notes.id] to this[hits] }
        .page(size = 20) {
            eq(users.id, userId)
            orderBy(hits, descending = true)
        }
}
```

- `select` 的映射块可直接构造业务结果。读取和排序复用所选表达式对象。左连接右侧的非空列用 `getOrNull(votes.id)` 接收未匹配的行。只选普通列时保留每行，混合聚合时按所选普通列分组，用分组列补足分页顺序。
- [聚合函数](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/repository/Projection.kt) 中，`countOf()` 统计行数，`countOf(column)` 统计非空值，`countDistinct(column)` 统计不同的非空值。只需要总数时，直接调用 `joined.count()` 或 `joined.count(votes.id)`，可附加筛选块。
- 对整数列使用 `sumOf`、`averageOf`、`minimumOf` 和 `maximumOf`。没有非空值时结果为 null。总和读为 Long，超范围时抛错，平均值读为 Double。窗口函数、HAVING 和更复杂的数据库表达式可用命名 SQL。

**批量写入**　仓储接口可按需声明 `suspend fun insertAll(rows: List<Member>): Int` 或 `suspend fun updateAll(rows: List<Member>): Int`。生成器从实体读取主键和全部 `@Writable` 字段。需要选择部分字段时可在仓储内部使用下方的写法。

```kotlin
val count = database.transaction {
    repository(MemberTable.mapping).updateAll(members, key = { it.id }) { member ->
        set(MemberTable.displayName, member.displayName)
    }
}
```

单批最多 1000 行和 65535 个绑定参数，每行必须提供相同的可写列。空列表返回 0。非空批次执行一条参数化 INSERT 或 UPDATE。更新时拒绝重复主键和空赋值，跳过缺失或已逻辑删除的行，返回实际匹配数。需要全部命中时在事务内用 `check(count == members.size)` 触发失败回滚。

**托管字段**　以下示例沿用上面的注解包，省略导入和 KDoc。各项独立启用，每项最多声明一次，不能与主键或可写字段重叠。

```kotlin
@Entity("documents", "demo")
internal class Document(
    @Id val id: Long,
    @Writable val title: String,
    @Version val revision: Long,
    @SoftDelete val removed: Boolean,
    @CreatedAt val created: Long,
    @UpdatedAt val updated: Long,
)

@Repository(Document::class)
internal interface Documents {
    suspend fun updateById(id: Long, revision: Long, title: String): Document?
    suspend fun deleteById(id: Long, revision: Long): Document?
}
```

- `@Version` 从 0 开始。更新或删除时，第二个参数传入读到的版本号。仓储在同一条 SQL 中匹配主键和版本，更新或逻辑删除成功后版本加一。记录不存在、已删除或版本过期均返回 null。版本表禁用 `updateAll`。
- `@SoftDelete` 初始化为 false。删除返回标记为 true 的记录，原主键仍被占用。仓储自动过滤已删除行，右表条件进入 ON。未声明此注解的表仍执行物理删除。
- `@CreatedAt` 和 `@UpdatedAt` 写入 PostgreSQL 语句开始时的 Unix 毫秒数。同一批次共享时间，更新和逻辑删除只刷新后者。
- 手写表映射可传入 [ManagedColumns](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/repository/ManagedColumns.kt)。命名 SQL 和直接执行的 SQL 须自行处理过滤、版本校验和时间字段。已有表需单独迁移并补齐历史值。示例用户表的订阅版本仍由数据库触发器维护。

**命名 SQL**　复杂查询和事务步骤放在 [src/commonMain/sql](../../samples/backend/src/commonMain/sql)。执行 `./gradlew -PkoTarget=jvm generateBackendSql` 可单独生成 `samples/backend/build/generated/kotandem/sql/GeneratedQueries.kt`。

每个 SQL 文件声明一条语句。以 [userVersion.sql](../../samples/backend/src/commonMain/sql/users/userVersion.sql) 为例。

```sql
-- name: userVersion :oneOrNull
-- params: id:String
-- columns: revision:Long transaction_id:String
SELECT revision, xmin::text AS transaction_id
FROM kotandem.users WHERE id = :id;
```

生成后用 `database.transaction { userVersion(id) }` 调用。参数和列支持 `String`、`Int`、`Long`、`Boolean` 及可空形式。列别名由下划线转换为 Kotlin 驼峰属性。`:one` 要求恰好一行，`:oneOrNull` 只接受零行或一行，`:many` 返回列表，`:exec` 用于无结果命令。禁止把客户端输入拼接到 SQL 中。

[生成器](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Sql.kt)检查声明、参数引用和单语句边界。编译不连接数据库。列名通过 libpq 元数据在运行时核对，空值、类型和基数在读取时校验。数据库语法、表结构和并发语义需要用临时 PostgreSQL 验证。

- 默认最多 4 条连接，排队上限 5 秒。每次事务只在当前协程使用会话。不要并发共享、手动提交或在事务中等待外部网络服务。
- 只使用应用定义的 SQL。外部值使用 [PQexecParams](https://www.postgresql.org/docs/17/libpq-exec.html) 独立绑定，结果按列顺序完整复制为可空文本，适合有界查询。显式事务后的连接默认在下次复用前执行 `DISCARD ALL`。仅[显式批准的完整事务](#资料写事务的会话复用)可以跳过这一步。
- 连接和语句分别配置 5 秒超时。当前 libpq 在 IO 调度器上同步执行，取消无法立即中断正在进行的原生调用。提交前观察到取消或异常时尝试回滚并丢弃连接。提交期间断线可能导致结果未知，禁止自动重放写操作。远程数据库的网络故障、TLS 和生产负载尚未验收。

### 资料写事务的会话复用

示例配置 `kotandem.datasource.default.reuseProfileTransaction` 和环境变量 `KOTANDEM_PG_REUSE_PROFILE_TRANSACTION` 只接受 `true` 或 `false`，默认关闭。预检显示 `pg_reuse_profile_transaction`，表示配置意图。启用只适用于受信任的直连 PostgreSQL。逐条审核 [SQL 清单](../../samples/backend/src/nativeMain/kotlin/io/kotandem/app/backend/bootstrap/BackendStorage.kt)、[014 函数](../../samples/backend/sql/014_idempotency_lookup.sql)、触发器及行级安全策略，确认所有参数下都不会留下会话状态。事务代理、临时对象、会话级锁、角色或设置变更均不适用。变更数据库函数或策略前先关闭选项并重启，让原有物理连接退出。

驱动在创建池时复制 `reusableTransaction` 列表。示例默认仅批准 READ COMMITTED 事务中的三条参数化语句，按顺序为合并查重、普通改名和保存响应。仅在完整 SQL 文本及顺序一致、提交已确认、连接空闲且套接字没有待读数据或错误时，才省去下次借用的重置。每次请求仍独立认证、授权、绑定参数和执行事务。旧库、幂等重放、版本更新、额外失效事件、保存点、回滚或不匹配的 SQL 走常规清理，连接不可用时淘汰。清单独立于生成器，SQL 变化后需重新审核。

可选的 `kotandem.datasource.default.prepareProfileTransaction` 对应 `KOTANDEM_PG_PREPARE_PROFILE_TRANSACTION`，仅接受 `true` 或 `false`，预检字段为 `pg_prepare_profile_transaction`。默认关闭。必须同时开启 `reuseProfileTransaction`。仅 test 环境还可以叠加 `combineProfileRename`，按对应的两条语句清单准备计划。压测时同时传入 `--reuse-profile-transaction --prepare-profile-transaction --combine-profile-rename`，结果标记为 `combined_profile_rename`，不参与正式验收。建议先用相同负载比较，开启后重启。回退时关闭预编译即可，保留会话复用，无需迁移。

调用驱动时，`postgres` 和 `postgresAsync` 的 `prepareReusableTransaction = true` 要求非阻塞连接和非空审核清单。仅在 READ COMMITTED 按顺序命中的前缀上，驱动用清单位置命名计划。每条语句在每个物理连接首次命中时多一次准备往返，后续发送本次参数，业务 SQL 仍按实际执行次数记录。参数类型、返回列和访问对象必须稳定。勿在清单或其调用的触发器、函数内修改或释放计划，也不要使用保留的 `kotandem_tx_` 名称。重置连接时同步清空准备状态。准备或执行出错走原事务失败路径，不自动重放写入。频繁重置、短连接或参数分布差异较大的负载可能变慢。

另有独立的[改名并保存幂等响应实验](../../samples/backend/src/commonMain/sql/idempotency/renameAndSave.sql)。仅在 test 环境显式开启事务复用并审核两条语句的清单后，可再设置 `kotandem.datasource.default.combineProfileRename` 或 `KOTANDEM_PG_COMBINE_PROFILE_RENAME` 为 `true`。默认关闭，预检显示 `pg_combine_profile_rename`，切换时需重启。仅固定池、014 可用、无缓存失效回调的本人普通改名尝试合并写入。业务授权和输入校验通过后，仓储用公开 DTO 的序列化器预编码无头像响应。更新行的 ID、用户名符合预期且头像为空时，同一语句才写入幂等记录。若未写入或实际 RPC 响应与预编码不同，事务会在提交前保存实际响应，额外语句会让这次会话复用失效。任一步失败都会回滚。关闭选项并重启可恢复分步写入，无需回退迁移。

## Redis 缓存与共享限流

默认关闭。启用后，使用同一套 PostgreSQL 数据和同一 Redis 命名空间的实例共享用户资料缓存。账号模式还会共享注册与登录额度。客户端和订阅协议无需修改。

### 在临时环境验收

在 PostgreSQL 验收所需工具之外，确保 `redis-server` 和 `redis-cli` 在 PATH 中。执行以下命令即可自动启动临时数据库和私有 Redis，结束后回收进程。测试使用临时 Unix 套接字，并在独立实例上启用带临时密码的回环 TCP 端口验证文件配置，不读取现有实例的配置。

```sh
./build.sh redis
```

[专项验收](../../tools/test_redis.py)包含二进制读写、过期、并发计数、跨实例改名、外部 SQL 更新、回滚、缓存损坏、同一登录名跨实例超限以及 Redis 停止后的降级。原有 `smoke`、`postgres`、`sync` 不需要 Redis。

### 在后端启用

资料缓存需要 PostgreSQL 的 `001` 和 `003` 迁移，账号模式另需 `002`。在启动后端前同时设置以下两个变量。示例路径应替换为实际的受信任 Unix 套接字绝对路径。

```sh
export KOTANDEM_REDIS_SOCKET=/run/redis/kotandem.sock
export KOTANDEM_REDIS_NAMESPACE=demo
```

- 套接字路径最多 103 个 UTF-8 字节。命名空间为 1 至 48 位小写字母、数字、下划线或短横线。同一组实例应使用相同配置。不同数据库和环境必须隔离命名空间，恢复历史备份后切换新命名空间。
- 也可配置 `redis.transport: tcp`、`host`、`port`、`namespace`，对应 `KOTANDEM_REDIS_` 前缀。Unix 和 TCP 两种方式互斥，均支持 `password` 和 `database`。每条新连接先完成可选 AUTH 和 SELECT，再发送业务命令。TCP 未实现 TLS、ACL 用户名或集群发现，仅在可信私有网络或本机使用。
- [原生适配器](../../kotandem-cache-redis/src/nativeMain/kotlin/io/kotandem/cache/redis/store/Redis.kt)复用 Ktor Network，使用 [RESP2](https://redis.io/docs/latest/develop/reference/protocol-spec/) 的有限命令集。每个适配器按需创建并复用最多 8 条连接，每条连接同时只执行一条命令，含等待在内超时 1 秒。读完完整响应才归还连接，超时、取消和协议错误会淘汰连接。失败命令不自动重放，后续请求可重新建连。关闭适配器时释放空闲连接，借出的连接在归还时关闭。
- 账号模式下可用 `redis.profileCache: false` 或 `KOTANDEM_REDIS_PROFILE_CACHE=false` 让资料直查 PostgreSQL，继续使用 Redis 共享注册与登录额度。此时只需 `001` 和 `002`，订阅仍需 `003`。该开关只接受 `true` 和 `false`，默认跟随 Redis，单独设置不会启用 Redis。`--check-config` 中的 `profile_cache` 表示资料缓存实际是否启用。
- 可选的 `redis.profileInvalidation: true` 或 `KOTANDEM_REDIS_PROFILE_INVALIDATION=true` 需要 PostgreSQL、已启用的资料缓存和迁移至 `010` 的库。默认关闭，修改后重启。离线预检只显示 `profile_invalidation` 布尔值，正式启动才只读检查表结构。
- 不再使用 Redis 时，先关闭资料失效中继，再设置 `redis.enabled: false` 或移除整组配置后重启所有实例。仅移除一个变量会导致启动时配置校验失败。

### 一致性与失败处理

[用户资料仓储](../../samples/backend/src/commonMain/kotlin/io/kotandem/app/backend/repository/CachedUsers.kt)只缓存通过资源归属校验的 `user.get` 结果。每次先从 PostgreSQL 读取当前版本号和行版本标记 [xmin](https://www.postgresql.org/docs/17/ddl-system-columns.html)，再使用带用户 ID 和版本的键访问 Redis。未命中时重新在同一条 SQL 中读取资料和对应版本。旧查询即使延迟回填也不会覆盖新键。未提交和回滚的更新不会切换可见版本。

每个值最多 64 KiB，过期时间 30 秒。默认让旧键自然过期。命中时仍需一次数据库版本查询，未命中时需要两次查询。该方案优先保证读到已提交版本。可用[本机基准](#资料查询基准)比较缓存开销。写入、订阅历史、角色和会话校验直接访问 PostgreSQL。

| 情况 | 处理方式 |
|---|---|
| 未配置 Redis | 资料直接查库，注册与登录按进程限流 |
| 值缺失、损坏或用户 ID 不匹配 | 从数据库读取并尝试回填 |
| Redis 读取失败或写入失败 | 返回数据库结果，记录缓存故障计数 |
| 账号模式下 Redis 限流操作失败 | 注册与登录返回 `503 service_unavailable`，已登录用户可继续查资料和注销 |
| 共享额度耗尽 | 返回 `429 rate_limited`，拒绝请求不延长窗口 |

共享计数通过 [Redis Lua 脚本](https://redis.io/docs/latest/develop/programmability/eval-intro/)在一个有期限的哈希中同时检查全局和登录名额度。该键被淘汰或 Redis 丢失数据会重置窗口，部署时应避免计数键被提前淘汰。实例之间没有共享密码计算信号量。

### 可选的跨实例资料缓存失效

开启后，各实例仍先查 PostgreSQL 版本，再查本地缓存（最多 256 项、10 秒）与共享 Redis。所有实例应使用同一 Redis 地址、库号与命名空间，并允许 `DEL`、`PUBLISH` 和 `SUBSCRIBE`。Redis Pub/Sub 的频道按命名空间隔离，不同环境须使用不同命名空间。

1. `v1.user.update` 锁定旧版本，将资料修改、幂等响应和旧缓存键事件放在同一事务内。入队失败时全部回滚。事件只携带旧键，含用户 ID，需限制表与频道的访问权限。
2. 每个实例的[中继](../../samples/backend/src/nativeMain/kotlin/io/kotandem/app/backend/bootstrap/ProfileInvalidation.kt)只领取 `profile.invalidate.<namespace>.<database>` 主题。删除共享旧键后广播键名，各订阅者只清本地层。空队列每 500 毫秒检查一次。其他消费者也应限定主题，避免全量领取。
3. [收件记录](../../samples/backend/sql/010_inbox.sql)按消费者和消息 ID 去重。Redis 操作期间会占用一个数据库连接。删除或发布失败时回滚收件记录，退避重试，累计 10 次失败后转死信。恢复后可调用 `requeueDeadLetter`。收件记录不会自动清理，归档前须确认对应消息已不能重投。

Redis 与 PostgreSQL 不能一起回滚。中继在收件事务提交前崩溃可能重复删除和广播，两项操作均可重复。订阅断线可能漏收消息，直接执行 SQL 更新也不会经仓储入队。数据库版本校验仍然生效，晚到的旧键回填会自然过期。`./build.sh redis` 使用临时实例验证回滚、双进程失效、删除与发布失败重试、重启去重。

### 资料查询基准

[基准脚本](../../tools/benchmark.py)使用回环 HTTP、演示令牌和固定用户，比较内存、PostgreSQL 直查和 PostgreSQL 加 Redis 的 `v1.user.get`。只启动临时实例，外部工具要求与 `./build.sh redis` 相同。默认只测内存，不需数据库。

```sh
./build.sh one backend macosArm64
python3 tools/benchmark.py macosArm64 --storage all --workers 4 --warmup 10 --requests 1000
```

目标名需与本机产物一致。测发布版时构建命令追加 `release`，脚本追加 `--variant release`。每个工作线程复用一条连接，预热后共同开始计时。每组共执行指定数量的正式请求，逐个验证状态和资料，按行输出 JSON。吞吐量包含客户端校验时间。延迟从发起请求算到读完响应，以毫秒计。P50、P95、P99 和 P99.9（`p99_9_ms`）取排序后向上取整的秩，`at_least_1ms` 统计舍入前耗时至少 1 ms 的正式请求数。Redis 命中和未命中数包含预热。单独测某条路径可选 `--storage memory|postgres|redis`。

示例后端的 Linux ARM64 release 使用 4 KiB 的 Kotlin/Native 固定块分配页，以减少常驻内存。其他目标和 debug 构建沿用编译器默认值。分配页与操作系统页大小、运行时 GC 触发点相互独立。小页可能增加回收成本，部署前请按真实负载对照[第十三轮实测](../engineering/archive/performance-history.md#第十三轮监控开销与发布构建)。

可用 `-PkoBackendPageKiB=4`、`8` 或 `16` 显式指定大小。`-PkoBackendSmallPages=true` 仍选择 16 KiB，和其他页大小同时使用会报错。未指定 `koBackendPageKiB` 时，传 `-PkoBackendSmallPages=false` 可恢复编译器默认值（当前为 128 KiB）。各配置共享同一产物路径，切换前应先保存对照文件。

```sh
# 同一版本恢复编译器默认页，再切回 Linux ARM64 的发布设置
./gradlew -PkoTarget=linuxArm64 -PkoBackendSmallPages=false :backend:linkReleaseExecutableLinuxArm64
./build.sh one backend linuxArm64 release
```

同机对照可选 `--storage postgres` 或 `--storage memory`。每轮重新启动各服务并轮换顺序。默认各线程共享一个 Python 解释器，传入 `--processes` 可为每个并发客户端单独启动一个进程，进程启动和预热不计入吞吐。参见[同机基准记录](../engineering/archive/performance-history.md)。可重复传入 `--compare-native` 指向已保存的可信同目标、同变体可执行文件，名称取文件名去掉扩展名。添加 `--fastapi` 才需要额外安装 Python 依赖。以下命令假设已有当前版本的 release 产物和一份旧版副本。

```sh
python3 -m venv /tmp/kotandem-bench
/tmp/kotandem-bench/bin/python3 -m pip install fastapi==0.119.1 uvicorn==0.35.0 'psycopg[binary]==3.2.13' psycopg-pool==3.2.8
/tmp/kotandem-bench/bin/python3 tools/benchmark.py macosArm64 --variant release --storage postgres \
  --compare-native /tmp/before.kexe --fastapi --rounds 3 --workers 4 --warmup 100 --requests 2000
```

`ready_ms` 从启动服务进程前计至测试端读到就绪事件，包含启动准备和约 1 ms 精度的日志检查。未清空操作系统文件缓存。`rss_after_kib` 为请求结束、进程退出前的单次 RSS，无法采样时为 null。Linux 上的 `threads_after` 为同时读取的后端线程数，其他平台或读取失败时为 `null`。该值不含数据库进程，也不代表峰值。可加 `--idle-seconds 2` 在客户端退出两秒后再采集 `rss_idle_kib`，默认跳过第二次采样。Linux 还会在进程退出前读取 `/proc/<pid>/status` 中的 `VmHWM`，写入 `rss_high_water_kib`，覆盖启动、预热、测量和可选的空闲阶段。其他平台或无法读取时为 `null`。回归检查仍使用 `rss_after_kib`。

Linux ARM64 和 x86-64 的 64 位 Python 可用以下命令诊断只读 RPC 的耗时分布。

```bash
python3 tools/benchmark.py linuxArm64 --variant release --storage postgres --processes \
  --workers 4 --warmup 100 --requests 14000 --socket-timing
```

`--socket-timing` 让客户端在读取 HTTP 响应前用 `MSG_PEEK` 取得 Linux `SO_TIMESTAMPNS` 接收时间戳，之后照常读取并校验完整响应。报告中的 `socket_timing` 排除预热请求，分两段统计。

- `to_first_byte` 从开始发送请求计至首个响应字节到达客户端内核，包括客户端构造和发送请求、网络、服务端排队与执行。
- `after_first_byte` 从每次请求的单调时钟总耗时扣除前一段，包含客户端唤醒、探针开销及读取余下数据。两段的 P99 不能直接相加。
- `slow_count` 统计总耗时至少 1 ms 的请求。`slow_mean_to_first_byte_ms` 和 `slow_mean_after_first_byte_ms` 是这批请求各段的均值，无慢请求时均为 `null`。

`server_scheduler` 在采样结束后汇总后端存活线程的 `/proc/<pid>/task/<tid>/schedstat`。`threads` 是线程数，`cpu_ns` 为累计占用 CPU 时间，`runqueue_ns` 为可运行但尚未获得 CPU 的累计等待时间，`timeslices` 为调度时间片数。数值包含启动和预热，不含已退出线程。多个线程的等待可以重叠，不能按请求数相除作为单次请求耗时。内核未启用相关统计时等待值可能为零。无法读取完整计数或观察到线程集合变化时该项为 `null`。

接收时间戳使用系统实时时钟，运行中应避免校时跳变。读不到时间戳、时间戳超出观测区间或首段超过总耗时会中止诊断。探针会改变客户端时序，不支持同时对照其他后端。[验收工具](../../tools/check_benchmark.py)拒绝含此字段的报告，正式测量时请移除该选项并单独保存结果。

**Native 回环事件循环对照**

在对应架构的宿主分别构建普通 release 和[独立回环探针](../../samples/backend/src/eventLoopProbe/kotlin/io/kotandem/app/backend/bootstrap/EventLoopProbe.kt)。以下示例适用于 Linux ARM64。macOS ARM64 将目标与任务后缀分别换成 `macosArm64` 和 `MacosArm64`。

```sh
./build.sh one backend linuxArm64 release
./gradlew -PkoTarget=linuxArm64 -PkoBackendEventLoopProbe=true :backend:linkEventLoopProbeReleaseExecutableLinuxArm64
probe=samples/backend/build/bin/linuxArm64/eventLoopProbeReleaseExecutable/backend-event-loop.kexe
baseline=samples/backend/build/bin/linuxArm64/releaseExecutable/backend.kexe
python3 tools/test_event_loop.py linuxArm64 "$probe" "$baseline" --streams
python3 tools/benchmark.py linuxArm64 --variant release --storage postgres --event-loop-probe "$probe" \
  --processes --workers 4 --warmup 100 --requests 14000 --rounds 4
```

默认对照普通 CIO 和探针。比较两版探针时，先把旧版可执行文件保存在构建目录之外，再在上述 `benchmark.py` 命令中追加 `--event-loop-baseline "$previous_probe"`，其中 `previous_probe` 是旧版路径。两端均须通过探针启动标记检查，输出分别标记为 `event-loop-baseline` 和 `event-loop`，每轮交换启动顺序。两个路径指向同一文件时拒绝运行。

探针使用 Linux epoll 或 macOS kqueue 驱动非阻塞套接字和 Ktor CIO 的 HTTP 解析管线。每条连接登记一次读写事件，每批最多处理 32 个就绪事件。本地和跨线程任务在各自队列中按入队顺序恢复，均有积压时交替处理，每批最多 64 个任务。网络线程准备休眠时复查跨线程队列，工作线程仅在需要时通过管道唤醒。网络线程共享 4 KiB 读取暂存区，挂起前先复制到各连接的输入通道，发送缓冲区按连接独立。请求通过[引擎适配器](../../kotandem-server/src/socketMain/kotlin/io/kotandem/server/transport/NativeCall.kt)交给与 CIO 相同的 Ktor 应用。第三个参数给出普通后端时，[回归脚本](../../tools/test_event_loop.py)会创建临时 PostgreSQL 库，跨两个进程检查真实凭证、越权拒绝、追踪标识、幂等重放和注销。使用 013 视图时需要 PostgreSQL 15 或更新版本。

混合读写可按下面的命令独立运行。注册和登录在另一个探针进程完成，正式计时包含每次业务请求的认证和授权。探针的并发账号请求和普通 PostgreSQL 池操作共用专用工作线程，数量为连接池容量与 4 的较小值。内存模式不创建这组线程。数据库的 `workerDispatcher` 必须能处理同步建连和短轮询，调用方在数据库关闭后释放它。未传入时仍使用 `Dispatchers.IO`。

```sh
python3 tools/test_soak.py linuxArm64 --variant release --storage postgres --event-loop-probe "$probe" \
  --processes --accounts 4 --workers 8 --hot-percent 80 --pool-size 4 --hours 0.006 \
  --refresh-seconds 3 --reuse-profile-transaction
```

仅在 test 环境绑定 `127.0.0.1` 随机端口，最多 32 条连接，空闲超时 10 秒。支持 `/rpc/` 有限长度响应、健康检查、`/ready` 和 HTTP/1.1 的 `/events/` 分块 SSE、`/sync/` WebSocket。仅对 HTTP/1.1 RPC POST 接受 `Expect: 100-continue`，其他预期返回 417。SSE 在对端关闭写端时取消，普通请求仍可在半关闭后读取响应。`--streams` 需要 Python 的 `websockets` 包（已验证 13.1），覆盖连续重连、订阅鉴权、游标续传、确认和停机。省略该参数可单独运行普通 HTTP 测试。不支持任意协议升级、Redis、OTLP 和池重载。普通入口仍使用 CIO。升级 Ktor 时须在两个平台重新验证内部解析接口，禁止将探针作为部署入口。混合测试限 60 秒，不与其他诊断叠加。只读对照两侧和混合探针均标记 `event_loop_comparison`，[门槛检查](../../tools/check_benchmark.py)会拒绝这些记录。数据见[第二十三轮引擎对照](../engineering/archive/performance-history.md#第二十三轮完整账号链路与原生事件循环)和[第二十四轮探针对照](../engineering/archive/performance-history.md#第二十四轮响应编码与数据库轮询)。

**Linux Native GC 暂停诊断**

单独构建[诊断入口](../../samples/backend/src/gcProbe/kotlin/io/kotandem/app/backend/bootstrap/GcProbe.kt)，在对应架构的 Linux 主机上运行。下面以 ARM64 为例，x64 使用 `linuxX64` 和 `linkGcProbeReleaseExecutableLinuxX64`。默认构建不包含该入口。

```sh
./gradlew -PkoTarget=linuxArm64 -PkoBackendGcProbe=true :backend:linkGcProbeReleaseExecutableLinuxArm64
probe=samples/backend/build/bin/linuxArm64/gcProbeReleaseExecutable/backend-gc-probe.kexe
python3 tools/benchmark.py linuxArm64 --variant release --storage postgres --processes \
  --workers 4 --warmup 100 --requests 14000 --gc-probe "$probe"
python3 tools/test_soak.py linuxArm64 --variant release --storage postgres --processes \
  --accounts 4 --workers 8 --pool-size 4 --hot-percent 80 --hours 0.0013 --gc-probe "$probe"
```

`--gc-probe` 仅传入自己构建的可信可执行文件。采样协程每次读取最新的 `GC.lastGCInfo` 后等待 1 ms，只向标准错误写入采样标记、序号、两次全线程暂停的起止时间、回收前后 Kotlin 堆字节数和回收对象数。调度延迟可能跳过回收周期。`gc_timing.observed_epochs` 是实际采样的周期数，`missed_epochs` 是首末序号之间漏掉的数量。观察包含预热和退出前的时间，未读到周期时诊断失败。

客户端在同一 Linux 内核下用单调时钟记录正式请求区间。`read` 和 `write` 分别报告总数 `requests`、与暂停有交集的请求数 `overlapping`、耗时至少 1 ms 的请求数 `slow` 以及其中与暂停有交集的数量 `slow_overlapping`。同一请求跨多个暂停只计一次。`slow_overlap_ms` 累加每个慢请求与暂停的交集，可与这批请求总耗时 `slow_total_ms` 比较。同一暂停会影响多个并发请求，交集不表示因果，也不含等待线程进入安全点的时间。

在上面的命令中追加 `--gc-heap-mib 5 8 16` 可以单独指定最小、初始目标和最大目标堆，按非递减顺序传入 1 至 256 的整数，单位 MiB。仅诊断入口接受这些值，保留自动调堆。最大目标堆无法限制进程 RSS。`--gc-trigger-percent` 可独立指定回收触发点。两类实验都需要用普通 release 对照吞吐、P99 和峰值内存。

| `gc_timing` 字段 | 含义 |
|---|---|
| `requests_including_warmup`、`epochs_per_10k` | 用业务请求数加只读预热次数作分母，折算每万次请求观测到的回收周期。进程启动、采样器和停机也会产生分配 |
| `swept_objects_per_request` | 回收对象数除以上述分母，未包含仍存活的对象。发现周期间缺号时为空 |
| `inter_gc_bytes_per_request` | 下一轮回收前与上一轮回收后的堆差值累计，再除以上述分母。只反映周期之间的堆增长，分页复用和并发回收会影响结果，不能换算为实际分配字节数。缺号、差值为负或不足两轮时为空 |
| `gc_thread_cpu_ms` | 负载结束时从 Linux `/proc` 读取仍在运行的主 GC、定时和终结线程累计 CPU 时间。无法识别时为空。业务线程协助回收和排队等待未计入 |
| `read.p99_excluding_pause_ms`、`write.p99_excluding_pause_ms` | 从每次请求中扣除与已观测暂停的交集后重新计算 P99。其他等待也可能与暂停重叠，不能据此预测关闭 GC 的结果 |

切换回收器只用于独立对照。下例用与本项目一致的 Kotlin/Native 2.4.10 构建 PMCS，保存产物后恢复默认 CMS，用相同触发点交替运行两者。切回默认构建时移除额外的 Gradle 属性。Linux ARM64 的 [GC 与分配对照](../engineering/archive/performance-history.md#第二十九轮对象分配与-native-回收器)记录了触发点、并发、回收器和内存之间的取舍。

```sh
./gradlew -PkoTarget=linuxArm64 -Pkotlin.native.binary.gc=pmcs :backend:linkReleaseExecutableLinuxArm64
comparison=$(mktemp -d)
cp samples/backend/build/bin/linuxArm64/releaseExecutable/backend.kexe "$comparison/pmcs"
./build.sh one backend linuxArm64 release
python3 tools/benchmark.py linuxArm64 --variant release --storage postgres --processes \
  --workers 8 --warmup 100 --requests 14000 --rounds 4 --gc-trigger-percent 90 --compare-native "$comparison/pmcs"
```

**PostgreSQL 热点更新锁采样**

```sh
python3 tools/test_soak.py linuxArm64 --variant release --storage postgres --processes \
  --accounts 4 --workers 8 --pool-size 4 --hot-percent 80 --hours 0.0013 --profile-locks
```

`--profile-locks` 用隔离数据库的独立 psql 连接每隔约 5 ms 查询 `pg_stat_activity`。观察覆盖客户端工作进程启动至退出。`profile_locks` 只记录采样次数 `snapshots`、符合当前示例改名 SQL 前缀的活跃会话累计数 `active_updates` 以及其中等待事务 ID 的 `transactionid` 和等待行锁的 `tuple`。同一等待可能反复出现，短暂等待也可能未被采到。更改示例的更新语句后需复核前缀匹配。

可在上面的命令中加 `--profile-commit-window`，也可单独使用。只在本次临时 PostgreSQL 集群开启提交时间戳，注册账号后安装早于历史触发器的行级 BEFORE UPDATE 触发器。只记录起始时间，按该行的 xmin 读取提交时间。报告 `profile_commit_window` 给出样本数和微秒级 P50、P95、P99。记录数与成功写入数不符、缺失提交时间戳或负间隔都会中止。该区间不含取得行锁前的等待，也未覆盖提交时间戳至真正释放锁之间的时间。触发器有额外开销，需在稳定的系统时钟下对照。

上述选项均用于独立短测。混合负载最长 60 秒，限制客户端保存的时序数据和采样日志。请分开运行 GC、套接字及数据库锁诊断，正式验收时关闭这些选项。[门槛检查](../../tools/check_benchmark.py)拒绝带诊断字段的记录。

主键读取与混合读写共用三个可选参数。`--gc-trigger-percent 51..100` 调节 GC 触发点，`--pool-size 1..256` 指定 PostgreSQL 连接池容量（限 `postgres` 和 `redis`），`--malloc-arenas N` 只在 Linux 设置 glibc 分配区上限，N 为正整数。参数只传给本轮被测的 Native 后端及 `--compare-native` 指定的后端。报告记录本次指定的 `gc_trigger_percent`、`pool_size`、`malloc_arenas`，未指定及其他语言参考服务均记为 `null`。回归检查要求三个参数和空闲时长均一致。实测见[第九轮基准](../engineering/archive/performance-history.md#第九轮主键读取峰值与混合负载计时)。

[主键读取](../../tools/benchmark.py)和[混合负载](../../tools/test_soak.py)均在报告的 `database` 中给出从服务就绪到最后一条 RPC 日志的累计计数差。只读取 Native 后端日志中的数值字段。监控关闭、缺失计数、计数倒退或 RPC 总数与客户端不符时返回 `null`。参考服务不提供此项。

- `rpc_total` 包含读取基准的预热或混合负载中的令牌刷新。数据库计数也包含同一时间窗内的健康检查和后台任务。
- 成功获取连接次数为 `pool_acquired_total`。仅当 `pool_timeouts_total` 和 `pool_cancelled_total` 都为零且成功次数大于零时，可用 `pool_wait_us_total / pool_acquired_total` 估算平均等待微秒数。等待计时止于获得池许可，不含调度、建连、重置会话或 SQL 执行。每次以整微秒累计，短等待可能记为零。
- `sql_total` 和 `sql_duration_us_total` 对应驱动层语句数与总耗时，`transactions_total` 和 `transaction_duration_us_total` 对应显式物理事务数与总耗时。两种耗时有重叠，语句数不含事务控制和会话重置，不能据此直接推算网络往返次数。

`server_cpu_ms` 按服务退出时累计回收的子进程用户态和内核态 CPU 时间增量计算，覆盖启动、预热、正式请求、可选空闲和关闭阶段。客户端和采样工具在取差值前已退出。只在预热量、请求数和空闲时长相同的情况下比较。

[FastAPI 参考服务](../../tools/benchmark_fastapi.py)只实现固定用户读取、演示令牌校验和相同的三列查询，未实现完整的监控、订阅或错误处理。

可分别用 `--pgx`、`--java` 和 `--ktor` 加入 Go、Java HttpServer 和 Kotlin/JVM Ktor 对照组。三组服务的构建仅在压测时需要，依赖与正式后端隔离。Go 使用独立的 [go.mod](../../tools/reference/go/go.mod)，Java 和 Ktor 共用[独立 Gradle 工程](../../tools/reference/ktor/build.gradle.kts)并共享仓库的版本目录。通过标准输入传入临时配置，服务只监听回环地址。四进程对照命令如下。

```sh
(cd tools/reference/go && go build -o build/pgx .)
./gradlew -p tools/reference/ktor installDist
./gradlew -PkoTarget=macosArm64 :backend:linkReleaseExecutableMacosArm64
/tmp/kotandem-bench/bin/python3 tools/benchmark.py macosArm64 --variant release --storage postgres \
  --pgx --java --ktor --fastapi --processes --workers 4 --warmup 1000 --requests 8000 --rounds 5 \
  --compare-native /tmp/baseline.kexe > performance.jsonl
python3 tools/check_benchmark.py performance.jsonl
```

在 Linux 上可以单独运行 `python3 tools/check_benchmark.py performance.jsonl --targets-for native`。它按 `backend` 选择 release 记录，逐条检查 P99 < 1 ms 且进程 VmHWM < 30,000,000 字节。混合读写还检查读、写各自的 P99 及请求、就绪和其他错误。使用 `test_soak.py --executable` 时将 `native` 换成对应的文件名去掉扩展名后的名称，并保持进程采样开启。缺少峰值时检查失败。该模式按报告中保留三位小数的延迟判定，1.000 ms 按未达标处理。参见[第十四轮实测](../engineering/archive/performance-history.md#第十四轮请求调度与同用户并发写入)。

### 新工程的原生服务端运行库

本地 SDK 模式生成的项目在构建服务端时读取以下 Gradle 属性。只有选定的 Native 服务端编译会引入对应的静态库。JVM 开发入口、共享契约、客户端、Room 与移动应用无需 Rust。已发布的旧版 Maven 插件不提供此入口。现有项目不会自动改写启动文件。

| `koRuntime` | 服务端实现 | 精简后体积预算 |
|---|---|---:|
| `minimal`（默认） | Kotlin/Native + CIO，无需运行库包 | 6 MB |
| `standard` | Rust 套接字与直接 RPC，按体积优化，通用 HTTP 由 Ktor 处理 | 8 MB，gzip 后 3 MB |
| `performance` | 同一传输按速度优化，PostgreSQL 工程默认包含读就绪监听 | 12 MB |

上述预算用于生成的问候服务。MB 按百万字节换算。两个 Rust 档位使用两个网络线程，最多接纳 2,048 个连接。PostgreSQL 版只在已有驱动可借用当前事件循环时接管读就绪等待，事务与连接池仍使用 Kotlin 驱动。设置 `koRuntimePostgres=false` 可使用 performance 的 HTTP 包。其他数据库、Redis、文件和订阅继续使用已有实现。Linux ARM64 的 Release 服务端沿用样例的 4 KiB 固定块分配页。

**构建和消费**

在 SDK 根目录由维护者生成目标包。首次构建需要已安装对应 Rust 目标和 Cargo 依赖。使用锁文件和 ThinLTO，HTTP 包关闭 PostgreSQL 特性。使用 `KOTANDEM_VERSION` 时应与生成工程的 SDK 版本相同。

```sh
python3 tools/native_runtime.py linuxArm64 standard
python3 tools/native_runtime.py linuxArm64 performance --postgres
```

产物位于 `build/runtime/`。每个 ZIP 只包含一个目标架构的静态库、C 头与互操作定义、匹配的 Kotlin 适配源文件和版本清单。应用开发者只需取得对应包和可信的 SHA-256，无需运行 Cargo。以下命令在新生成的工程根目录执行，`RUNTIME_SHA256` 由可信的构建记录提供。

```sh
./gradlew -PkoTarget=linuxArm64 -PkoRuntime=standard \
  -PkoRuntimeBundle=/opt/kotandem/runtime/ \
  -PkoRuntimeSha256="$RUNTIME_SHA256" \
  :server:linkReleaseExecutableLinuxArm64
```

`koRuntimeBundle` 可以指向本地 ZIP 或 HTTPS 直链，目录以斜杠结尾时自动追加 `kotandem-runtime-<SDK版本>-<目标>-<档位>-<http或postgres>.zip`。相对路径从生成工程根目录解析。可以按目标在 `gradle.properties` 中分别固定 `koRuntimeSha256.linuxArm64.standard.http` 等摘要。精确键优先。下载只接受直接返回 200 的 HTTPS 地址，不跟随重定向，不在 URL 中携带凭据或查询参数。首次离线构建应指定本地文件。校验失败会停止构建。只使用可信来源，包内的 Kotlin 代码参与应用编译。项目没有内置公共下载地址。

去掉运行库属性即可切回默认版。旧构建输出会留在工程的 `build/` 目录，可通过 `:server:clean` 清理。部署只需对应的服务端可执行文件和业务所需的配置、资源、平台依赖。保留未精简文件和调试符号用于排障。

**检查发布体积**

在 SDK 根目录运行下列命令。Linux 需要将 `llvm-strip` 或目标架构匹配的 GNU strip 放入 PATH。macOS 使用本机 strip 和临时签名，正式发布仍应执行发布签名流程。

```sh
python3 tools/check_native_size.py standard /path/to/server.kexe --output /path/to/server-small.kexe
python3 tools/test_native_runtime.py linuxArm64 build/runtime/kotandem-runtime-0.1.0-SNAPSHOT-linuxArm64-standard-http.zip
```

第一个命令在临时副本上移除符号，计算 gzip 级别 6 下的大小。超出预算返回非零状态。仅在通过且指定新输出路径时保存副本。第二个命令在匹配的宿主上从空目录生成工程，验证无 Cargo 构建、错误摘要和错误档位、符号隔离、切回默认档位及精简后的真实 RPC。体积检查与 [P99 和峰值内存验收](../engineering/archive/performance-history.md)分别执行。

**正式服务的可选 Rust 传输**

[服务入口](../../samples/backend/src/rustEngine/kotlin/io/kotandem/app/backend/bootstrap/RustServer.kt)通过 [Rust 套接字驱动](../../kotandem-server/src/rustMain/engine/src/lib.rs)监听配置地址。默认两个工作线程共享一个监听端口，各自持有就绪队列。通过 `kotandem.runtime.rustWorkers` 或 `KOTANDEM_RUST_WORKERS` 指定 1 至 4 个线程，启动时生效。2,048 个连接名额平均分配，余数依次分给前几个线程。默认每线程 1,024 个，设置为 4 可恢复原先每线程 512 个的布局。Kotlin/Native 执行生成路由、编解码、身份与权限检查、幂等事务、限流、监控、订阅和文件访问策略。PostgreSQL 和 Redis 仍使用已有的 Native 驱动。连接令牌只在所属线程上使用，唤醒可以跨线程。达到连接上限时关闭额外连接，容量上限不能当作已验收的服务并发量。

[Rust 解析器](../../kotandem-server/src/rustMain/engine/src/rpc.rs)仅尝试处理头部能一次读全、总长不超过 4096 字节的单条 HTTP/1.1 JSON RPC POST。它要求 Host、Authorization、Content-Length 和 application/json，允许额外携带 Idempotency-Key 或 Accept-Encoding 为 identity。首次读取和帧解析共用一次 Kotlin/Native 到 Rust 的调用。检查通过后，Kotlin 直接读取授权头和可选的幂等键，不再创建通用请求头集合。两条路径共用凭证、幂等键校验和 RPC 分派逻辑。重复头交给 Ktor 处理。分段正文在准入后由原事件线程按声明长度补读，传给业务前校验 UTF-8。提前拒绝时排空剩余正文，避免污染下一条请求。Rust 写入响应头，发送遇到背压时只复制剩余字节。头部不完整、带租户或追踪头、批量、流水线、压缩协商、未知路由、订阅和文件请求都将原始字节交给 Ktor，该连接后续也由 Ktor 处理。

仅当连接池可立即取出未过期、空闲且通过会话检查的异步连接时，独立主键查询才能借用当前 Rust 事件队列等待 PostgreSQL 可读。取消时先撤销登记，再由 IO 线程取消查询并排空结果。建连、事务和需要清理的会话继续走池工作线程。账号模式下，固定多连接池的数据库工作并行度上限为池容量加二。未配置 Redis 时，Rust 入口可在事件线程上等待独立的会话与资料主键查询，仍然逐次查验账号及会话。配置 Redis 或动态池时保留原请求调度方式。默认 GC 参数不变。

事件线程通常连续执行至多 64 个排队任务。有 PostgreSQL 连接等待可读时，执行 8 个任务后就会重新检查就绪事件。连接池工作线程在归还或淘汰连接后立即释放名额，无需等 HTTP 线程恢复。Rust 入口在账号模式下使用固定的 PostgreSQL 多连接池时，同一用户的改名请求在数据库工作线程上等待和归还写入许可。四连接池仍允许同一用户最多两笔改名同时执行，排队期间不占用数据库连接。

默认构建和发布包仍使用 CIO。可选可执行文件沿用同一份配置和迁移命令。使用支持锁文件的 Rust stable、Cargo、目标标准库和项目的 Kotlin/Native 工具链。在 ARM64 Mac 上执行以下命令。集成测试依赖临时 PostgreSQL、Redis、Python websockets 和原生调试测试产物，先执行项目的 smoke、postgres、sync 和 redis 检查。

```sh
./gradlew -PkoTarget=macosArm64 :backend:linkReleaseExecutableMacosArm64
./gradlew -PkoTarget=macosArm64 -PkoBackendRustEngine=true :backend:linkRustEngineReleaseExecutableMacosArm64
engine=samples/backend/build/bin/macosArm64/rustEngineReleaseExecutable/backend-rust.kexe
python3 tools/test_rust_engine.py macosArm64 "$engine" --full
python3 tools/benchmark.py macosArm64 --storage postgres --variant release --processes \
  --workers 8 --warmup 500 --requests 16000 --rounds 3 --compare-native "$engine"
python3 tools/test_subscription_soak.py macosArm64 --executable "$engine" --seconds 90 --batch 5 --pause 0.2 --ack-delay 0.05
```

`tools/benchmark.py` 的 `--compare-native` 和 `tools/test_soak.py` 的 `--executable` 可以搭配 `--rust-workers 1` 至 `--rust-workers 4` 显式指定 Rust 入口线程数。输出中的 `rust_workers` 是传入的覆盖值，未指定时为 null。客户端并发由 `--workers` 独立控制。

Linux ARM64 和 x64 分别使用 `linuxArm64`、`linuxX64`，任务后缀为 `LinuxArm64`、`LinuxX64`。Rust 目标分别为 `aarch64-unknown-linux-gnu` 和 `x86_64-unknown-linux-gnu`。在目标机配置应用后先执行 `"$engine" --check-config`，再使用独立端口小流量验证。仅将可信本地可执行文件传给测试工具。切回 CIO 时先停止 Rust 进程，再使用原配置启动常规 `backend.kexe`。监听端口、传输引擎和文件根目录变更需要重启。对外提供 HTTPS 时由受信任的入口终止 TLS。

两个入口均可通过 `kotandem.files.directory` 或 `KOTANDEM_FILE_DIRECTORY` 显式启用文件路由，默认关闭。配置值必须是专用绝对目录，不能是根目录或包含 `.`、`..` 路径段。预检只显示 `files` 布尔值。样例使用全局文件 ID，仅允许无租户上下文的管理员，普通账号和带租户的请求不能访问。文件和续传会话分别使用 `data/`、`sessions/` 子目录。目录只供单实例使用，缺少跨进程锁和静态加密，请限制文件系统权限。需要多租户时，先实现按租户分区的存储和授权，再放开此限制。

**Rust 与 Kotlin/Native 单接口对照**

仅在显式设置 `-PkoBackendRustProbe=true` 时，后端构建才通过 Cargo 和 cinterop 链接[回环引擎](../../samples/backend/src/rustProbe/engine/src/lib.rs)。需要支持 Cargo.lock 的 Rust stable 及对应目标的标准库。下面命令在 ARM64 Mac 上运行。Linux ARM64 使用 `linuxArm64`、`LinuxArm64` 和 Rust 目标 `aarch64-unknown-linux-gnu`。先按上面的步骤构建同机的普通 release 和各组参考服务。

```sh
./gradlew -PkoTarget=macosArm64 -PkoBackendRustProbe=true :backend:linkRustProbeReleaseExecutableMacosArm64
probe=samples/backend/build/bin/macosArm64/rustProbeReleaseExecutable/backend-rust-read.kexe
python3 tools/test_rust_probe.py "$probe"
for storage in memory postgres; do
  /tmp/kotandem-bench/bin/python3 tools/benchmark.py macosArm64 --variant release \
    --storage "$storage" --workers 8 --processes --warmup 500 --requests 16000 --rounds 3 \
    --rust-probe "$probe" --rust-stages --pgx --java --ktor --fastapi > "read-$storage.jsonl"
done
```

`--rust-probe` 只接受可信本地可执行文件。临时令牌、隔离库连接和模式由父进程通过标准输入提供。只测回环 HTTP/1.1 的固定身份 `POST /rpc/v1.user.get`，客户端上限 32。四个工作线程按连接轮转，每个线程持有至多一条普通查询连接。只读探针没有接管生产入口、账号、幂等写入、拦截器或订阅。不要对外部署。

- `rust-router` 使用生成绑定、RpcRouter 和 Kotlin 序列化，PostgreSQL 在 IO 调度器上运行。
- `rust-codec` 使用 Serde 派生的单接口编解码、生成的请求校验器和同一个 UserService。此组只在数据库场景单列。
- `rust-io` 在编解码组基础上，将 libpq 读就绪等待交给当前 Tokio 循环。连接建立仍同步，写就绪和其他调用保留原有处理。
- `rust-rpc` 保留生成路由、Kotlin 序列化和正式仓储，只将读就绪等待交给当前 Tokio 循环。

默认只追加 `rust-rpc`，使用 `--rust-stages` 追加其余阶段。内存场景没有数据库调度差异，只比较 `rust-rpc` 和 `rust-io` 的编解码路径。每条探针记录均标为 `variant=probe` 和 `rust_probe=true`。包含诊断数据的报告不能直接用于正式验收。各平台实测见[第三十轮](../engineering/archive/performance-history.md#第三十轮-rust-回环查询与语言对照)。

[回归检查](../../tools/check_benchmark.py)要求同一目标、负载、预热和客户端模式下至少四轮完整的 release 样本。默认比较 `baseline` 与 `native`，可用 `--baseline` 指定旧版文件名去掉扩展名后的名称。没有旧版时去掉 `--compare-native`，只执行压测。Linux x64 每周和手动 CI 会对比当前代码与 Git 第一父提交，保存原始 JSONL。初始阈值用于发现明显相对退化，绝对验收目标另行统计。

| 指标中位数 | 触发回归的条件 |
| --- | --- |
| 吞吐 | 降低超过 25% |
| P99 | 同时增加超过 35% 和 0.5 ms |
| 负载结束后 RSS | 同时增加超过 25% 和 8 MiB |
| 就绪耗时 | 只记录，文件缓存会影响结果 |

结果受本机并发负载、构建变体和客户端开销影响。建议在同一环境多轮比较，不能据此推算跨机性能或账号模式下的会话校验开销。

## 账号登录与会话

`KOTANDEM_AUTH=accounts` 使用已迁移的持久化数据库和 OpenSSL 3。服务端禁止同时设置演示令牌。开发和测试环境未指定模式时使用 `demo`，生产配置只允许 `accounts`。演示模式只允许使用回环地址。使用 `./build.sh postgres` 可在一次性测试库内完成账号验收，无需手动准备账号或数据库。

### 本地运行

在第一个终端切换到项目根目录，准备独立的本地演示库。下面使用上文的 `kotandem_demo`。首次手工建库时按顺序执行以下脚本，包括离线改名依赖的幂等表和租户列。如果账号模式的服务已经运行，先停止该实例。Linux x64 将两个终端的目标替换为 `linuxX64`。

```sh
unset KOTANDEM_TOKEN
export KOTANDEM_AUTH=accounts
export KOTANDEM_POSTGRES='dbname=kotandem_demo'
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/001_users.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/002_auth.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/003_user_updates.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/004_user_notifications.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/005_user_update_partitions.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/006_idempotency.sql
psql -X -v ON_ERROR_STOP=1 -d "$KOTANDEM_POSTGRES" -f samples/backend/sql/009_idempotency_tenant.sql
./build.sh all macosArm64
./samples/backend/build/bin/macosArm64/debugExecutable/backend.kexe 8080
```

在第二个终端从项目根目录注册并查询。两次提示时输入相同的密码。登录名为 3 至 32 位小写英文字母、数字或下划线，以字母开头，独立于可修改的显示名。密码至少 15 个 Unicode 码点，上限为 256 个 UTF-16 代码单元。

```sh
unset KOTANDEM_TOKEN KOTANDEM_POSTGRES
export KOTANDEM_LOGIN=alice
client=./samples/user-client/build/bin/macosArm64/debugExecutable/user-client.kexe
python3 -c 'import getpass; print(getpass.getpass())' | "$client" --register 8080
python3 -c 'import getpass; print(getpass.getpass())' | "$client" 8080
```

CLI 从管道读取一行密码，普通调用登录后读取或修改自己的资料，结束时注销。注册返回 `accepted`，重名时保留原密码。初始显示名为 `Member`。创建的角色固定为 `user`，管理员只能由受信任的数据库管理者授予。注册和改名请求均不能提交角色。

### macOS 钥匙串与离线登录

macOS ARM64 客户端可显式选择 `--keychain`。沿用上文的账号和本地服务，在同一终端逐条执行。所有命令使用同一服务地址、登录名和资料文件绝对路径。

```sh
unset KOTANDEM_TOKEN
export KOTANDEM_LOGIN=alice
client=./samples/user-client/build/bin/macosArm64/debugExecutable/user-client.kexe
state="$(mktemp -d)/profiles.json"
python3 -c 'import getpass; print(getpass.getpass())' | "$client" --keychain "$state" 8080 login
"$client" --keychain "$state" 8080 get
# 有效期内可断网执行
"$client" --keychain "$state" 8080 cached
"$client" --keychain "$state" 8080 queue "Han"
"$client" --keychain "$state" 8080 status
# 恢复服务后提交并注销
"$client" --keychain "$state" 8080 flush
"$client" --keychain "$state" 8080 logout
```

- 只有 `login` 读取密码。钥匙串保存用户 ID、访问令牌、登录时间和作用域，密码和刷新令牌不落盘。默认使用当前用户的默认钥匙串，也可将 `KOTANDEM_CLIENT_KEYCHAIN` 设为已有独立钥匙串的绝对路径。Linux 桌面同一开关使用用户会话的 Secret Service，需安装 `libsecret-1.so.0`，不使用钥匙串路径。
- 每次启动命令时按本机时间检查身份。从发起登录起满 14 分钟或时钟早于登录时间时清除凭证，需重新联网登录。有效期内重复登录返回 `conflict`。断网时无法感知远端撤销，联网调用收到 `unauthenticated` 后清除凭证。客户端不自动刷新。
- `logout` 联网注销会话并清除本地凭证。断网可用 `forget` 仅清除本地凭证，服务端会话仍可能有效。两者都会保留明文资料文件和待提交写入。请使用私有目录并串行访问。重新登录同一账号后可继续提交，`watch` 和 `discard` 的用法见[离线资料与写队列](#离线资料与写队列)。
- 在 macOS ARM64 上执行 `./build.sh smoke && python3 tools/test_keychain.py`，用临时钥匙串和独立 PostgreSQL 验证跨进程登录、离线改名、恢复提交和注销。

### 共享接口与权限

[AccountApi](../../samples/user-contract/src/commonMain/kotlin/io/kotandem/feature/user/contract/api/AccountApi.kt) 和 [SessionApi](../../samples/user-contract/src/commonMain/kotlin/io/kotandem/feature/user/contract/api/SessionApi.kt) 自动生成双端代码。新增公开方法时必须明确修改构建脚本中的匿名路由清单，名单与接口不匹配将导致生成失败。以下均为 `POST /rpc/<路由>`。

| 路由 | 访问要求 | 请求字段与行为 |
|---|---|---|
| `v1.auth.register` | 匿名 | `credentials.login`、`credentials.password`，受理后返回 true |
| `v1.auth.login` | 匿名 | 同上，成功返回 `userId`、`accessToken` 和 `refreshToken` |
| `v1.auth.refresh` | 一次性刷新凭证 | `grant.refreshToken`，同时换发两个令牌 |
| `v1.auth.logout` | Bearer | 空对象，注销本次登录 |
| `v1.auth.revoke` | Bearer 且为 admin | `userId`，撤销该用户的全部会话并返回数量 |

- 访问令牌有效期最多 15 分钟，会话自登录起最多 168 小时。刷新不会延长会话总时长。重用已消费的刷新令牌会撤销该会话，包括刚换发的令牌。
- 常规[账号 CLI](../../samples/user-client/src/cliMain/kotlin/io/kotandem/app/client/bootstrap/Main.kt) 使用 [ClientSession](../../kotandem-client/src/commonMain/kotlin/io/kotandem/client/session/ClientSession.kt) 在内存中管理一次登录。每次调用或建立订阅时检查令牌年龄，默认满 14 分钟按需刷新。并发调用共用轮换结果。刷新使用独立的匿名客户端。刷新失败、响应丢失、轮换中途取消或用户标识改变时清空凭证，需重新登录。
- 仅将可安全重复的读方法加入 `retryableReads`。示例只允许 `v1.user.get` 在明确收到 HTTP 401 和 `unauthenticated` 后换令牌重试一次。改名、注销和其他写入不自动重放。服务端注销后调用 `session.clear()` 清空内存凭证。
- [认证模块](../../kotandem-auth) 使用 OpenSSL 3 的 scrypt，参数为 N=32768、r=8、p=3，每个密码使用独立的 16 字节盐。两种令牌分别随机生成 32 字节，[数据库](../../samples/backend/sql/002_auth.sql)仅存 SHA-256 摘要。参数选择参见 [OWASP 密码存储指南](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html#scrypt)。
- 注册与登录共用 60 秒固定窗口，每个登录名最多 8 次，全局最多 60 次。默认按进程计数，重启清零。启用 Redis 后同一命名空间共享额度。每个进程仍同时最多处理 2 个密码请求。超限返回 429。过期会话在同一账号再次登录时清理，长期闲置账号仍需定期清理。
- 当前用于本机开发。跨主机限流、远程 TLS 接入、多因素认证、找回密码及生产审计尚未实现。调用方自行保管令牌，不要将请求体、凭证或完整响应写入日志。

## 只维护一份 RPC 接口

在 [UserApi.kt](../../samples/user-contract/src/commonMain/kotlin/io/kotandem/feature/user/contract/api/UserApi.kt) 中为每个挂起方法声明稳定路由。以下是更新方法的完整声明。

```kotlin
@RpcMethod("v1.user.update")
suspend fun updateUser(id: String, request: UpdateUserRequest): UserDto
```

[构建脚本](../../build.gradle.kts)通过 [Gradle 插件](../../kotandem-gradle-plugin) 的 `kotandem.rpc` 注册接口全名、契约模块、消费模块和输出包。编译时按各源集依赖执行 `generateRpc.<接口全名>`。短命令 `generateUserApi` 会生成所有同名接口。若同一消费模块包含不同包下的同名接口，需分别指定不同的 `proxyPackage` 和 `bindingPackage`。服务端入口只需提供按请求创建服务的工厂。

```kotlin
bindUserApi { actor -> UserService(actor.subject, users) }
bindUserUpdates { actor, input, after -> UserService(actor.subject, users).nextUser(input.id, after) }
```

可以单独检查生成结果。

```sh
./gradlew -PkoTarget=jvm generateUserApi generateUserUpdates
find build/generated/kotandem -name '*.kt'
```

生成根目录为 `build/generated/kotandem/io.kotandem.feature.user.contract.api.UserApi/`。三个子目录分别接入对应模块的 `commonMain`。修改接口或[生成模板](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Main.kt)后重新构建，禁止手改输出。

| 目录 | 消费模块 | 生成内容 |
|---|---|---|
| `contract/` | `user-contract` | `GetUser`、`UpdateUser` 和共用的 `Procedure` 定义 |
| `client/` | `user-client` | 实现 `UserApi` 的 `RemoteUserApi` |
| `server/` | `backend` | 注册相同路由的 `Bindings.bindUserApi` |

**新增方法**时，在接口与服务实现里增加对应方法，声明可序列化的输入和返回类型，再补齐权限、请求校验与[协议回归测试](../../samples/backend/src/commonTest/kotlin/io/kotandem/app/backend/routing/UserApiBindingsTest.kt)。参数名会写入 JSON，已发布字段不能直接改名。方法重命名时保留路由字面量。

当前生成器读取单文件、无继承的顶层接口。方法需要 `@RpcMethod`、显式返回类型和无默认值的具名参数。单次调用使用 `suspend`。订阅使用独立的受保护接口，显式导入 `kotlinx.coroutines.flow.Flow`，声明普通函数返回 `Flow<T>`。业务类型使用显式导入，支持可空类型和常用集合。暂不支持重载、默认实现、泛型方法、别名导入、流式入参和嵌套流。同一契约包内的方法应避免生成同名请求类型。完整符号解析和序列化能力仍需编译及运行测试验证。

### 契约兼容性检查

`io.kotandem` 插件可对登记的 RPC 接口生成源码级清单并检查兼容性。检查直接解析契约模块的 `src/commonMain/kotlin`，由外置的 `kotandemGenerator` 类路径执行 codegen，不编译或加载业务类，也不进入 Native 和 JS 产物。在根工程 `build.gradle.kts` 的 `kotandem {}` 中接入：

```kotlin
kotandem {
    compatibility(project(":contract"), baseline = "contract.json")
}
```

[user-contract](../../samples/user-contract/build.gradle.kts) 已在样例中接入。`baseline` 相对契约模块目录解析，默认 `contract.json`。插件在根工程注册 `generate<ContractSuffix>Manifest` 与 `check<ContractSuffix>Compatibility`，例如样例的 `generateUserContractManifest` 与 `checkUserContractCompatibility`，新工程的 `:contract` 对应 `generateContractManifest` 与 `checkContractCompatibility`。检查任务依赖生成任务，并自动挂到契约模块的 `jvmTest`；没有 `jvmTest` 的 Native-only 工程需显式调用检查任务。生成结果在契约模块的 `build/reports/contract-manifest.json`，构建不会写基线。

底层 codegen 入口为 `--contract-manifest <contract-sources> <output> <api>...` 与 `--contract-check <baseline> <candidate>`；Gradle 任务固定输入输出并用外置 `kotandemGenerator` 类路径通过 `JavaExec` 调用它。

```sh
./gradlew -PkoTarget=jvm generateUserContractManifest
diff -u samples/user-contract/contract.json samples/user-contract/build/reports/contract-manifest.json
./gradlew -PkoTarget=jvm checkUserContractCompatibility
```

清单格式版本 1（`format: "kotandem-contract-manifest"`、`version: 1`）按接口、路由、字段和约束排序。每个路由保存稳定路由、传输模式（`streaming`）、访问方式（`anonymous`）、`readOnly`、`idempotent`、排序后的 `roles` 与 `permissions`、有序参数（名字、外部名、绑定、类型、校验约束）、返回类型，以及 HTTP 方法、路径、参数绑定和响应编解码器（仅非 RPC 项写入，旧清单不变）；`types` 保存可达 DTO 的主构造器字段（类型、集合参数、可空、是否有默认值、校验约束）和枚举项；无法静态展开的声明或外部类型以 `kind: "signature"` 的签名文本记录。

比较以路由为键。删除路由，参数的增删、改名、类型或顺序变化，返回类型变化，`streaming`、`anonymous`、`readOnly`、`idempotent`、角色、权限、参数绑定、外部名或校验约束变化都报不兼容。删除、改名、改类型或改变可选/默认标记（包括必填化）的任何字段都不兼容。任何输入可达类型（出现在基线或候选清单任一方的参数可达类型中）新增字段都会被拒绝，即使字段带默认值，因为严格请求解析会拒绝未知字段；只有不在输入类型中、仅从响应可达的类型才允许新增带默认值的字段。新增路由允许。空文件、旧版逐路径描述符格式、缺少 `format` 或未知版本会在检查时给出明确诊断；生成任务和检查任务都不会覆盖基线。默认值只记录有无，默认表达式内容和自定义序列化器细节不做比较。

样例还保留一份基于编译后 `kotlinx.serialization` 描述符的旧检查作为额外保护，覆盖全局 `ErrorBody`、`Subscribe`、`Delivery`、`Ack` 帧：任务 `generateRuntimeContractManifest` 与 `checkRuntimeContractCompatibility`，基线 `contract-runtime.json`，同样挂在 `jvmTest`。它沿用旧规则：只允许响应或错误路径新增可选字段，严格请求路径新增任何字段都不允许。两份基线用途不同：`contract.json` 是源码级插件清单，`contract-runtime.json` 是描述符清单。破坏性调整应保留旧路由并引入新版本；兼容能力经评审和新旧样本回放后，再将候选清单纳入基线。

当前源码解析覆盖显式导入的顶层 DTO、主构造器属性、可空、常用集合、默认值标记和校验注解；不展开继承、泛型、类型别名、自定义序列化器、`@SerialName`/`@Transient` 等改写字段的声明，这些类型以签名文本保守记录。默认值内容和运行时解码行为仍需回放验证。

## HTTP 路由分组与响应格式

共享契约保留原有 `@RpcMethod`，并增加 HTTP 路由声明。`@Group("/user")` 写接口级路径前缀，`@Get`、`@Post`、`@Put`、`@Patch`、`@Delete` 写方法路径；省略方法路径时挂在 Group 根上，没有 `@Group` 时直接使用声明路径。

```kotlin
@Group("/user")
interface UserHttpApi {
    @Get("/{id}")
    suspend fun getUser(@Path id: String, @Query("fields") fields: String?): UserDto

    @Put("/{id}")
    suspend fun updateUser(@Path id: String, @Body request: UpdateUserRequest): UserDto
}
```

`@Path`、`@Query`、`@Body` 分别绑定路径、查询串和 JSON 正文，每个参数必须且只能有一个绑定；`{name}` 占位符必须与 `@Path` 参数一一对应。查询参数声明为集合时，同名查询值按顺序组成数组。客户端仍调用 `rpc.call(procedure, request)`，生成的请求类仍是业务参数的对象，传输层按 `Procedure.route` 拼装 URL 或走旧 `/rpc/{name}`。一个接口内不能混用 HTTP 与 `@RpcMethod`。RPC 现在还允许 `@RpcGroup("user")` 配 `@RpcMethod("get")`（`/rpc/user.get`）和单段 `@RpcMethod("ping")`（`/rpc/ping`）。

HTTP 路由的内部稳定标识由接口名和方法名自动生成（例如 `UserHttpApi.getUser` → `user_http_api.get_user`），不随 `@Group` 或 URL 路径变化；幂等、监控、重试和权限仍使用该标识。服务端用 `group` 嵌套挂载路径前缀，客户端用 `ClientConfig.routePrefix` 配置相同前缀：

```kotlin
kotandem(...) {
    group("/api") {
        group("/v1") { bindUserHttpApi { actor -> UserHttpService(actor, users) } }
    }
}

KoTandemClient.create(endpoint) {
    routePrefix("/api/v1")
    token { accessToken }
}
```

前缀只作用于 HTTP 路由，`@RpcMethod` 仍使用 `/rpc/{稳定过程名}`。两条 HTTP 路由使用相同方法和路径会在启动前被拒绝。服务入口按 `RpcRouter.httpRoutes` 向 Ktor 注册端点；客户端和服务端前缀需要由应用保持一致。

响应默认仍为原始 DTO/ErrorBody。`@StandardResponse`、`@RawResponse` 或 `@ResponseFormat(Codec::class)` 可声明接口级或方法级格式（方法覆盖接口），应用默认在服务端 `kotandem(..., defaultResponseCodec = …)`／`KoTandemApplication.responses { default(…) }` 和客户端 `ClientConfig.responseCodec(…)` 指定。内置 `StandardResponseCodec` 把成功包成 `{"code":0,"message":"success","data":…,"requestId":…,"timestamp":…}`，失败保留真实 HTTP 状态并使用 `StandardResponseCodes` 的数值码与可选 `fields`。`ResponseCodec` 的四个方法负责双向编解码，自定义对象必须被显式导入并以单例提供。

幂等存储保存业务原始 JSON，重放时按本次请求重新生成 `requestId` 和时间；拦截器仍看到原始响应体。响应格式只作用于单次调用，WebSocket 订阅帧保持原协议。`Bindings.group` 内还支持 `authenticate()`、`requireRole`、`requirePermission`、`middleware`、进程内固定窗口 `rateLimit` 和运行时 `responseFormat`；多层的角色与权限要求同时成立，认证组拒绝匿名方法，块退出后恢复外层配置。完整规则、边界和示例见[路由分组与响应格式](../engineering/routing-and-responses.md)。

[数据库方言与适配器](../engineering/database-adapters.md)提供 `sqlite(path, …)` 和 `mysql(host, database, username, …)` 原生连接池。共享仓储、查询构建器和连接池事务会话按当前 `SqlDialect` 生成引用、占位符、时间表达式和冲突子句：PostgreSQL 保留 `$n`/`RETURNING`，SQLite 使用 `?`/`RETURNING`/`ON CONFLICT`，MySQL 使用 `?`/反引号/原生 `ON DUPLICATE KEY UPDATE`；MySQL 无 RETURNING 时通过受影响行数和同事务回读得到写入结果。`kotandem-test` 的 `RepositoryCompatibilitySuite` 以同一套临时表断言覆盖 CRUD、批量、upsert、分页、乐观锁、逻辑删除、回滚和保存点，已在 SQLite、PostgreSQL 17、MariaDB 13.1.2 与 Oracle MySQL 8.4.13 临时实例通过。`MysqlMigrationAdapter` 提供命名锁迁移、`information_schema` 目录校验和快照，MySQL DDL 隐式提交的边界见文档。统一的 `MigrationAdapter` 入口已由 PostgreSQL、MySQL 与 SQLite 实现。

仓储生成器支持接口或方法级 `@DataSource("name")`，生成的仓储改为注入 `DataSourceRegistry`，读取走副本路由、写入走主库。核心 `ChangeFeed` 抽象统一 `PollingChangeFeed` 和 `PostgresChangeFeed` 的通知/轮询唤醒，`ChangeSignal.listen(feed)` 连接订阅补读与分区通知。

## 编译期模块装配

`io.kotandem` 插件通过 `kotandemGenerator` 配置运行[代码生成器](../../kotandem-codegen)，不把 Kotlin 编译器带入运行时。每个目标模块可登记一份静态装配。下面节选自[根工程](../../build.gradle.kts)的账号模式。

```kotlin
kotandem {
    assembly(project(":backend"), "io.kotandem.app.backend.bootstrap", sourceSet = "nativeMain") {
        input("database", "io.kotandem.data.transaction.Database")
        input("limits", "io.kotandem.cache.policy.WindowCounter", id = "credential-limits")
        input("sessionLookup", "kotlin.Boolean", id = "session-lookup")
        bind(
            "authentication", "io.kotandem.auth.authentication.AuthService",
            "io.kotandem.app.backend.bootstrap.createAuthentication", "database", "limits", "sessionLookup",
        )
    }
}
```

- `input` 生成类型化键。数据库、限流器和独立会话查询开关由[应用入口](../../samples/backend/src/nativeMain/kotlin/io/kotandem/app/backend/bootstrap/BackendModules.kt)根据运行配置提供。构建过程不读取连接参数或访问业务数据库。
- `bind` 接收类型、工厂或构造器全名、按参数顺序排列的依赖名。`close` 可指定接收实例的释放函数。`replace = true` 只允许替换同名、同类型、同 ID 的已声明工厂。类型和函数使用简单限定名，参数签名由 Kotlin 编译器检查。
- [装配生成器](../../kotandem-codegen/src/jvmMain/kotlin/io/kotandem/codegen/generator/Assembly.kt)拒绝重复名称或 ID、缺失依赖和循环依赖，按依赖顺序生成 `ModuleKey` 与 `Modules.installGeneratedModules()`。入口只在账号模式注册该组工厂。运行时仍检查外部输入并按启动逆序释放资源。
- 运行 `./gradlew -PkoTarget=macosArm64 generateBackendAssembly` 可单独生成 `samples/backend/build/generated/kotandem/assembly/` 下的源码。脚手架工程对应任务是 `generateServerAssembly`。生成源码由任务维护，不要手动编辑。

## 一次调用经过哪些代码

1. [UserApi](../../samples/user-contract/src/commonMain/kotlin/io/kotandem/feature/user/contract/api/UserApi.kt) 定义挂起函数，`Procedure<I, O>` 把稳定的方法名与输入、输出类型绑定。
2. 自动生成的 `RemoteUserApi` 调用 `RpcClient`。HTTP 实现复用连接、按次取得凭证、设置超时并拒绝重定向。
3. [后端入口](../../samples/backend/src/nativeMain/kotlin/io/kotandem/app/backend/bootstrap/Main.kt) 创建仓储并调用生成的 `bindUserApi`。框架验证凭证及请求体，解析成功后才调用处理器。
4. [UserService](../../samples/user-service/src/commonMain/kotlin/io/kotandem/feature/user/service/usecase/UserService.kt) 复验资源归属与用户名。客户端允许响应增加字段，服务端拒绝请求中的未知字段，包括嵌套字段。

下列调用片段使用已有的 `UserApi`，同样的业务调用可以替换成测试实现。

```kotlin
val user = api.getUser("10001")
val updated = api.updateUser(user.id, UpdateUserRequest(username = "林音"))
```

| 接口 | 身份要求 | 行为 |
|---|---|---|
| `GET /health` | 无 | 固定返回 200 和 `{"status":"ok"}`，不调用健康注册表 |
| `GET /ready`、`GET /health/ready` | 无 | 已接受流量且 readiness 为 `UP` 时返回 200 `ready`；`DEGRADED` 返回 200 `degraded`；`UNKNOWN`／`DOWN` 或尚未接受流量返回 503 `unavailable` |
| `GET /health/live` | 无 | 只评估 `LIVENESS`；`DOWN` 或未接受流量返回 503，`DEGRADED`／`UNKNOWN` 仍为 200 |
| `GET /health/startup` | 无 | 评估 `STARTUP`；`UP` 为 200 `started`，`DEGRADED` 为 200，`UNKNOWN`／`DOWN` 或未接受流量为 503 |
| `GET /health/details` | Bearer；`healthDetailsAllowed` 默认允许任意有效身份 | 返回全部检查的名称、状态、`required`、`probes`、公开说明和依赖摘要；授权通过后聚合为 `DOWN` 也返回 200 |
| `GET`、`HEAD /metrics` | Bearer；`metricsAllowed` 默认只允许 `admin` 角色 | 只有入口传入 `prometheus` 时注册；GET 返回 Prometheus 文本，HEAD 返回空正文，其他方法 405 |
| `GET`／`HEAD /files/{id}`、`GET /files/{id}/info`、`PUT /files/{id}`、`DELETE /files/{id}`、`/files/{id}/upload` 系列 | Bearer 且通过 `fileAccess` | 只有传入 `files` 时注册；详情见[文件传输](../engineering/framework-capabilities.md) |
| `POST /rpc/batch` | 按项要求；匿名项可省略 | JSON 数组批量调用，每项保留自己的状态、正文或错误，单项失败不终止其他项 |
| `GET /events/{procedure}` | Bearer | 仅为 `Flow` 订阅注册的 Server-Sent Events 出口；`input` 查询参数、`after`／`Last-Event-ID` 游标 |
| `POST /rpc/v1.user.get` | Bearer | `{"id":"10001"}` |
| `POST /rpc/v1.user.update` | Bearer | `{"id":"10001","request":{"username":"林音"}}` |

默认请求体必须是 UTF-8 JSON，上限默认 64 KiB（CBOR 与 gzip 见下一节）。错误只返回稳定的 `code`，例如 `{"code":"forbidden"}`。协议和业务错误映射为 `RpcFailure`，调用取消、网络故障单独传播。服务端不记录凭证和请求体。健康响应都带 `Cache-Control: no-store`；`/health/details` 和 `/metrics` 需要 Bearer，不能当作匿名探针。样例后端在配置 PostgreSQL 时注册名为 `postgres` 的 `READINESS` + `STARTUP` 检查（事务内执行 `SELECT 1`），所以 `/ready`、`/health/ready` 和 `/health/startup` 会访问数据库；`/health/live` 不执行这些依赖，样例也没有 Redis 探针。内存模式没有注册检查，保持 `ready`。

## HTTP 协议扩展：CBOR、gzip、批量与 SSE

默认仍是 JSON。单次 RPC、HTTP 路由和批量端点按 `Content-Type`／`Accept` 协商 `application/cbor`（只有 CBOR 的 q 值严格高于 JSON 才选择 CBOR，平手或缺失保持 JSON）。服务端通过 `kotandem(compression = HttpCompression(...))` 配置 gzip：只有状态 200、正文落在阈值窗口、客户端接受且平台有 gzip 时压缩；错误、健康、指标、SSE 和文件流响应不压缩。客户端默认接收 gzip，请求体压缩需要显式设置阈值。gzip 只在 JVM 平台实现，Native／JS 没有压缩，CBOR 是纯 Kotlin。服务端同时限制压缩后请求字节与解压后大小（受 `maxRequestBytes` 约束），未知 `Content-Encoding` 返回 415 或 `ClientFailure(UNSUPPORTED_ENCODING)`。

```kotlin
import io.kotandem.rpc.protocol.HttpContentFormat

val client = KoTandemClient.create(endpoint) {
    compression { requestGzipThreshold = 1024 }
    contentFormat(HttpContentFormat.CBOR) // 需要服务端支持；默认 JSON
    batch(maxItems = 16)                  // 默认 32；服务端另有 ServerLimits.maxBatchItems
}
val results = client.callBatch(method, listOf(input1, input2))
val updates = client.observeEvents(eventsMethod, request)
```

- `POST /rpc/batch` 接收 `RpcBatchItem` 数组，返回 `RpcBatchResponse.results`。批次共享期限、租户、traceId 和按需认证一次后缓存的凭证；每一项仍独立经过路由、方法授权、限流、幂等和拦截器，单项失败只写入该项结果并保留原位置。`ServerLimits.maxBatchItems` 默认 32；客户端超过 `batch(maxItems)` 抛 `ClientFailure(BATCH_TOO_LARGE)`，服务端数组超限返回 413。`callBatch(items)` 返回原始结果，`callBatch(method, requests, idempotencyKeys)` 返回 `List<BatchCallResult<O>>`；批量不会自动生成幂等键，`@Idempotent` 项必须显式提供键，否则该项得到 `invalid_request`。批量请求不自动重试。
- `GET /events/{procedure}` 使用与 WebSocket 订阅相同的准入和授权：Bearer、唯一的 `input` JSON 查询参数，以及可选的非负 `after`／`Last-Event-ID`（同时出现时取 `Last-Event-ID`，非数字或负数返回 400）。建立流之前的认证或参数错误仍是普通 HTTP 错误；之后的首帧为 `retry: 1000`，交付写 `event: delivery` 且 `id` 为 revision，空闲约 3 秒写 `event: heartbeat`，流中错误写 `event: error` 后结束。客户端 `observeEvents` 默认 `readTimeout=15s`、`maxReconnects=3`、`initialReconnectDelay=1s`，以 `Last-Event-ID` 续传并遵循服务端 `retry`。SSE 不具备 WebSocket 多路复用和显式 ACK；每次交付前服务端仍重新认证、复核方法权限并重读。

## 写接口幂等

`POST /rpc/v1.user.update` 在共享契约上声明 `@Idempotent`，必须携带 `Idempotency-Key` 请求头。键只接受 1 至 128 个可见 ASCII 字符，不能包含空格。客户端未显式指定时，会为每次逻辑调用自动生成随机键并在该次调用的全部重试中复用。服务端按**已认证主体、过程和键**隔离记录，成功结果保留 24 小时。重放不会再次执行处理器，也不会再次写数据库。服务端在读取已保存响应前会用本次请求重新认证的主体执行方法授权，角色或权限被撤销后不会返回旧成功响应。

```http
POST /rpc/v1.user.update HTTP/1.1
Authorization: Bearer <token>
Content-Type: application/json
Idempotency-Key: update-2026-12-22-001

{"id":"10001","request":{"username":"林音"}}
```

- 首次调用成功后，相同键和相同请求体返回同一响应体及状态码，并附带 `Idempotent-Replayed: true`。相同键但请求体不同返回 `409` 和 `{"code":"conflict"}`。请求体按原始 JSON 文本比较，键不跨过程和身份共享。
- PostgreSQL 模式下，幂等记录与业务写入在同一个事务中提交或回滚，并用事务级咨询锁串行化并发的同键调用。业务失败或取消不会留下记录，可以用同一键重试。该保证要求业务写入加入同一事务；外部网络副作用不在保证范围内。
- PostgreSQL 示例在开启事务时指定 `READ COMMITTED`，要求 [009](../../samples/backend/sql/009_idempotency_tenant.sql) 的租户列和联合主键。旧库先[清理和加锁](../../samples/backend/src/commonMain/sql/idempotency/purgeAndLockIdempotency.sql)，再查询幂等记录。可用时通过 [014](../../samples/backend/sql/014_idempotency_lookup.sql) 一次往返完成这两步。函数在加锁后用独立语句取得新快照，可读到等待期间提交的响应。两条路径使用相同的锁键。
- 在借用写事务连接前，普通和带版本的改名共享同一用户的并发额度。固定池容量为 2 时允许 1 笔，3 或 4 时允许 2 笔，5 及以上允许 3 笔。固定单连接由池串行执行，可重载池上限仍为 3。额度只在本进程内生效，跨进程依赖数据库锁。
- 失败和取消不入库，成功响应才保存。幂等调用会顺手清理最多 32 条过期记录。记录包含请求与响应文本，部署时按普通业务数据处理访问和备份权限，不进入运行日志。
- 只有共享接口标注 `@Idempotent` 的过程接受并必须提供该请求头。当前样例的 `v1.user.update` 已标注，其他过程携带该头会得到 `invalid_request`。演示内存模式由单进程互斥锁实现；只有 PostgreSQL 实现支持多实例。手工管理 PostgreSQL 旧库时，需按顺序应用 [006_idempotency.sql](../../samples/backend/sql/006_idempotency.sql) 和后续迁移，至少包含 009。
- 使用 `ClientSession` 时，带幂等键的 `@Idempotent` 调用在明确收到 401／`unauthenticated` 后会最多刷新一次会话，并用同一自动键或显式键及同一请求体重放；服务端仍按刷新后的身份复核方法权限。`@ReadOnly` 与显式 `session(retryableReads = …)` 的刷新规则不变。

服务端实现见 [PostgresIdempotency](../../samples/backend/src/commonMain/kotlin/io/kotandem/app/backend/repository/PostgresIdempotency.kt) 与 [MemoryIdempotency](../../samples/backend/src/commonMain/kotlin/io/kotandem/app/backend/repository/MemoryIdempotency.kt)。独立的 HTTP 调用方可以直接设置请求头重试。Kotlin 调用方可用 `client.call(updateUserMethod, request, idempotencyKey)` 显式传键，或用 [IdempotentRpcClient](../../kotandem-client/src/commonMain/kotlin/io/kotandem/client/transport/IdempotentRpcClient.kt) 包装客户端；普通 `call` 会对 `@Idempotent` 方法自动生成键。每个逻辑写入持有独立键，并在全部重试中复用同一请求；跨调用不会自动复用键。`@ReadOnly` 方法自动具备网络重试资格，`@Idempotent` 方法在带键后同样可按文档配置的上限重试；`ClientConfig.retry` 的两个方法名单可以留空，只调整 `maxAttempts` 与 `initialDelay` 也会作用于共享契约已经允许的方法，未显式配置时使用安全默认值。

## 客户端引擎与连接复用

[KoTandemClient](../../kotandem-client/src/commonMain/kotlin/io/kotandem/client/transport/KoTandemClient.kt) 在各平台共用 RPC 和 WebSocket 订阅逻辑。使用 `KoTandemClient(endpoint) { accessToken }` 时，JVM 默认使用 OkHttp 5，iOS 和 macOS 使用 Darwin，Linux 使用 CIO，浏览器使用 JS。服务端仍使用 CIO。

Android 应用通过 JVM 构件接入，仓库没有单独的 Android 构建目标。当前依赖解析到 `okhttp-android:5.5.1`，其 AAR 要求 `compileSdk` 至少为 37。接入时建议与本仓库对齐 Kotlin Gradle 插件版本（2.4.10）。使用 AGP 9.2.1 验证时，默认的 Kotlin 2.2 编译器无法读取本项目的 Kotlin 2.4 元数据。

应用已有 Ktor `HttpClient` 时，可以把它传给多个客户端以复用引擎和连接池。下面的 `shared` 由应用创建和关闭。

```kotlin
KoTandemClient(endpoint, httpClient = shared, timeoutMillis = 10_000) { accessToken }.use { client ->
    val api = RemoteUserApi(client)
    val user = api.getUser("10001")
    api.updateUser(user.id, UpdateUserRequest(username = "林音"))
}
```

KoTandem 使用独立的 Ktor 客户端配置，关闭自动重定向，并将非成功响应解析为 RPC 错误。退出 `use` 后原客户端仍可使用。长期订阅应先停止收集，再关闭 KoTandem 客户端，最后由应用关闭原客户端。

注入时只使用可信配置。引擎和继承的插件仍能处理请求，请避免重复添加认证头、记录凭证、自动重放写请求或在引擎内部跟随重定向。订阅要求引擎支持 WebSocket。

### 配置超时、响应上限和凭证

通过 `KoTandemClient.create` 可以在 [ClientConfig](../../kotandem-client/src/commonMain/kotlin/io/kotandem/client/transport/ClientConfig.kt) 中分别设置各阶段的超时。省略 `httpClient` 即可使用平台默认引擎。

```kotlin
import kotlin.time.Duration.Companion.seconds

KoTandemClient.create(endpoint, httpClient = shared) {
    timeout {
        connect = 5.seconds
        request = 15.seconds
        socket = 30.seconds
    }
    maxResponseBytes = 2 * 1024 * 1024
    token { accessToken }
}.use { client ->
    RemoteUserApi(client).getUser("10001")
}
```

- `request` 限制单次 HTTP 请求总耗时，默认 10 秒，原构造器的 `timeoutMillis` 仍然有效。`connect` 限制建连时间，`socket` 限制读写空闲时间，两者默认沿用引擎配置。显式设置的时长必须有限且至少为 1 毫秒。按 [Ktor 引擎支持表](https://ktor.io/docs/client-timeout.html#limitations)，Darwin 不支持独立的建连超时，浏览器不支持建连和读写空闲超时。订阅仍有独立的 15 秒消息等待期限。
- 一次逻辑调用只有一个 Deadline，取调用方 `RequestContext` 剩余预算与 `request` 的较短值；令牌提供函数与 `ClientSession` 刷新、请求编码、每次尝试的 `ClientPlugin`、重试退避和响应解码都消耗同一预算。到期时以 `ClientFailure(REQUEST_TIMEOUT)` 失败并取消在途工作。客户端通过 `X-Request-Timeout-Ms` 发送剩余毫秒（1 至 86 400 000）；服务端与 `server.timeout.requestMillis` 取较小值，认证、准入、请求体、幂等、拦截器、业务和数据库共享该期限，超时返回 `DEADLINE_EXCEEDED`（504）。
- `maxResponseBytes` 必须为正，默认 2 MiB，原构造器也使用这个上限。成功和错误响应都按字节计数。`Content-Length` 超限时立即拒绝，流式读取最多取上限加一个字节。这项限制不控制引擎或插件内部的缓冲。
- 每次请求或建立订阅前重新读取令牌。HTTP 允许 `null` 表示匿名，订阅必须提供令牌。访问令牌限 1 到 1024 个可见 ASCII 字符（`!` 到 `~`），不允许空格。令牌提供函数返回非法值时，客户端在联网前抛出 `RpcFailure(RpcError.UNAUTHENTICATED)`。
- 使用[可轮换会话](../../kotandem-client/src/commonMain/kotlin/io/kotandem/client/session/ClientSession.kt)时，将示例中的 `token { accessToken }` 换成 `session(clientSession, retryableReads = setOf("v1.user.get"))`。两者互斥。只将可安全重放的读操作加入集合，默认集合为空。

### 认证刷新、重试和订阅状态

把网络重试和登录会话分别配置。下面的查询可以在身份失效时刷新一次，也可以在暂时性故障后重试。更新操作只有携带[幂等键](../../kotandem-client/src/commonMain/kotlin/io/kotandem/client/transport/IdempotentRpcClient.kt)时才允许网络重试。

```kotlin
import kotlin.time.Duration.Companion.milliseconds

val client = KoTandemClient.create(endpoint) {
    session(clientSession, retryableReads = setOf("v1.user.get"))
    retry(
        idempotentMethods = setOf("v1.user.get"),
        keyedMethods = setOf("v1.user.update"),
    ) {
        maxAttempts = 3
        initialDelay = 500.milliseconds
    }
}
```

- 没有 `@ReadOnly`／带键 `@Idempotent` 策略也不在名单中的方法默认不重试；`retry` 的方法名名单可以留空，只调整 `maxAttempts` 与 `initialDelay`，仍不会让其他方法获得资格。`idempotentMethods` 只放天然可重复执行的过程。需要服务端去重的写操作只放入 `keyedMethods`，并通过 `client.call(method, request, key)` 或 `IdempotentRpcClient` 提供同一次写入的固定键。不要把写操作加入 `retryableReads`，也不要重试一次性刷新令牌的交换。
- 只重试网络错误、超时和明确的 HTTP 503 加 `service_unavailable`。请求在第一次发送前编码一次。退避时间按指数增加，加入 75% 到 100% 的随机抖动，最多 30 秒。初始间隔为 1 毫秒到 30 秒。尝试次数为 1 到 10 次，默认 3 次，包含首次发送及身份刷新后的重放。只配置会话时，原有的只读刷新重放仍最多一次。协程取消会终止退避。
- 同一 `ClientSession` 的并发调用共享刷新结果。使用普通 `token` 提供函数时，如果退避后令牌变化，客户端会停止重放，防止请求跨账号执行。
- 通过 [client.metrics](../../kotandem-client/src/commonMain/kotlin/io/kotandem/client/transport/ClientMetrics.kt) 读取或收集 HTTP 统计。`completed` 包括最终成功和失败的逻辑调用，`failureRate` 是失败占比，取消单独计数。`lastDuration` 和 `totalDuration` 包括获取凭证、退避和重试。只统计次数与时长，不采集地址、请求体或令牌。
- `client.connectionState` 是只读的 `StateFlow<SubscriptionStatus>`。通过 `value.state` 读取整体状态，通过 `connecting`、`connected`、`reconnecting` 查看各阶段的订阅数，`reconnects` 记录实际重连尝试。首次有效数据或心跳确认后计为在线。任一订阅在线时整体状态为 `CONNECTED`，最后一个收集者退出后为 `DISCONNECTED`。观察这个状态不会创建订阅。

### 客户端回环压测

[ClientBenchmark](../../kotandem-client/src/jvmTest/kotlin/io/kotandem/client/transport/ClientBenchmark.kt) 使用同一 JVM 内的 OkHttp 客户端与 CIO 回环服务。下面三个参数依次是每组 HTTP 请求数、并发订阅数和保持秒数。普通测试不会自动启动压测。

```sh
./gradlew -PkoTarget=jvm :kotandem-client:clientBenchmark --args='2000 256 300'
```

预热后分批交替测量复用连接和每次响应断开连接，输出服务端观察到的来源端口数、每秒请求数和 P50、P95、P99 延迟。订阅按版本逐条确认，检查每路是否持续收到数据，验证并发期间的 HTTP 调用、重连次数和取消后的两端清理。每 30 秒请求一次 GC 并记录整个 JVM 的已用堆，包含客户端与测试服务端。短时堆采样不能证明长期无泄漏。

本机测试中，默认 OkHttp 配置在 64 路长连接时出现排队。达到 64 路时，压测单独注入 `Dispatcher.maxRequests = streams + 8` 的引擎，为普通请求留出余量。SDK 仍沿用平台默认值。实际部署前应在目标设备上核对并发预算、线程数和内存。

**本次本机基线**　macOS ARM64、JDK 17、明文回环。每轮先预热 200 次，再交替测量 10 批，每种模式各 2,000 次串行调用。下表取三轮各指标的中位数。连续测完一组再测另一组时，曾观察到吞吐排序随机器负载反转。结果只用于复查连接复用和后续同环境对比。

| 连接策略 | 来源端口数 | 请求数/秒 | P50 | P95 | P99 |
|---|---:|---:|---:|---:|---:|
| 每次断开 | 2,000 | 1,339 | 630 µs | 1,508 µs | 2,071 µs |
| 批内复用 | 10 | 2,511 | 325 µs | 869 µs | 1,278 µs |

独立的 256 路订阅测试中，调度上限为 264，持续 300 秒，共接收 76,290 条有序消息，重连 0 次。第 30 秒和第 300 秒的已用堆分别为 28.7 MiB、29.1 MiB。取消收集并等到服务端连接数归零后为 17.4 MiB。更长的稳定性测试可将最后一个参数改为 `3600` 或 `86400`，并在目标机另行记录进程常驻内存。

### 处理调用失败

可以统一捕获 [KoTandemException](../../kotandem-contract/src/commonMain/kotlin/io/kotandem/contract/error/RpcFailure.kt) 并读取 `code`。协议拒绝仍抛出 `RpcFailure`。原先捕获 `IOException` 或 `SerializationException` 处理传输和编解码错误的调用方，请改为捕获 [ClientFailure](../../kotandem-client/src/commonMain/kotlin/io/kotandem/client/transport/ClientFailure.kt)，通过 `error` 区分网络故障、请求超时、建连超时、读写超时、编解码失败、响应超限、不支持的响应编码、批量超限及文件传输错误。原始异常保留在 `cause` 中，可能包含请求地址或响应片段，日志只记录错误码。协程取消继续向上传播。

客户端在解码前拒绝超过 64 KiB 的订阅消息。Native 默认引擎还设置了帧大小上限。OkHttp 和浏览器会先接收完整消息，应用层检查无法限制引擎接收时的内存占用。

## 模块与依赖

| 模块 | 职责 |
|---|---|
| [kotandem-core](../../kotandem-core/README.md) | 环境配置、类型化模块装配、请求身份、运行时事件、插件生命周期、资源作用域、健康探针与韧性端口 |
| [kotandem-config](../../kotandem-config) | 配置文件、环境覆盖、数据库与缓存配置校验，以及配置快照重载与可选轮询 |
| [kotandem-monitoring](../../kotandem-monitoring/README.md) | 服务端可选插件，负责结构化日志、有界队列、运行计数、OTLP JSON 与 Prometheus 导出 |
| [kotandem-monitoring-otlp](../../kotandem-monitoring-otlp) | 可选的 Ktor OTLP/HTTP JSON 传输、增量批导出器（有界队列、重试、关闭排空）与快照导出助手 |
| [kotandem-audit](../../kotandem-audit) | 审计事件端口；按白名单 JSON Lines 追加到本地文件（见 [框架通用能力 · 文件审计存储](../engineering/framework-capabilities.md#文件审计存储)） |
| [kotandem-contract](../../kotandem-contract/README.md) | 类型化调用定义、JSON 兼容策略、公开错误、HTTP 路由、响应编解码、映射与声明式注解 |
| [kotandem-rpc](../../kotandem-rpc) | 通用客户端接口、路由绑定、请求分派、拦截器 `RpcResponse`、`traceparent` 与协议辅助类型 |
| [kotandem-sync](../../kotandem-sync) | 共享订阅协议、游标恢复、增量去重和重试 |
| [kotandem-server](../../kotandem-server/README.md) | Ktor CIO 服务引擎、HTTP 与 WebSocket 边界、幂等请求入口、健康／指标／文件端点、服务生命周期 |
| [kotandem-client](../../kotandem-client/README.md) | Ktor 客户端、平台引擎选择、凭证、超时与响应解码、文件传输与插件 |
| [kotandem-auth](../../kotandem-auth) | 凭证校验、角色检查、令牌签发和会话生命周期 |
| [kotandem-cache](../../kotandem-cache) | 缓存端口、固定窗口策略、进程内计数 |
| [kotandem-cache-redis](../../kotandem-cache-redis) | 原生 Redis 二进制缓存、共享窗口计数和跨实例失效通知通道 |
| [kotandem-data](../../kotandem-data/README.md) | 事务、连接池、类型化仓储、`TypedQuery`、`DataLoader`、批量／upsert、流式结果、发件箱与方言 |
| [kotandem-data-postgres](../../kotandem-data-postgres) | 原生 PostgreSQL 适配器、实体校验、显式版本迁移、COPY、执行计划与发件箱/收件箱归档，启用时动态加载 `libpq` |
| [kotandem-data-sqlite](../../kotandem-data-sqlite) | 动态加载 SQLite 3 的连接池适配器、IMMEDIATE 写事务迁移与目录校验 |
| [kotandem-data-mysql](../../kotandem-data-mysql) | 动态加载 MySQL/MariaDB 客户端、原生冲突更新与按能力回读的连接池、命名锁迁移与目录校验适配器 |
| [kotandem-test](../../kotandem-test) | 进程内测试服务助手、SSE/WebSocket 断言与三库 Repository 兼容性套件（见 [testing.md](../engineering/testing.md)） |
| [kotandem-declarative](../../kotandem-declarative) | 声明式包装类运行期：授权、限流、缓存与提交后失效、事务和审计（见 [declarative.md](../engineering/declarative.md)） |
| [kotandem-scheduler](../../kotandem-scheduler) | 单进程协程调度、Cron 表达式、JobLock／JobStore，JSON 文件 JobStore 与恢复助手 |
| [kotandem-file](../../kotandem-file/README.md) | 文件元数据、存储端口与内存／本地实现、Range、进度和续传模型 |
| [kotandem-offline](../../kotandem-offline/README.md) | 客户端离线缓存策略、写队列、游标、增量同步与 Apple/Linux 安全凭证适配 |
| [kotandem-offline-room](../../kotandem-offline-room/README.md) | 可选 Android Room 事务存储和 Keystore 凭证适配，使用 `-PkoAndroid=true` 启用 |
| [kotandem-bom](../../kotandem-bom) | Java Platform 约束 BOM，统一根构建实际包含的框架模块版本（见 [release/README.md](../release/README.md)） |
| [kotandem-codegen](../../kotandem-codegen/README.md) | 生成 RPC/HTTP、实体映射、仓储实现、迁移清单、类型化 SQL、声明式／调度注册器及静态模块装配代码 |
| [kotandem-gradle-plugin](../../kotandem-gradle-plugin/README.md) | 注册生成任务，连接 KMP 源集与生成文件 |
| [kotandem-cli](../../kotandem-cli/README.md) | 项目初始化（`minimal` / `backend` / `kmp-mobile` / `fullstack`、SQLite/PG/MySQL、Maven/BOM）、业务/仓储/迁移生成、OpenAPI、TS/Swift SDK 与离线诊断 |
| [samples](../../samples/README.md) | `user-contract`、`user-service`、`backend`、`user-client` 与可选 `android-client` 五个接入模块 |

应用依赖框架，框架不反向依赖用户业务。旧的 [examples/engineering](../../examples/engineering/README.md) 仍作为独立工程演示构建期生成与插件机制。

## 构建与验收

```sh
./build.sh ci
./gradlew -PkoTarget=jvm checkStandards
./build.sh one kotandem-codegen jvm
./build.sh one kotandem-gradle-plugin jvm
./build.sh one kotandem-cli jvm
./build.sh scaffold
./build.sh one kotandem-contract jvm
./build.sh one kotandem-auth macosArm64
./build.sh one kotandem-sync jvm
./build.sh one kotandem-monitoring jvm
./build.sh one kotandem-cache jvm
./build.sh one kotandem-cache-redis macosArm64
./build.sh one kotandem-data jvm
./build.sh one kotandem-data-postgres macosArm64
./build.sh test macosArm64
./build.sh rebuild jvm
./build.sh all linuxX64 release
./build.sh all linuxArm64 release
./build.sh all iosArm64
./build.sh all iosSimulatorArm64
./build.sh all js
./build.sh package macosArm64 release
python3 tools/test_release.py macosArm64 release
```

- `one` 选择单个模块和必要依赖，`all` 选择一个目标下的全部模块，`rebuild` 强制重跑并关闭 Gradle 构建缓存。编译前运行仓库规范检查。运行时模块使用同一个 `koTarget`，生成器固定在 JVM 上编译和执行。Gradle 插件与 CLI 有独立的构建入口，分别通过 `one` 执行插件验证与打包、安装命令行程序。
- `ci` 在当前宿主机顺序执行规范检查、规则回归、JVM 测试、宿主机 Native 测试、内存冒烟、故障注入、短时 memory soak、PostgreSQL、同步、Redis、脚手架、CLI 构建与黑盒验收，并生成和验证调试发布包。它只使用脚本创建的临时数据库与独立 Redis，不读取本机配置或已有数据；Linux ARM64、交叉编译与真机测试不在其中。
- macOS ARM64、Linux x64 和 Linux ARM64 的应用产物位于 `samples/<应用>/build/bin/<目标>/<debug或release>Executable/`。Linux ARM64 可在匹配环境直接用 `python3 tools/test_native.py linuxArm64 release` 验收交叉构建的产物。
- iOS 和 Kotlin/JS 目标编译客户端库、公共契约及业务代理，未包含应用界面或浏览器跨域配置。JVM 用于快速测试，不交付 JVM 服务端。Android 独立工程使用 JVM 17 编译，在 ARM64 真机（API 35）上通过 ADB 启动测试进程，验证 503 重试、RPC、WebSocket、状态统计与取消。尚未覆盖 Android 应用前后台切换和 iOS 真机运行。
- Linux ARM64 在本机虚拟机中实际运行了客户端测试程序和独立的 Native 客户端、服务端，覆盖 RPC、订阅快照、在途请求排空及两种退出信号。Linux 使用[信号处理器](../../kotandem-server/src/nativeInterop/cinterop/shutdown.def)记录退出请求，由[服务协程](../../kotandem-server/src/commonMain/kotlin/io/kotandem/server/transport/KoTandem.kt)每 50 毫秒检查标志。信号处理器属于整个进程，部署采用每进程一个服务端实例。
- 编译通过只说明该目标产物可构建。实际部署仍须在对应系统验证网络、动态库、退出行为和凭证策略。`/ready` 和 `/health/ready` 要求服务已经接受流量，再评估已注册的 readiness 检查；样例在配置 PostgreSQL 时注册 `SELECT 1` 探针，因此会访问数据库，没有 Redis 探针。`/health/live` 只评估 liveness，不执行 readiness／startup 依赖。Native 引擎收到 `SIGTERM` 或 `SIGINT` 后撤销就绪状态并停止接入。服务等待进行中的请求限时结束，再取消后台监听、逆序释放模块和插件。端口关闭后探针会连接失败。部署时还需在目标环境核对停机时限。

[CI 工作流](../../.github/workflows/ci.yml)配置为在 Linux x64 与 macOS ARM64 的 GitHub 托管运行器上安装 JDK 17、Python 3.12、PostgreSQL 17、Redis、libpq 和 OpenSSL 3，然后调用 `./build.sh ci`。另有三库后端、Android Room 模拟器、Collector、控制台、[Linux Secret Service 和 Apple 钥匙串](../engineering/offline-operations.md#平台凭证存储验收)与生成 SDK 的检查。工作流由推送、拉取请求、手工和每周定时触发。定时任务额外运行一小时 PostgreSQL HTTP 长稳并上传报告。Linux ARM64 需要匹配宿主运行器。

验证工具一览（新增模块的单元测试随 `./build.sh test jvm`／宿主机 Native 测试运行；`./build.sh one <模块> <目标>` 只编译目标模块）：

| 工具 | 覆盖 |
|---|---|
| [`tools/test_standards.py`](../../tools/test_standards.py) | 在隔离夹具上回归 KDoc、导入和包路径规则 |
| [`tools/test_cli.py`](../../tools/test_cli.py) | 临时工程的 `init`（含 `kmp-mobile`/`backend`/`maven`/`--dry-run`/`--json`）、`generate`（含 `--http`）、`doctor --json`、`migration`、`inspect`、`openapi`、`sdk` 与退出码 |
| [`tools/test_sdk_websocket.py`](../../tools/test_sdk_websocket.py) | 生成的 TypeScript 与 Swift 客户端对真实服务的单订阅 WebSocket 快照与增量回环测试 |
| [`tools/test_native.py`](../../tools/test_native.py) | 两个真实 Native 进程的 RPC、订阅、权限和停机 |
| [`tools/test_faults.py`](../../tools/test_faults.py) | 截断请求、过载、错误关联头、请求超时和重启恢复 |
| [`tools/test_backend_databases.py`](../../tools/test_backend_databases.py) | 临时 SQLite 和 MySQL 8.4 的后端迁移、资料、轮询订阅、账号与事务幂等测试 |
| [`tools/test_postgres.py`](../../tools/test_postgres.py)、[`tools/test_auth.py`](../../tools/test_auth.py)、[`tools/test_sync.py`](../../tools/test_sync.py) | 临时 PostgreSQL 的迁移／结构、账号、并发和订阅；由 `./build.sh postgres`／`sync` 编排 |
| [`tools/test_redis.py`](../../tools/test_redis.py) | 由 `./build.sh redis` 启动的临时 PostgreSQL 与 Redis，覆盖缓存、限流与故障降级 |
| [`tools/test_keychain.py`](../../tools/test_keychain.py)、[`tools/test_secret_service.sh`](../../tools/test_secret_service.sh)、[`tools/test_ios_keychain.py`](../../tools/test_ios_keychain.py)、[`tools/test_android_profiles.py`](../../tools/test_android_profiles.py) | [macOS 与 Linux 离线登录、iOS 模拟器钥匙串](../engineering/offline-operations.md#平台凭证存储验收)与 [Android Room、Doze、双模拟器游标恢复验证](../engineering/offline-operations.md#6-回归与长稳) |
| [`tools/test_collector.py`](../../tools/test_collector.py) | 本地 OTLP Collector 接收端追踪 ID、RPC 名与凭证脱敏验收 |
| [`tools/dev_console.py`](../../tools/dev_console.py)、[`tools/test_dev_console.py`](../../tools/test_dev_console.py) | 本地只读开发控制台（服务、契约、事件与离线队列摘要）及其回归测试 |
| [`tools/test_scaffold.py`](../../tools/test_scaffold.py) | 独立模板工程的规范检查、增量构建和原生调用 |
| [`tools/test_soak.py`](../../tools/test_soak.py) | 有界读写负载、延迟／错误分位数、进程资源采样；24 小时才构成长稳门槛 |
| [`tools/test_release.py`](../../tools/test_release.py) | 归档摘要、清单结构，以及匹配宿主上的启动、健康检查和退出 |
| [`tools/benchmark.py`](../../tools/benchmark.py)、[`tools/package_release.py`](../../tools/package_release.py) | 资料查询基准与版本化发布包构建 |

### CLI、故障注入与短时 soak

以下检查可单独运行；`--no-build` 需要先执行 `./build.sh one kotandem-cli jvm`（`./build.sh ci` 已包含这两步）：

```sh
./build.sh one kotandem-cli jvm
python3 tools/test_cli.py --no-build
python3 tools/test_cli.py --gradle
python3 tools/test_faults.py macosArm64
python3 tools/test_soak.py macosArm64 --storage memory --hours 0.002 --workers 2 --health-interval 100
python3 tools/test_soak.py macosArm64 --storage postgres --hours 24
python3 tools/test_soak.py macosArm64 --storage postgres --accounts 4 --hot-percent 80 --workers 4 --hours 0.002
```

- [CLI 黑盒测试](../../tools/test_cli.py)在临时工程覆盖 init/generate、doctor、`doctor --database`、`migration status|preview`、`inspect`、`openapi`、`sdk`、退出码、JSON 字段和凭证不外泄；还覆盖 OpenAPI 的空值/集合/枚举/循环/HTTP 映射、固定输出、SDK 冲突保护和非法标识符。`--no-build` 使用已安装的 CLI，`--gradle` 另外运行真实 Gradle 生成、规范检查和 `dev --once`（耗时较长，CI 默认不启用）。测试也检查 `tools/test_soak.py --help`。
- [故障注入](../../tools/test_faults.py)验证请求截断、过载、坏的相关性头、请求超时和重启恢复，需要匹配宿主的 debug 后端（`./build.sh smoke` 会构建）。`./build.sh ci` 在 `smoke` 之后运行 `test_faults.py "$host"` 与 0.002 小时的 memory soak，再运行 PostgreSQL、同步和 Redis 验收。
- [soak 工具](../../tools/test_soak.py)默认 `--hours 24 --storage postgres --workers 4`；短时运行只作冒烟，不证明 24 小时稳定性。最终 JSON 保留 `requests`、`elapsed_seconds`、`p50_ms`/`p95_ms`/`p99_ms`，并新增：
  - 默认使用演示令牌和固定用户。传入 `--accounts N` 可在临时 PostgreSQL 库注册并登录 1 至 30 个普通账号，支持 `postgres` 和 `redis`。每个账号需要两次认证操作，受每分钟 60 次的总额度限制。初始注册、登录使用独立后端，计时与 RSS 采样从正式后端开始。运行中每个账号默认在 720 秒后首次请求前调用 `v1.auth.refresh`，会话有效期遵循服务端设置。示例库刷新凭证最长有效期为 168 小时，轮换不会延长这个期限。
  - `--refresh-seconds N` 只适用于账号模式，可指定 1 至 720 秒。到期后，该账号等待在途读写对完成，再由一个线程刷新。其他账号照常执行。刷新失败或响应身份不匹配时测试失败，不重放可能已消费的令牌。刷新耗时计入总耗时，读写分位数只统计资料 RPC。结果中的 `refreshes_per_account` 与每个账号的已消费令牌数逐一核对，并校验每个账号只有一个会话。
  - `--malloc-arenas N` 在 Linux 目标上仅给被测后端设置 `MALLOC_ARENA_MAX`。需要使用 glibc 分配器，实际行为依赖运行环境。它不调整 Kotlin/Native 固定块页大小。JSON 的 `malloc_arenas` 记录请求的正整数，未指定时为 `null`。
  - `--accounts 1` 用于测量有会话校验的单用户争用。多账号按客户端序号轮换，账号数等于客户端数时每个客户端对应一个账号。`--hot-percent 80` 将每对读写选中首个账号的概率设为 80%，其余账号等概率分配剩余流量，需至少两个账号。此比例是合成负载，实际分配见 `pairs_per_account`。`account_latency_ms` 按 `hot` 与 `others` 分别汇总读写延迟。账号模式结束后检查每个账号至少完成一对读写、版本与成功写入次数一致、历史窗口连续且至多 128 条。任一不满足都会失败。
  - 对照[第二十五轮](../engineering/archive/performance-history.md#第二十五轮资料写事务的预编译与连接池竞争)时，在 `tools/test_soak.py` 的普通资料写入命令上同时传入 `--reuse-profile-transaction --prepare-profile-transaction`，结果记录 `prepare_profile_transaction`。关闭后一个参数即可对照仅复用会话的路径。
  - `--combine-profile-rename` 须与 `--reuse-profile-transaction` 一起使用。此选项会在报告中写入 `combined_profile_rename` 并排除该轮验收。见[第二十二轮对照](../engineering/archive/performance-history.md#第二十二轮回环事件循环与更新提交间隔)。
  - `tools/test_soak.py` 的 `--reuse-profile-transaction` 仅适用于 `--storage postgres` 与 014。报告的 `reuse_profile_transaction` 标明是否请求开启，实际命中须另查 PostgreSQL 统计。
  - `--gc-trigger-percent 51` 和 `--pool-size 3` 分别覆盖被测进程的 `KOTANDEM_GC_TRIGGER_PERCENT` 和 `KOTANDEM_PG_POOL_SIZE`，范围为 51 至 100 和 1 至 256。内存模式不接受连接池参数。JSON 中 `gc_trigger_percent` 和 `pool_size` 为 `null` 表示未覆盖。
  - `threads` 为 Linux 后端线程数，取自与 RSS 相同的 `/proc/<pid>/status` 快照。`max` 是采样期间的最大值，可能漏掉短时变化。关闭采样、读不到数据或平台不支持时 `available` 为 `false`。
  - `rss_high_water_kib` 从 Linux 后端停机前的 `/proc/<pid>/status` 读取 `VmHWM`，可捕捉两次采样之间的峰值。关闭采样、读取失败或平台不支持时为 `null`。判断内存预算时分别核对它与 `rss_kib.end`。
  - `--pairs-per-second N` 设置所有线程合计每秒计划发起的读写对数，每对先读后写。各线程错开发起，落后时跳过错过的周期。它与 `--pause` 互斥。JSON 的 `pairs_per_second` 是目标值，未指定时为 `null`。所有线程就绪后才开始计算 `--hours`，按同一起点调度。RPC 延迟不含发起前的等待。
  - `load_seconds` 从所有客户端就绪计至最后一个客户端完成负载，定速模式正常结束时还包括最后一对读写至计划窗口结束的等待。包含期间的令牌刷新和健康探测。`load_requests_per_second` 用成功资料 RPC 数除以这段时间。未启动或时长为零时速率为 `null`。没有发起任何资料请求会报错。`requests / elapsed_seconds` 仍可用来计算包含被测后端启停与最终就绪检查的速率。
  - 混合读写默认使用线程。加 `--processes` 后每个工作进程使用独立 HTTP 连接，同一账号仍共享一次登录和刷新状态。每种延迟按请求共享一个有界蓄水池，进程启动和退出不计入负载窗口。输出 `client`、`service_cpus` 和 `client_cpus`。
  - 默认将被测后端的日志写入临时文件，结束后扫描。长测可加 `--stream-logs`，由独立线程持续读取标准输出，逐行检查敏感信息，只保留就绪和最后一条 RPC 完成日志供统计。标准错误仍写入临时文件并校验。输出 `stream_logs` 标记采集方式。管道和实时扫描会影响调度，对照时应保持设置一致。还需为 PostgreSQL 数据、索引、预写日志和标准错误预留磁盘空间。
  - 在 Linux 上，读写和只读工具都接受 `--processes --service-cpus 0,1 --client-cpus 2,3`。前一组 CPU 运行后端、数据库与采样，后一组用于客户端。两组均需在当前允许列表内且无交集。CPU 亲和性不保证宿主机独占。只读回归对照要求两组设置匹配。
  - `--idempotency-schema 009` 只安装原有租户幂等表，`014` 追加查询函数，适用于 `postgres` 和 `redis`，默认 `014`。JSON 的 `idempotency_schema` 记录安装版本。旧后端在新库中仍用旧路径，可通过每对读写的 SQL 计数复核。
  - `--auth-schema 002` 使用账号表和原联表查询。`--auth-schema 013` 额外安装会话视图，要求 PostgreSQL 15 或以上。两者仅适用于 `--accounts`。未指定时按数据库版本选择可用的最新结构。JSON 的 `auth_schema` 记录实际安装版本，非账号模式为 `null`。旧后端可在新结构上继续使用原联表查询，应结合 `database.transactions_total` 核对执行路径。
  - `--history-trigger 003` 和 `--history-trigger 012` 可切换临时 PostgreSQL 的资料历史触发器，适用于 `postgres` 和 `redis`，默认 `012`。JSON 的 `history_trigger` 记录实际版本。内存模式不接受该参数，输出 `null`。指定旧后端文件不会自动选用旧触发器。
  - `backend` 默认为 `native`。用 `--executable /tmp/baseline.kexe` 选择自己保存的可信同目标、同变体后端时，记录文件名去掉扩展名后的值。脚本会启动该程序，请自行核实产物来源和构建参数。
  - HTTP 200 后还要校验资料所属用户和用户名类型。写入响应必须含本次提交的用户名。并发改名时后续读取允许返回其他线程已提交的新值。响应校验不计入单次 RPC 耗时。
  - `latency_ms.total`、`latency_ms.read`、`latency_ms.write`，各含 `count`、`p50`、`p95`、`p99`（成功 RPC 的总／读／写分阶段延迟，分位数来自有界蓄水池样本）。
  - `attempts`、`errors`、`read_errors`、`write_errors`、`other_errors`、`readiness_failures`、`error_rate`（RPC 失败尝试数除以尝试总数）和有界的 `error_samples`。出现错误时仍输出最终 JSON，再以退出码 1 结束。
  - `rss_kib`、`file_descriptors`、`connections`，每项含 `available`、`source`、`start`、`end`、`max`、`min`、`samples`。Linux 从 `/proc/<pid>/status` 与 `/proc/<pid>/fd` 读取；macOS 的 RSS 用 `ps -o rss=`，文件描述符与 TCP 连接数用 `lsof`。读不到时 `available` 为 false 并写明原因，不会填假值；连接数包含监听套接字。
  - `subscriptions` 与 `backlog` 明确为 `null` 并附说明：该 HTTP 工作负载不建立 WebSocket 订阅，也没有可靠的积压指标。
  - `--sample-interval` 控制采集间隔（默认 1 秒，0 关闭）。后端 PID 由 `test_native.running_backend(..., on_start=callback)` 的可选回调提供，现有调用者仍只接收端口。测试工具只用 Python 标准库，不依赖 `psutil`。

## 发布与部署

`./build.sh package <目标> <release|debug>` 链接后端和示例客户端并生成版本化发布包。`./build.sh ci` 会用调试包走同一打包、清单、校验和、启动和停机验收。

```sh
./build.sh package macosArm64 release
python3 tools/test_release.py macosArm64 release
```

产物位于 `build/release/kotandem-<版本>-<目标>.tar.gz`，旁边是 `.sha256`。版本默认取自 `gradle.properties` 的 `koVersion`；发版前可用 `KOTANDEM_VERSION=0.2.0` 覆盖，并同时写入构建版本和清单。包内包含 `bin/backend.kexe`、`bin/user-client.kexe`、配置、迁移脚本、systemd 与 nginx 示例、[部署说明](../../deploy/README.md)和逐文件的 `manifest.json`。清单记录格式版本、目标、变体、可用时的源码修订、工具链版本以及每个文件的字节数与 SHA-256。它用于核对完整性，不是数字签名。

部署说明覆盖目标机动态库、配置与迁移检查、systemd 单元、TLS/WebSocket 反向代理、就绪探针、滚动切换和回滚。服务端仍是明文 HTTP，需由可信网关终止 TLS。`/health` 返回固定存活响应；`/health/live` 不执行数据库探针，`/ready`／`/health/ready`／`/health/startup` 会执行已注册检查（样例配置 PostgreSQL 后包含 `SELECT 1`，没有 Redis 探针）。写入重试必须由调用方复用同一个 `Idempotency-Key`。

[发布工作流](../../.github/workflows/release.yml)在 `v*` 版本标签上发布 SDK、三个原生包和九个可选运行库。Linux ARM64 由 Linux x64 交叉构建；手工触发只上传构建产物。发布包的结构检查可在任意构建机执行，启动与停机验证只在目标与宿主一致时执行；systemd 与 nginx 示例尚未在真实主机验收。

### Maven 构件与 BOM

根构建中的 `kotandem-*` 框架模块与 `kotandem-bom` 支持 `maven-publish`。默认版本来自 `gradle.properties` 的 `koVersion`，可用 `-PkoVersion` 覆盖；`build.sh` 仍把 `KOTANDEM_VERSION` 转换为 `-PkoVersion`。默认暂存仓库为 `build/repository`，可用 `-PkoPublishUrl=<URL>` 改成其他仓库。脚本不带签名或推送凭证。

```sh
./gradlew -PkoTarget=jvm :kotandem-core:publishToMavenLocal
./gradlew -PkoTarget=jvm :kotandem-core:publishAllPublicationsToStagingRepository
./gradlew -PkoTarget=jvm :kotandem-bom:publishAllPublicationsToStagingRepository
./gradlew -PkoTarget=jvm publishAllPublicationsToStagingRepository
```

`kotandem-bom`（`io.kotandem:kotandem-bom`）以 `dependencyManagement` 约束当前根构建实际包含的框架模块版本；`-PkoTarget` 的选择仍生效。使用方式、签名/SNAPSHOT 限制、未发布的 CLI、Gradle 插件、样例工程和独立示例见 [Maven 构件与 BOM](../release/README.md)。
