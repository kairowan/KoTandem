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

当前提供单服务启动、测试身份、客户端工厂、基础扩展选项和插件生命周期记录。临时数据库与事务回滚、Repository 替身、WebSocket/SSE 断言及契约兼容性断言尚未纳入该模块。
