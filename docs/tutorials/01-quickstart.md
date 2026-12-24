# 教程 01：5 分钟跑通全栈应用

在本章里，你会从零创建一个完整的 KoTandem 全栈项目：一边是**不依赖 JVM 的 Kotlin/Native 原生后端**，另一边是**共享契约与离线逻辑的 KMP 客户端（附带 Android App 与 iOS SwiftUI 壳）**。整个过程只需要两条 CLI 命令。

> [!TIP]
> **前置环境**：JDK 17+（仅在开发机运行 Gradle 与代码生成器，生产服务端不需要 JVM）、Python 3；在 macOS 上构建 Native/iOS 需要 Xcode；构建 Android APK 需要已配置 Android SDK。

## 第一步：用一条命令初始化全栈工程

在 KoTandem 仓库根目录运行 `kotandem init`，使用 `--preset fullstack` 预设一次性拉起全部 5 个模块：

```sh
./kotandem init ../my-shop --package dev.example.shop --preset fullstack
cd ../my-shop
```

初始化完成后，目录结构非常清晰，每一层职责都直接映射为独立模块：

```text
my-shop/
├── contract/   # 共享契约：@RpcMethod / @Get 接口、DTO、校验约束与 contract.json 基线
├── server/     # Kotlin/Native 原生服务端：业务 Service、数据库仓储、SQL 迁移与入口 Main.kt
├── client/     # KMP 共享库：JVM / Native / iOS / XCFramework + 离线缓存与写队列
├── android/    # Android Application 宿主：RoomLocalStore + Keystore + WorkManager + MainActivity
├── ios/        # iOS SwiftUI 壳：直接对接导出的 MyShopClient.xcframework
├── config/     # application.yaml 服务端配置
├── kotandem.yaml
└── build.sh
```

> [!NOTE]
> 如果你只需要纯后端或不需要移动端宿主壳，可以把 `--preset fullstack` 换成 `--preset kmp-mobile`（仅共享库）、`--preset backend --db postgres` 或默认的最简 `minimal`。也可以在 [在线初始化向导](../../initializer/) 里可视化勾选组合。

## 第二步：看懂最小的一条调用链路

打开刚生成的 `contract/src/commonMain/kotlin/dev/example/shop/contract/api/GreetingApi.kt`，整个接口契约只有几行纯 Kotlin 代码：

```kotlin title="contract/src/commonMain/kotlin/dev/example/shop/contract/api/GreetingApi.kt"
package dev.example.shop.contract.api

import io.kotandem.contract.codec.ReadOnly
import io.kotandem.contract.codec.RpcMethod

interface GreetingApi {
    @RpcMethod("v1.greeting.hello") // @tip: 稳定路由名同时写入 `contract.json`，客户端与服务端共享此路径 `POST /rpc/v1.greeting.hello`
    @ReadOnly // @tip: 声明该接口无业务副作用，供契约清单、OpenAPI 与调用策略读取
    suspend fun hello(name: String): String // @tip: 编译期零反射生成 `RemoteGreetingApi` 客户端挂起函数与 `bindGreetingApi` 服务端绑定
}
```

当你运行构建时，KoTandem 的编译期代码生成器会扫描这份接口，**在零运行时反射的前提下**同时生成两侧胶水代码：

1. **客户端代理 `RemoteGreetingApi`**：放入 `:client`，移动端直接调用挂起函数 `greetings.hello("Android")`。
2. **服务端路由绑定 `bindGreetingApi`**：放入 `:server`，把 HTTP/RPC 请求反序列化、做边界校验后转发给你的 `GreetingService`。
3. **契约清单 `contract.json`**：用于兼容性门禁、OpenAPI 3.1 导出，以及 TypeScript / Swift 客户端生成。

再看服务端入口 `server/src/nativeMain/kotlin/dev/example/shop/server/bootstrap/Main.kt`，同样没有繁琐的框架样板：

```kotlin title="server/src/nativeMain/kotlin/dev/example/shop/server/bootstrap/Main.kt"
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

你会看到它一口气创建并接好了 9 个核心文件：

- `contract/.../ProductApi.kt` & `ProductDto.kt`：共享接口与传输对象
- `server/.../ProductService.kt`：服务端实现与边界校验
- `server/.../ProductEntity.kt` & `ProductRepository.kt`：声明式实体与仓储
- `server/sql/002_create_products.sql`：带 `BEGIN; ... COMMIT;` 事务包络的建表脚本
- `client/.../ProductClient.kt`：已接入 `OfflineRepository` 与 `OfflineWriteQueue` 的多端门面
- `client/.../ProductClientTest.kt` & `server/.../ProductServiceTest.kt`：双端单测骨架

## 第四步：编译原生后端与移动端产物

在 `my-shop/` 目录直接运行内置的 `./build.sh`：

:::tabs
=== 构建原生后端 + 测试
```sh title="macOS / Linux 开发机"
./build.sh # @tip: 链接无 JVM 原生二进制 `server.kexe`、运行契约兼容检查并执行 KMP 客户端单测
```
=== 打包 Android APK
```sh title="需要已配置 Android SDK"
./build.sh android # @tip: 仅在传入 `-PkoAndroid=true` 时加载 AGP，产出 `android/build/outputs/apk/debug/android-debug.apk`
```
=== 导出 iOS XCFramework
```sh title="macOS + Xcode"
./build.sh xcframework # @tip: 编译 `iosArm64` + `iosSimulatorArm64` 并打包静态 `MyShopClient.xcframework`
```
:::

## 第五步：启动原生后端并测试调用

给演示环境设置一个临时令牌后，直接运行刚链接好的原生二进制（macOS ARM64 为例；Linux 将 `macosArm64` 改为 `linuxX64`）：

```sh
export KOTANDEM_TOKEN="$(openssl rand -hex 32)"
./server/build/bin/macosArm64/debugExecutable/server.kexe 8080 &
```

看到 JSON 日志打印 `server.ready` 后，就可以用 `curl`（或打开 [在线调试台](../../debugger/)）直接调用刚生成的 `product` 接口：

```sh
curl -sS -X POST "http://127.0.0.1:8080/rpc/v1.product.get" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $KOTANDEM_TOKEN" \
  -d '{"id":"sku-001"}'
```

返回：

```json
{"id":"sku-001","name":"sku-001"}
```

同时，你也可以直接把 `android-debug.apk` 安装到 Android 模拟器，默认已指向 `http://10.0.2.2:8080`，点击按钮即可演示 Room 离线优先读取与 WorkManager 后台同步。

---

**下一章**：[教程 02：只写一份契约——RPC、HTTP 分组、校验与业务错误](02-shared-contract.md) →
