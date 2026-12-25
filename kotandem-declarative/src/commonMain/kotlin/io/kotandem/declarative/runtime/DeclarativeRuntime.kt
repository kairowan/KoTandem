package io.kotandem.declarative.runtime

import io.kotandem.cache.codec.CacheCodec
import io.kotandem.contract.declarative.RateLimitScope
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.audit.AuditLog
import io.kotandem.core.audit.AuditResult
import io.kotandem.core.context.requestContextOrNull
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.Propagation
import io.kotandem.data.transaction.SqlSession

/** 将声明式 `@PublishChange` 产出的业务返回值投递到实时同步主题或外部消息总线。 */
fun interface LiveChangePublisher {
    /** 向指定 [topic] 发布一条已提交业务值 [value]。 */
    suspend fun publish(topic: String, value: Any)
}

/**
 * Project Name: KoTandem
 * Class Name: DeclarativeRuntime
 * Description: 为生成的无反射声明式包装类提供授权、限流、缓存、事务、审计与实时变更发布的运行期能力。
 *
 * 缓存键始终包含缓存名、当前已验证主体与生成器展开的参数模板；缺少请求上下文主体时拒绝缓存读取，
 * 因此授权检查必须先于缓存读取。限流默认仅在进程内计数，跨实例额度通过注入 [RateLimitBackend] 提供。
 */
class DeclarativeRuntime(
    private val database: Database? = null,
    private val cache: DeclarativeCache? = null,
    private val rateLimits: RateLimitBackend = InMemoryRateLimitBackend(),
    private val audit: AuditLog? = null,
    private val publisher: LiveChangePublisher? = null,
) {
    /** 按与 RPC 路由相同的语义核对角色与权限，任一组不满足时抛出稳定的 FORBIDDEN。 */
    suspend fun authorize(roles: List<String>, permissions: List<String>) {
        if (roles.isEmpty() && permissions.isEmpty()) return
        val actor = requestContextOrNull()?.principal ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        if (roles.isNotEmpty() && roles.none(actor::hasRole)) throw RpcFailure(RpcError.FORBIDDEN)
        if (permissions.isNotEmpty() && permissions.none(actor::hasPermission)) {
            throw RpcFailure(RpcError.FORBIDDEN)
        }
    }

    /**
     * 按方法、scope 与维度取得一次限流许可，超限时抛出稳定的 RATE_LIMITED。
     * USER 使用当前已验证主体，PROCEDURE 全局共享，CUSTOM 由调用方传入的 key 片段展开。
     */
    suspend fun rateLimit(
        method: String,
        requests: Int,
        periodSeconds: Int,
        scope: RateLimitScope,
        vararg keyParts: String?,
    ) {
        require(method.isNotEmpty() && requests > 0 && periodSeconds > 0) {
            "Invalid declarative rate limit"
        }
        val dimension = when (scope) {
            RateLimitScope.USER -> requestContextOrNull()?.principal?.subject
                ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
            RateLimitScope.PROCEDURE -> method
            RateLimitScope.CUSTOM -> {
                require(keyParts.isNotEmpty()) { "CUSTOM rate limit scope requires key parts" }
                encodeKey(*keyParts)
            }
        }
        val decision = rateLimits.tryAcquire(encodeKey("rl1", method, scope.name, dimension), requests, periodSeconds)
        if (!decision.allowed) throw RpcFailure(RpcError.RATE_LIMITED)
    }

    /**
     * 生成包含身份、缓存名与模板片段的缓存键。请求缺少已验证主体时拒绝，避免匿名共享缓存。
     * 各片段使用长度前缀拼接，值中的冒号、竖线或 null 不会与相邻片段混淆。
     */
    suspend fun cacheKey(name: String, vararg parts: String?): String {
        require(name.matches(NAME_PATTERN)) { "Invalid declarative cache name" }
        val subject = requestContextOrNull()?.principal?.subject
            ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        return encodeKey("ktd1", name, subject, *parts)
    }

    /** 读取缓存，未命中时执行加载器并回填；加载器抛错或取消时不会写入缓存。 */
    suspend fun <T : Any> cached(
        key: String,
        type: String,
        ttlSeconds: Int,
        codec: CacheCodec<T>,
        loader: suspend () -> T,
    ): T {
        val target = cache ?: error("DeclarativeRuntime.cache is not configured")
        return target.load(key, type, ttlSeconds, codec, loader)
            ?: error("Declarative cache stored no value for a non-null result")
    }

    /** 允许缓存空结果的读取入口；空结果同样占用注解声明的 TTL。 */
    suspend fun <T : Any> cachedOrNull(
        key: String,
        type: String,
        ttlSeconds: Int,
        codec: CacheCodec<T>,
        loader: suspend () -> T?,
    ): T? {
        val target = cache ?: error("DeclarativeRuntime.cache is not configured")
        return target.load(key, type, ttlSeconds, codec, loader)
    }

    /** 失效一个完整缓存键；已创建的各 TTL 缓存层都会删除该键。 */
    suspend fun evict(key: String) {
        val target = cache ?: error("DeclarativeRuntime.cache is not configured")
        target.invalidate(key)
    }

    /** 使用注入的 Database 执行事务，原样传递 @Transactional 的传播、隔离与时限选项。 */
    suspend fun <T> transaction(
        propagation: Propagation = Propagation.REQUIRED,
        isolation: Isolation = Isolation.DEFAULT,
        timeoutMillis: Long = 0,
        block: suspend SqlSession.() -> T,
    ): T {
        val target = database ?: error("DeclarativeRuntime.database is not configured")
        return target.transaction(propagation, isolation, timeoutMillis, block)
    }

    /** 记录成功审计，只提交动作、结果、资源类型以及当前上下文中的稳定关联字段。 */
    suspend fun auditSuccess(action: String, resource: String) {
        val target = audit ?: error("DeclarativeRuntime.audit is not configured")
        target.record(action, AuditResult.SUCCESS, targetType = resource)
    }

    /** 记录失败审计；审计出口自身的错误由生成包装类作为 suppressed 附带在原业务异常上。 */
    suspend fun auditFailure(action: String, resource: String) {
        val target = audit ?: error("DeclarativeRuntime.audit is not configured")
        target.record(action, AuditResult.FAILURE, targetType = resource)
    }

    /** 将 `@PublishChange` 主题模板片段安全拼接为无空白、无控制字符的稳定主题名。 */
    fun publishTopic(vararg parts: String?): String {
        val joined = buildString {
            for (part in parts) {
                val segment = part ?: "null"
                require(segment.none { it.isWhitespace() || it.isISOControl() }) {
                    "Invalid publish topic segment"
                }
                append(segment)
            }
        }
        require(joined.isNotBlank() && joined.length <= 128) { "Invalid publish topic" }
        return joined
    }

    /** 向注入的 [LiveChangePublisher] 发布已提交业务变更。 */
    suspend fun publishChange(topic: String, value: Any) {
        val target = publisher ?: error("DeclarativeRuntime.publisher is not configured")
        target.publish(topic, value)
    }
}

private val NAME_PATTERN = Regex("[a-z][a-z0-9_.-]{0,63}")

private fun encodeKey(vararg parts: String?): String = buildString {
    for (part in parts) {
        if (part == null) {
            append('n')
            continue
        }
        append('s')
        append(part.length)
        append(':')
        append(part)
    }
}
