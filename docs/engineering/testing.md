# 测试服务助手

`kotandem-test` 提供应用测试可复用的最小服务助手，位于 `io.kotandem.test.server`：

```kotlin
withKoTandemTestServer(
    authenticate = testTokenAuthenticator(testPrincipal("tester", roles = setOf("admin"))),
    configure = { bind(api) { principal, request -> service.call(principal, request) } },
) { server ->
    server.client().use { client ->
        val result = client.call(method, request)
    }
}
```

- `withKoTandemTestServer` 在 `127.0.0.1` 的随机端口启动真实 Ktor 服务，就绪后执行代码块，退出时取消并等待资源释放。
- `testPrincipal` 创建测试身份；`testTokenAuthenticator` 只接受指定测试令牌并返回该身份。
- `KoTandemTestServer.client(...)` 创建指向已启动服务的 `KoTandemClient`，调用方负责关闭；`withClient(...)` 自动关闭。
- 可传入 `idempotency`、`plugins`、`limits`、`health`、`files`、`fileAccess`、`tenantAccess`、`events`、`onTrace`、`onCompleted` 和路由 `configure` 块。
- `RecordingPlugin(id)` 记录 `start`／`close` 生命周期事件，可用于断言插件资源被释放。

## 订阅断言

[订阅助手](../../kotandem-test/src/commonMain/kotlin/io/kotandem/test/server/SubscriptionAssertions.kt)默认等待 10 秒。预期列表不能为空。收到指定数量后取消上游，流提前结束或内容不匹配时仅报告位置，避免在断言中暴露资料。以下示例假设服务已经注册了返回连续整数的订阅。

```kotlin
server.withClient { client ->
    client.assertWebSocket(method, 7, listOf(Change(1, 7, snapshot = true), Change(2, 8)))
    client.assertWebSocket(method, 7, listOf(Change(2, 8)), after = 1)
    client.assertSse(method, 7, listOf(7, 8))
}
```

通用 Flow 可调用 `assertStreamPrefix(expected, timeoutMillis)`。数据库兼容性用例位于 `io.kotandem.test.database`。通用临时数据库、Repository 替身和契约兼容性断言仍待实现。
