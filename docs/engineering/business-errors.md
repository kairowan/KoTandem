# 业务错误

框架错误仍由 `RpcError` 枚举定义。应用可以声明自己的稳定业务错误：

```kotlin
enum class OrderError(override val code: String, override val status: Int) : BusinessError {
    ORDER_NOT_FOUND("order_not_found", 404),
    STOCK_INSUFFICIENT("stock_insufficient", 409),
}

throw BusinessException(OrderError.ORDER_NOT_FOUND, listOf(FieldViolation("id", "missing")))
```

`BusinessError.code` 必须是 1 至 64 个字符的小写稳定编码（`[a-z][a-z0-9_]{0,63}`），`status` 默认 400，可覆盖为 4xx/5xx。服务端在单元、批量、WS 和 SSE 路径把业务错误写为 `ErrorBody.code`，HTTP 状态使用业务错误声明的 `status`；字段违规随 `fields` 返回。业务错误优先于 `mapFailure` 的通用异常分类。

客户端收到已知的 `RpcError` 编码时仍抛 `RpcFailure`；收到其他合法编码时抛 `BusinessFailure`，其 `code` 保留服务端稳定编码，`fields` 保留字段违规，HTTP 路径的 `status` 为实际状态。订阅帧没有 HTTP 状态，`status` 为 null。

文件传输客户端的 HTTP 错误也按同一规则恢复：未知但合法且与 HTTP 状态匹配的业务码返回 `BusinessFailure`，会保留 fields；已知 `RpcError` 仍沿用按状态兜底的兼容映射。

`StandardResponseCodec` 用信封 `message` 保存稳定错误码，因此自定义业务错误在标准响应格式下也能被客户端恢复为 `BusinessFailure`。`BusinessErrorRegistry` 可在启动时登记错误枚举，校验编码合法、状态范围、应用内部重复以及和 `RpcError` 的冲突。

仍未实现：国际化错误文案、OpenAPI 自动错误文档、生成器从 `BusinessError` 枚举生成类型化客户端错误。
