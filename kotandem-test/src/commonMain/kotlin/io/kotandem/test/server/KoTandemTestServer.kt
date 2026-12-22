package io.kotandem.test.server

import io.kotandem.core.context.Principal
import io.kotandem.core.context.TenantId
import io.kotandem.core.health.HealthRegistry
import io.kotandem.core.lifecycle.Plugin
import io.kotandem.core.logging.EventSink
import io.kotandem.file.model.FileInfo
import io.kotandem.file.store.FileStorage
import io.kotandem.rpc.call.Bindings
import io.kotandem.server.transport.FileAction
import io.kotandem.server.transport.IdempotencyStore
import io.kotandem.server.transport.RpcTrace
import io.kotandem.server.transport.ServerLimits
import io.kotandem.server.transport.kotandem
import io.kotandem.client.transport.ClientConfig
import io.kotandem.client.transport.KoTandemClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Project Name: KoTandem
 * Class Name: KoTandemTestServer
 * Description: 已启动并监听回环随机端口的测试服务，退出测试助手时自动关闭。
 */
class KoTandemTestServer internal constructor(val port: Int) {
    /** 本测试服务的回环基础地址。 */
    val baseUrl: String get() = "http://127.0.0.1:$port"

    /** 创建一个指向本测试服务的客户端；调用方负责关闭它。 */
    fun client(accessToken: String? = "test-token", configure: ClientConfig.() -> Unit = {}): KoTandemClient =
        KoTandemClient.create(baseUrl) {
            if (accessToken != null) token { accessToken }
            configure()
        }

    /** 创建一个指向本测试服务的客户端，交给 [block] 使用并在退出时关闭。 */
    suspend fun <T> withClient(
        accessToken: String? = "test-token",
        configure: ClientConfig.() -> Unit = {},
        block: suspend (KoTandemClient) -> T,
    ): T {
        val client = client(accessToken, configure)
        try {
            return block(client)
        } finally {
            client.close()
        }
    }
}

/** 构造测试用身份；角色和权限只在当前进程中提供服务端授权判断。 */
fun testPrincipal(
    subject: String = "test-subject",
    roles: Set<String> = emptySet(),
    permissions: Set<String> = emptySet(),
): Principal = Principal(subject, roles = roles, permissions = permissions)

/** 仅接受一个测试令牌并返回给定身份的认证函数。 */
fun testTokenAuthenticator(
    principal: Principal,
    token: String = "test-token",
): suspend (String) -> Principal? = { supplied -> if (supplied == token) principal else null }

/**
 * 在随机回环端口启动 KoTandem 服务，执行 [block] 后取消服务并等待清理完成。
 * 服务就绪前使用 10 秒期限；关闭策略与生产入口一致。
 */
suspend fun <T> withKoTandemTestServer(
    authenticate: suspend (String) -> Principal? = { null },
    idempotency: IdempotencyStore? = null,
    plugins: List<Plugin> = emptyList(),
    limits: ServerLimits = ServerLimits(),
    health: HealthRegistry = HealthRegistry(),
    files: FileStorage? = null,
    fileAccess: suspend (Principal, FileAction, String, FileInfo?) -> Boolean = { _, _, _, _ -> false },
    tenantAccess: suspend (Principal, TenantId) -> Boolean = { _, _ -> true },
    events: EventSink = EventSink {},
    onTrace: (RpcTrace) -> Unit = {},
    onCompleted: (Int, Long) -> Unit = { _, _ -> },
    configure: Bindings.() -> Unit = {},
    block: suspend (KoTandemTestServer) -> T,
): T = coroutineScope {
    val ready = CompletableDeferred<Int>()
    val server = launch(Dispatchers.Default) {
        kotandem(
            port = 0,
            authenticate = authenticate,
            plugins = plugins,
            idempotency = idempotency,
            limits = limits,
            health = health,
            files = files,
            fileAccess = fileAccess,
            tenantAccess = tenantAccess,
            events = events,
            onTrace = onTrace,
            onCompleted = onCompleted,
            onReady = { ready.complete(it) },
            configure = configure,
        )
    }
    try {
        val port = withTimeout(10_000) { ready.await() }
        block(KoTandemTestServer(port))
    } finally {
        server.cancelAndJoin()
    }
}
