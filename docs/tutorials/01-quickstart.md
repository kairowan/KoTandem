# 教程 01：5 分钟跑通全栈应用

生成一个 Kotlin/Native 后端和两个共用 Compose Multiplatform 页面的应用。开发机需要 JDK 17 或更高版本。联调命令使用 JVM 启动后端，生产构建仍可生成 Native 可执行文件。

## 第一步　生成并启动工程

从 [GitHub Releases](https://github.com/kairowan/KoTandem/releases) 下载 SDK 压缩包和校验文件，校验并解压后，在 SDK 根目录执行以下命令。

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

```text
my-shop/
├── contract/   # GreetingApi, contract.json
├── server/     # GreetingService, SQL, JVM + Kotlin/Native
├── client/     # GreetingClient, offline cache, XCFramework
├── mobile/     # commonMain → GreetingApp, GreetingScreen, GreetingState
├── android/    # MainActivity, Room, Keystore, WorkManager
├── ios/        # MyShop.xcodeproj
├── config/
├── kotandem.yaml
└── build.sh
```

## 第二步：看懂最小的一条调用链路

打开刚生成的 `contract/src/commonMain/kotlin/dev/example/shop/contract/api/GreetingApi.kt`，整个接口契约只有几行纯 Kotlin 代码：

```kotlin title="contract/src/commonMain/kotlin/dev/example/shop/contract/api/GreetingApi.kt"
package dev.example.shop.contract.api

import io.kotandem.contract.codec.RpcMethod

interface GreetingApi {
    @RpcMethod("v1.greeting.hello") // @tip: 稳定路由名同时写入 `contract.json`，客户端与服务端共享此路径 `POST /rpc/v1.greeting.hello`
    suspend fun hello(name: String): String // @tip: 编译期零反射生成 `RemoteGreetingApi` 客户端挂起函数与 `bindGreetingApi` 服务端绑定
}
```

当你运行构建时，KoTandem 的编译期代码生成器会扫描这份接口，**在零运行时反射的前提下**同时生成两侧胶水代码：

1. **客户端代理 `RemoteGreetingApi`**：放入 `:client`，移动端直接调用挂起函数 `greetings.hello("Android")`。
2. **服务端路由绑定 `bindGreetingApi`**：放入 `:server`，把 HTTP/RPC 请求反序列化、做边界校验后转发给你的 `GreetingService`。
3. **契约清单 `contract.json`**：用于兼容性门禁、OpenAPI 3.1 导出，以及 TypeScript / Swift 客户端生成。

再看服务端入口 `server/src/commonMain/kotlin/dev/example/shop/server/bootstrap/Main.kt`，同样没有繁琐的框架样板：

```kotlin title="server/src/commonMain/kotlin/dev/example/shop/server/bootstrap/Main.kt"
fun main(args: Array<String>) = kotandemApplication(args) { // @tip: 原生应用入口：自动加载 `config/application.yaml`、执行启动预检并管理优雅停机
    val token = configuration.demoToken(server) // @tip: 从环境变量 `KOTANDEM_TOKEN` 读取演示令牌，不会出现在日志中
    install { installGeneratedModules() } // @tip: 编译期静态生成的 DI 模块装配，无运行时反射扫描
    routes(authenticate = { if (it == token) Principal("demo") else null }) { services -> // @tip: 默认拒绝未认证请求，认证回调在信任边界独立执行
        bindGreetingApi { services[greetingKey] }
    }
}
```

## 第三步：一条命令生成你的第一个业务切片

真实业务远不止一个 `Greeting`。运行 `generate feature --full`，CLI 会把**契约、服务端实现、数据库实体/仓储、建表 SQL 迁移、KMP 离线客户端门面、双端测试以及 `Main.kt` 路由注册**一次性配齐：

```sh
../KoTandem/kotandem generate feature product --full
```

生成的 9 个文件分别负责契约、服务端、存储和客户端。

- `contract/.../ProductApi.kt` & `ProductDto.kt`：共享接口与传输对象
- `server/.../ProductService.kt`：服务端实现与边界校验
- `server/.../ProductEntity.kt` & `ProductRepository.kt`：声明式实体与仓储
- `server/sql/002_create_products.sql`：带 `BEGIN; ... COMMIT;` 事务包络的建表脚本
- `client/.../ProductClient.kt`：已接入 `OfflineRepository` 与 `OfflineWriteQueue` 的多端门面
- `client/.../ProductClientTest.kt` & `server/.../ProductServiceTest.kt`，分别验证离线行为和服务端增删改查

重复运行相同命令会复用文件和迁移编号。若先前生成过基础版，追加 `--full` 可以升级未修改的示例服务和测试。遇到内容冲突时，CLI 会在写入前停止。

默认只对外提供 `getProduct`。新建的内存仓储没有记录，查询会返回 `NOT_FOUND`。可以从 `ProductServiceTest.kt` 查看保存和删除的示例。使用真实数据库前，审核并执行 SQL，再向服务注入 `GeneratedProductRepository(database)`。

`cachedProduct` 默认优先请求网络，只有超时、断网或服务暂时不可用时才回退到同一账户的有效缓存。鉴权失败和记录不存在会直接返回错误。

## 第四步　构建和测试

在生成的工程根目录执行。下列命令只构建和测试，安装启动见第一步。

```sh
./build.sh fast          # JVM tests
./build.sh               # Native server + client tests
./build.sh android       # Android debug APK
./gradlew :mobile:testAndroidHostTest  # shared UI state tests
./build.sh ios           # iOS Simulator .app
./build.sh xcframework   # standalone client SDK
```

---

**下一章**：[教程 02：只写一份契约——RPC、HTTP 分组、校验与业务错误](02-shared-contract.md) →
