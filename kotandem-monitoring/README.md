# kotandem-monitoring

服务端可选的可观测性模块：累计运行指标、保存最近完成 RPC/订阅的有界追踪快照，
并提供不依赖 HTTP 框架的 Prometheus/OTLP 导出文本。模块不依赖 Ktor，也不发起任何网络请求。

## 追踪快照

`Monitoring.traceSnapshot()` 返回最近 `Monitoring.TRACE_CAPACITY` 个已完成 span 的不可变快照。
`TraceSpan` 只保存关联标识、公开过程名、状态、耗时和时间，不保存载荷、用户标识或异常正文。

| 字段 | 含义 |
|---|---|
| `traceId` | 事件中的安全追踪标识；仅 W3C 小写十六进制形态可进入 OTLP 导出 |
| `requestId` | 经过 `RequestIds` 校验的请求标识，可选 |
| `kind` | `RPC` 或 `SUBSCRIPTION` |
| `status` | 状态码；`isError` 默认按 `status >= 500` 派生，与 `rpc_5xx_total` 同口径 |
| `durationMillis` | 单调时钟测得的耗时，单位毫秒 |
| `startTimeUnixNano` / `endTimeUnixNano` | UTC epoch 纳秒；由完成时刻减去非负耗时推算开始时刻 |
| `spanId` | 每个记录点生成的 16 位小写十六进制标识 |
| `parentSpanId` | 仅在调用方通过 `SpanContext` 提供时存在；事件入口本身不携带它 |

新增字段全部在构造器末尾并带默认值，旧的六参数 `TraceSpan` 构造保持可用。旧构造或缺少时间、
标识的条目仍保留在本地快照，但不会进入 OTLP 导出。

### span 标识与传播 helper

`SpanContext` 持有校验过的 `traceId`、`spanId`、可选 `parentSpanId` 与 `sampled`：

- `SpanContext.fromTraceparent(header, random)`：把合法入站 `traceparent` 转成新的本地子 span，
  沿用 traceId 与采样位，`parentSpanId` 取入站 parent-id，并生成新的 spanId。
- `SpanContext.fromRequestContext(context, random)`：只能沿用 `RequestContext.traceId`（要求 W3C 形态），
  `RequestContext` 现在没有上游 spanId，所以得到的 `parentSpanId` 为空。
- `SpanContext.fromRequestContext(context, traceparent, random)`：header 合法且 traceId 与上下文一致时保留
  parent 与采样位，否则退化到只依据上下文。
- `SpanContext.toTraceparent()`：把当前 spanId 作为下游的 parent-id 输出。
- `Traceparent.newSpanId()` 与 `Traceparent.isValidTraceId/isValidSpanId` 供生成和校验使用。

`Monitoring.record(event, spanContext)` 是保留兼容的 `record(event)` 旁路入口，共用计数与日志逻辑。
仅当 `spanContext.traceId` 与事件 traceId 相同时采用其 spanId/parentSpanId；不匹配或为 null 时
按事件 traceId 生成本地 spanId 且不设父 span。server 现已解析合法入站 `traceparent`，并通过
`kotandem(onTrace = ...)` 的 `RpcTrace` 提供本地 spanId、入站 parentSpanId 与采样位；**样例入口尚未设置
`onTrace`，也没有调用 `record(event, spanContext)`**。接入时需要把同一上下文既交给 `record`，也用于向下游传播。

## OTLP JSON 导出

`OtlpJsonExporter.encode(snapshot, serviceName = "kotandem")` 和便捷方法
`Monitoring.exportOtlpJson()` 手写稳定 JSON，结构为 OTLP `ExportTraceServiceRequest`：

```json
{"resourceSpans":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"kotandem"}}]},"scopeSpans":[{"scope":{"name":"io.kotandem.monitoring"},"spans":[{"traceId":"...","spanId":"...","parentSpanId":"...","name":"user.get","kind":2,"startTimeUnixNano":"1700000000000000000","endTimeUnixNano":"1700000000005000000","status":{"code":1},"attributes":[{"key":"kotandem.span.kind","value":{"stringValue":"rpc"}}]}]}]}]}
```

