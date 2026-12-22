package io.kotandem.server.transport

import io.kotandem.core.context.Principal
import io.kotandem.core.context.TenantId
import io.kotandem.core.health.HealthRegistry
import io.kotandem.core.logging.EventSink
import io.kotandem.file.model.FileInfo
import io.kotandem.file.store.FileStorage
import io.kotandem.rpc.call.Bindings
import io.kotandem.rpc.call.RpcInterceptor
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** 在随机回环端口启动测试服务，执行测试块后取消服务并等待其关闭。 */
internal suspend fun <T> withTestServer(
    authenticate: suspend (String) -> Principal?,
    idempotency: IdempotencyStore? = null,
    interceptors: List<RpcInterceptor> = emptyList(),
    limits: ServerLimits = ServerLimits(maxSubscriptions = 4, maxSubscriptionsPerUser = 4),
    health: HealthRegistry = HealthRegistry(),
    healthDetailsAllowed: (Principal) -> Boolean = { true },
    prometheus: (() -> String)? = null,
    metricsAllowed: (Principal) -> Boolean = { it.hasRole("admin") },
    events: EventSink = EventSink {},
    onTrace: (RpcTrace) -> Unit = {},
    tenantAccess: suspend (Principal, TenantId) -> Boolean = { _, _ -> true },
    files: FileStorage? = null,
    fileAccess: suspend (Principal, FileAction, String, FileInfo?) -> Boolean = { _, _, _, _ -> true },
    fileResume: FileResumeLimits = FileResumeLimits(),
    fileResumeDirectory: String? = null,
    maxRequestBytes: Int = 64 * 1024,
    compression: HttpCompression = HttpCompression(),
    configure: Bindings.() -> Unit = {},
    block: suspend (port: Int) -> T,
): T = coroutineScope {
    val ready = CompletableDeferred<Int>()
    val server = launch(Dispatchers.Default) {
        kotandem(
            port = 0,
            authenticate = authenticate,
            maxRequestBytes = maxRequestBytes,
            compression = compression,
            onReady = { ready.complete(it) },
            idempotency = idempotency,
            interceptors = interceptors,
            limits = limits,
            health = health,
            healthDetailsAllowed = healthDetailsAllowed,
            prometheus = prometheus,
            metricsAllowed = metricsAllowed,
            events = events,
            onTrace = onTrace,
            tenantAccess = tenantAccess,
            files = files,
            fileAccess = fileAccess,
            fileResume = fileResume,
            fileResumeDirectory = fileResumeDirectory,
            configure = configure,
        )
    }
    try {
        block(withTimeout(10_000) { ready.await() })
    } finally {
        server.cancelAndJoin()
    }
}

/** 用旧客户端风格的纯 JSON 请求体调用 RPC 端点，可按需附带认证和幂等头。 */
internal suspend fun postRpc(
    port: Int,
    procedure: String,
    body: String,
    token: String? = "good",
    idempotencyKey: String? = null,
    headers: Map<String, String> = emptyMap(),
): HttpResponse<String> {
    val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/rpc/$procedure"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
    if (token != null) builder.header("Authorization", "Bearer $token")
    if (idempotencyKey != null) builder.header("Idempotency-Key", idempotencyKey)
    headers.forEach { (name, value) -> builder.header(name, value) }
    return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString())
}

/** 发送任意方法、路径和可选 Bearer 的测试 HTTP 请求，按文本读取响应并保留状态与头部。 */
internal fun httpRequest(
    port: Int,
    path: String,
    method: String = "GET",
    token: String? = null,
    headers: Map<String, String> = emptyMap(),
    body: String? = null,
): HttpResponse<String> {
    val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
    val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).method(method, publisher)
    if (token != null) builder.header("Authorization", "Bearer $token")
    headers.forEach { (name, value) -> builder.header(name, value) }
    return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString())
}
