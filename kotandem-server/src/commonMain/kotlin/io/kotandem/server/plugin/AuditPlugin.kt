package io.kotandem.server.plugin

import io.kotandem.core.audit.AuditEvent
import io.kotandem.core.audit.AuditLog
import io.kotandem.core.audit.AuditResult
import io.kotandem.core.audit.AuditSink
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.rpc.call.RpcInterceptor
import io.kotandem.server.application.ApplicationPlugin
import io.kotandem.server.application.createApplicationPlugin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 供开发态、测试或轻量服务使用的有界内存审计出口，避免日志无限增长。 */
class InMemoryAuditSink(private val capacity: Int = 1024) : AuditSink {
    init {
        require(capacity > 0) { "Invalid audit buffer capacity" }
    }

    private val mutex = Mutex()
    private val entries = ArrayDeque<AuditEvent>()

    override suspend fun write(event: AuditEvent) {
        mutex.withLock {
            entries.addLast(event)
            while (entries.size > capacity) entries.removeFirst()
        }
    }

    /** 返回当前缓冲区内的审计事件快照。 */
    suspend fun snapshot(): List<AuditEvent> = mutex.withLock { entries.toList() }
}

/** 审计插件配置项，可注入文件/远程 [AuditSink] 或开启请求级自动审计中间件。 */
class AuditPluginConfig {
    /** 固定审计出口；未提供时使用 [sinkFactory] 或默认 [InMemoryAuditSink]。 */
    var sink: AuditSink? = null

    /** 按应用 [Configuration] 构造审计出口的工厂（例如按配置路径创建 `FileAuditSink`）。 */
    var sinkFactory: ((Configuration) -> AuditSink)? = null

    /** 默认内存审计缓冲区容量上限。 */
    var inMemoryCapacity: Int = 1024

    /** 为 true 时自动注册全局 RPC/HTTP 审计中间件，记录每次调用的稳定过程名与成败结果。 */
    var auditRequests: Boolean = false
}

/** 审计日志实例在 DI 容器中的稳定键，供业务服务与 `DeclarativePlugin` 共享消费。 */
val AuditLogKey: ModuleKey<AuditLog> = ModuleKey("kotandem.audit.log")

/** 官方审计插件：统一托管 [AuditLogKey] 装配，并支持一键开启请求级自动审计中间件。 */
val AuditPlugin: ApplicationPlugin<AuditPluginConfig> = createApplicationPlugin(
    id = "kotandem.audit",
    createConfig = ::AuditPluginConfig,
) {
    validate { _, cfg ->
        if (cfg.inMemoryCapacity <= 0) throw InvalidSetting("AUDIT_BUFFER_CAPACITY")
    }
    val capturedCfg = config
    val capturedConfiguration = configuration
    modules {
        provide(AuditLogKey) {
            val resolvedSink = capturedCfg.sink
                ?: capturedCfg.sinkFactory?.invoke(capturedConfiguration)
                ?: InMemoryAuditSink(capturedCfg.inMemoryCapacity)
            AuditLog(resolvedSink)
        }
    }
    if (capturedCfg.auditRequests) {
        middleware { services ->
            val log = services[AuditLogKey]
            RpcInterceptor { call, next ->
                try {
                    val outcome = next()
                    log.record(action = call.procedure, result = AuditResult.SUCCESS, targetType = "rpc")
                    outcome
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    try {
                        log.record(action = call.procedure, result = AuditResult.FAILURE, targetType = "rpc")
                    } catch (auditError: Throwable) {
                        error.addSuppressed(auditError)
                    }
                    throw error
                }
            }
        }
    }
}