| OTLP 字段 | 映射 |
|---|---|
| `resourceSpans[0].resource.attributes` | `service.name` 字符串属性，默认 `kotandem` |
| `scopeSpans[0].scope.name` | `io.kotandem.monitoring` |
| `traceId` / `spanId` / `parentSpanId` | W3C 小写十六进制 32/16/16 位；`parentSpanId` 为空时省略字段 |
| `name` | RPC 使用 `procedure`（缺失时 `rpc`），订阅使用 `subscription` |
| `kind` | 固定 `2`（`SPAN_KIND_SERVER`），RPC 与订阅都在服务端完成 |
| `startTimeUnixNano` / `endTimeUnixNano` | UTC epoch 纳秒，按 protobuf JSON 约定编码为十进制字符串 |
| `status.code` | `isError` 时 `2`（ERROR），否则 `1`（OK）；不写异常正文 |
| `attributes` | 下表固定键；`intValue` 按 OTLP JSON 约定编码为十进制字符串 |

属性键与取值：

| 属性 | 类型与值 |
|---|---|
| `kotandem.span.kind` | `stringValue`：`rpc` 或 `subscription` |
| `kotandem.status` | `intValue`：事件状态码 |
| `kotandem.error` | `boolValue`：`isError` |
| `kotandem.duration_ms` | `intValue`：非负耗时毫秒 |
| `kotandem.rpc.procedure` | 仅 RPC 且过程名非空时出现；`stringValue` 经公开过程名规则规范化为限长安全标签 |

`resourceSpans` 为空时输出 `{"resourceSpans":[]}`，这是合法的空 OTLP 请求。快照顺序保持不变。
导出时会跳过不符合 OTLP 形态的条目：非 W3C traceId、缺少或非法 spanId、缺少或倒置的时间、
非法 parentSpanId。非 W3C 的本地 traceId 仍保留在快照与日志中，不伪造 trace 关联。
JSON 转义覆盖引号、反斜杠、换行等控制字符及行分隔符；不做格式化排版以保证稳定单行输出。

本模块**不实现网络传输**。`OtlpJsonTransport` 是发送端口（`suspend fun send(payload: String)`），
由入口实现 HTTP POST（默认路径 `/v1/traces`，`OtlpJsonExporter.CONTENT_TYPE = application/json`）、
TLS、认证、超时和重试；gRPC 使用 protobuf，不能直接复用该 JSON 负载。不要记录发送的负载。

## Prometheus HTTP 响应 helper

`MetricsHttpResponse(status, contentType, body, headers)` 是与框架无关的响应值。
`MetricsHttp.prometheus(monitor, method = "GET", accept = null, ready = true)` 会读取
`monitor.exportPrometheus()` 并返回：

| 情况 | 行为 |
|---|---|
| GET | `200`，`text/plain; version=0.0.4; charset=utf-8`，body 为 Prometheus 文本 |
| HEAD | 与 GET 相同状态/头，body 为空字符串 |
| 其他方法 | `405`，带 `Allow: GET, HEAD` |
| Accept 不可接受 | `406`；按 media type 精确度选择 q 值，仅接受覆盖 `text/plain` 且 q>0 的范围 |
| `ready = false` | `503`，不导出指标 |

成功响应带 `Cache-Control: no-store` 与 `Vary: Accept`，`headers` 不重复 `Content-Type`。
server 适配时把 `status`、`contentType`、`body`（HEAD 为空）与 `headers` 写入自己的响应对象。

**认证与授权由 server 完成。** 此 helper 不识别凭证、不鉴权，也不做限流或 TLS 终止。
server 必须先把指标端点挂在受保护的路由下，在调用 helper 前完成与其它管理端点相同的
认证和权限校验；不要把 helper 或 `Monitoring` 直接暴露为匿名端点。`ready` 参数只是
可选的简单就绪标记，不替代 server 原有的健康/就绪检查。

## 尚未接入

- server 在入口传入 `prometheus` 时注册受保护的 `GET/HEAD /metrics`（Bearer 认证、`metricsAllowed`
  默认要求 `admin` 角色，其它方法 405）；该端点不做 `Accept` 内容协商或 `ready=false` 的 503，
  这些规则属于 `MetricsHttp` helper。样例入口已传入 `monitor.exportPrometheus()`。
- server 已解析入站 `traceparent`，但样例入口**没有**通过
  `SpanContext` + `Monitoring.record(event, spanContext)` 接入 `onTrace`；自动记录路径仍按事件 traceId
  新建 spanId 且 `parentSpanId` 为空，单行 JSON 日志也没有新增 span 字段或 Server-Timing 输出。
- 真实 OTLP HTTP/gRPC 传输、批处理、重试与采集器配置不在本模块实现范围内。
