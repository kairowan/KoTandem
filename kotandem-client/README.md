# kotandem-client

KoTandem 的 Kotlin Multiplatform 客户端传输与会话模块，支持 `jvm`（含 Android JVM 接入）、`macosArm64`、`linuxX64`、`linuxArm64`、`iosArm64`、`iosSimulatorArm64` 与 `js`。

## 平台 HTTP 引擎

| 目标源集 | 默认 Ktor 引擎 |
|---|---|
| `jvmMain` | `ktor-client-okhttp` |
| `appleMain`（macOS / iOS） | `ktor-client-darwin` |
| `linuxMain` | `ktor-client-cio` |
| `jsMain` | `ktor-client-core` 浏览器引擎 |

## 核心能力

- **共享契约调用**：配合 `kotandem-codegen` 生成的 `Remote*Api` 代理使用 [KoTandemClient](src/commonMain/kotlin/io/kotandem/client/transport/KoTandemClient.kt)，支持单次 RPC、HTTP 路由、批量调用（`callBatch`）、CBOR 协商、JVM gzip 压缩与标准响应信封解包。
- **会话与韧性**：支持 `ClientSession`（单飞 401 刷新与只读/带幂等键重放）、按契约策略或名单重试、全链路请求 `Deadline` 看门狗、`ClientPlugin`（含内置熔断 `CircuitBreakerClientPlugin` 与舱壁 `BulkheadClientPlugin`）。
- **实时订阅与文件传输**：支持单订阅 WebSocket（`observe`）、共享连接多路复用订阅（`observeMultiplexed`）、SSE 订阅（`observeEvents`）与流式文件上传/下载/续传（`fileTransfer`）。
- **统一异常分类**：协议拒绝抛出 `RpcFailure` / `BusinessFailure`，传输与编解码失败统一封装为 `ClientFailure(error)`，协程取消保持向上传播。

延伸阅读：[根 README 客户端章节](../docs/guide/reference.md#客户端引擎与连接复用) · [kotandem-offline](../kotandem-offline/README.md)

## 验证

```sh
./gradlew -PkoTarget=jvm :kotandem-client:jvmTest
./build.sh one kotandem-client iosSimulatorArm64
./build.sh one kotandem-client js
```
