package io.kotandem.client.transport

import io.kotandem.client.session.ClientSession
import io.kotandem.contract.response.RawResponseCodec
import io.kotandem.contract.response.ResponseCodec
import io.kotandem.rpc.protocol.HttpContentFormat
import io.kotandem.rpc.protocol.RpcBatchProtocol
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** 区分单次 HTTP 请求、连接建立和读写空闲期限。未指定的连接和空闲期限沿用引擎配置。 */
class ClientTimeouts internal constructor() {
    var request: Duration = 10.seconds
    var connect: Duration? = null
    var socket: Duration? = null
}

/** 仅在创建客户端时读取配置。静态配置取快照，凭证按次读取。 */
class ClientConfig internal constructor() {
    /** HTTP 成功与错误响应共用的字节上限，默认 2 MiB。 */
    var maxResponseBytes: Int = 2 * 1024 * 1024
    /** 在发往网络前本地运行契约声明式与 [io.kotandem.contract.validation.Validatable] 预检，默认开启。 */
    var validateRequests: Boolean = true
    internal val timeouts = ClientTimeouts()
    internal val retries = ClientRetry()
    internal var idempotentMethods: Set<String> = emptySet()
        private set
    internal var keyedMethods: Set<String> = emptySet()
        private set
    internal var provider: (suspend () -> String?)? = null
        private set
    internal var session: ClientSession? = null
        private set
    internal var retryableReads: Set<String> = emptySet()
        private set
    internal var routePrefix: String = ""
        private set
    internal var defaultResponseCodec: ResponseCodec = RawResponseCodec
        private set
    internal val compression = ClientCompression()
    internal var contentFormat: HttpContentFormat = HttpContentFormat.JSON
        private set
    internal var maxBatchItems: Int = RpcBatchProtocol.DEFAULT_MAX_ITEMS
        private set
    internal val plugins = mutableListOf<ClientPlugin>()
    internal val featurePlugins = linkedMapOf<String, InstalledClientFeaturePlugin<*>>()

    /** 设置各阶段的超时，显式指定的值必须有限且至少为一毫秒。 */
    fun timeout(configure: ClientTimeouts.() -> Unit) {
        timeouts.configure()
    }

    /**
     * 仅遇到网络故障、超时或明确的服务不可用时重试。
     * [idempotentMethods] 必须天然幂等，[keyedMethods] 还要求本次调用提供服务端支持的幂等键。
     * 两个方法名单都可以留空，此时只调整尝试上限和退避，不会让其他方法获得重试资格；
     * 声明只读或幂等策略的方法仍按共享策略重试。
     */
    fun retry(
        idempotentMethods: Set<String> = emptySet(),
        keyedMethods: Set<String> = emptySet(),
        configure: ClientRetry.() -> Unit = {},
    ) {
        val methods = idempotentMethods + keyedMethods
        require(methods.none { it.isBlank() })
        require(idempotentMethods.intersect(keyedMethods).isEmpty()) { "Ambiguous retry policy" }
        this.idempotentMethods = idempotentMethods.toSet()
        this.keyedMethods = keyedMethods.toSet()
        retries.configure()
    }

    /** 在每次调用或订阅连接前读取访问令牌。匿名 HTTP 调用可返回 null。 */
    fun token(provider: suspend () -> String?) {
        require(session == null) { "Choose either token or session" }
        this.provider = provider
    }

    /**
     * 使用可轮换会话。声明只读策略、列入 [retryableReads] 的只读调用，以及声明幂等策略并携带幂等键的调用，
     * 在明确的身份拒绝后可以刷新并重放；每次调用最多刷新一次。
     */
    fun session(session: ClientSession, retryableReads: Set<String> = emptySet()) {
        require(provider == null) { "Choose either token or session" }
        this.session = session
        this.retryableReads = retryableReads.toSet()
    }

    /** 按注册顺序安装请求插件，每个网络尝试都经过它们，不能覆盖身份和请求关联头。 */
    fun plugin(plugin: ClientPlugin) {
        plugins.add(plugin)
    }

