# 文件审计存储

`kotandem-audit` 提供 `io.kotandem.audit.file.FileAuditSink`，实现 core 的 `AuditSink`，把已经由 `AuditLog` 白名单构造的 `AuditEvent` 追加到本地 JSON Lines 文件。

```kotlin
val audit = AuditLog(FileAuditSink("/var/lib/kotandem/audit.jsonl".toPath()))
audit.record("order.approve", AuditResult.SUCCESS, "order", orderId)
```

- 每行字段为 `action`、`result` 及非空的 `actor`、`targetType`、`targetId`、`requestId`、`traceId`；不写请求体、凭据或异常。
- 同一实例的写入由互斥锁串行化，逐行追加后 flush。设置 `maxFileBytes` 后达到阈值会原子移动旧文件到 `.1`（只保留一份备份）；不提供清理、压缩或多份轮转。
- 审计文件可能包含主体和资源标识，访问权限和保留期限由应用负责。