    /** 安装对称的客户端功能插件并可选定制配置块；拓扑排序与依赖校验在创建客户端时统一执行。 */
    fun <Config : Any> install(plugin: ClientFeaturePlugin<Config>, configure: Config.() -> Unit = {}) {
        require(plugin.id !in featurePlugins) { "Duplicate client plugin ID: ${plugin.id}" }
        featurePlugins[plugin.id] = InstalledClientFeaturePlugin(plugin, configure)
    }

    internal fun applyFeaturePlugins(): ClientConfig {
        if (featurePlugins.isEmpty()) return this
        val ordered = orderClientPlugins(featurePlugins.values.toList())
        for (entry in ordered) entry.applyInto(this)
        return this
    }

    /** 设置所有 HTTP 路由的共享挂载前缀，必须与服务端 Bindings.group 的嵌套前缀一致。 */
    fun routePrefix(prefix: String) {
        require(
            prefix.isEmpty() || (
                prefix.startsWith("/") && !prefix.contains('?') && !prefix.contains('#') &&
                    prefix.none { it.isWhitespace() || it == '{' || it == '}' }
                ),
        ) { "Route prefix must be an absolute literal path" }
        routePrefix = prefix.trimEnd('/')
    }

    /** 设置没有在共享契约声明响应格式的方法使用的默认响应编解码器，默认保持原始 JSON。 */
    fun responseCodec(codec: ResponseCodec) {
        defaultResponseCodec = codec
    }

    /** 调整 HTTP gzip 接收与请求体压缩阈值；默认只接收 gzip 响应，不主动压缩旧服务可能不支持的请求。 */
    fun compression(configure: ClientCompression.() -> Unit) {
        compression.configure()
        compression.requestGzipThreshold?.let { require(it >= 0) { "Invalid compression threshold" } }
    }

    /** 选择 JSON 或 CBOR 正文编码；默认 JSON，CBOR 只影响按 Accept 协商的 RPC 与批量正文。 */
    fun contentFormat(format: HttpContentFormat) {
        contentFormat = format
    }

    /** 限制客户端一次批量调用的项目数；服务端仍有自己的上限并会用 413 拒绝。 */
    fun batch(maxItems: Int) {
        require(maxItems in 1..10_000) { "Invalid batch item limit" }
        maxBatchItems = maxItems
    }
}

/** 客户端 HTTP 压缩设置；请求压缩必须显式设置阈值，默认保持兼容旧服务端的未压缩请求。 */
class ClientCompression internal constructor() {
    /** 是否发送 Accept-Encoding: gzip 并透明解码 gzip 响应；平台不支持 gzip 时不会声明。 */
    var acceptGzip: Boolean = true

    /** 请求正文达到此 UTF-8 字节数时使用 gzip 并添加 Content-Encoding；null 表示不压缩请求正文。 */
    var requestGzipThreshold: Int? = null
}

/** SSE 读取与重连参数；单次收集内有效，取消后不保留连接。 */
class SseOptions {
    /** 两次完整 SSE 行之间的最长等待，超时按网络故障触发重连。 */
    var readTimeout: Duration = 15.seconds

    /** 地址可恢复故障后的最大重连次数，0 表示不重连。 */
    var maxReconnects: Int = 3

    /** 服务端未发送 retry 指令时使用的重连等待。 */
    var initialReconnectDelay: Duration = 1.seconds
}

internal fun Duration.timeoutMillis(): Long {
    require(isFinite() && inWholeMilliseconds > 0) { "Timeout must be finite and at least 1 ms" }
    return inWholeMilliseconds
}

/** 只对调用方明确保证幂等的 RPC 启用有上限的指数退避。 */
class ClientRetry internal constructor() {
    /**
     * 允许 1 到 10 次，包含首次发送及身份刷新后的重放。
     * 设为 1 时不重放；需要刷新重放的调用至少保留两次尝试。
     */
    var maxAttempts: Int = 3
    /** 退避起点必须在 1 毫秒至 30 秒之间。 */
    var initialDelay: Duration = 500.milliseconds
}
