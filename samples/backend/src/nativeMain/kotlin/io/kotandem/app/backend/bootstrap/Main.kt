package io.kotandem.app.backend.bootstrap

import io.kotandem.app.backend.authentication.AccountEndpoints
import io.kotandem.app.backend.authentication.SessionEndpoints
import io.kotandem.app.backend.config.BackendConfig
import io.kotandem.app.backend.config.BackendDriver
import io.kotandem.app.backend.config.backendFields
import io.kotandem.app.backend.routing.bindAccountApi
import io.kotandem.app.backend.routing.bindSessionApi
import io.kotandem.app.backend.routing.bindUserApi
import io.kotandem.app.backend.routing.bindUserUpdates
import io.kotandem.auth.authentication.AuthService
import io.kotandem.core.context.Principal
import io.kotandem.core.health.HealthProbe
import io.kotandem.core.health.HealthRegistry
import io.kotandem.core.health.HealthResult
import io.kotandem.core.health.HealthStatus
import io.kotandem.core.health.healthCheck
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.core.lifecycle.Resource
import io.kotandem.core.lifecycle.resource
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.SyncEvent
import io.kotandem.data.mysql.schema.MysqlSchemaMismatch
import io.kotandem.data.postgres.connection.listenPostgresPartitions
import io.kotandem.data.postgres.schema.SchemaMismatch
import io.kotandem.data.sqlite.schema.SqliteSchemaMismatch
import io.kotandem.feature.user.service.repository.UserRepository
import io.kotandem.feature.user.service.usecase.UserService
import io.kotandem.monitoring.export.OtlpJsonTransport
import io.kotandem.monitoring.lifecycle.Monitoring
import io.kotandem.monitoring.otlp.transport.OtlpBatchExporter
import io.kotandem.monitoring.otlp.transport.OtlpExportPolicy
import io.kotandem.monitoring.otlp.transport.OtlpHttpJsonTransport
import io.kotandem.server.application.kotandemApplication
import io.kotandem.server.transport.ChangeSignal
import io.kotandem.server.transport.IdempotencyStore
import io.kotandem.server.transport.kotandem
import io.kotandem.server.transport.toServerLimits
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.system.exitProcess
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.posix.fflush

/** 入口只登记应用特有的模块与服务，配置预检和资源生命周期由框架统一管理。 */
@OptIn(ExperimentalForeignApi::class)
fun main(args: Array<String>) {
    try {
        when (args.firstOrNull()) {
            "--migrate", "--migration-status" -> migrationCommand(args)
            else -> runBackend(args)
        }
    } catch (error: SchemaMismatch) {
        invalidSchema(error.field, error.reason)
    } catch (error: MysqlSchemaMismatch) {
        // 首段是运行时数据库名，不能进入诊断。
        invalidSchema(error.field.substringAfter('.'), error.reason)
    } catch (error: SqliteSchemaMismatch) {
        invalidSchema(error.field, error.reason)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun invalidSchema(field: String, reason: String): Nothing {
    println("""{"event":"schema.invalid","field":"$field","reason":"$reason"}""")
    fflush(null)
    exitProcess(3)
}

@OptIn(ExperimentalForeignApi::class, NativeRuntimeApi::class)
private fun runBackend(args: Array<String>) = kotandemApplication(args, backendFields) {
    val config = BackendConfig(configuration, server)
    val monitor = Monitoring(scope, config.logCapacity) { line ->
        println(line)
        fflush(null)
    }
    install(monitor)
    install { backend(config, monitor) }
    preview(config::summary)
    var changes: ChangeSignal? = null
    var otlpTransport: BackendOtlpTransport? = null
    var pool: io.kotandem.data.pool.ReloadableDatabase? = null
    var applied = config
    val interval = maxOf(config.poolReloadMillis, config.reloadIntervalMillis)
    if (interval > 0) {
        watchConfiguration(interval.toLong()) { candidate ->
            val next = applied.reloadPool(candidate.configuration)
            if (next != null) {
                checkNotNull(pool).replace(next.database.openDatabase(events = monitor)) { next.database.checkSchema(it) }
                applied = next
                println("""{"event":"database.pool.reloaded"}""")
                fflush(null)
            } else {
                val endpoint = applied.reloadedEndpoint(candidate.configuration)
                checkNotNull(otlpTransport).replace(endpoint)
                applied = BackendConfig(candidate.configuration, server)
            }
        }
    }
    resources { services ->
        if (config.poolReloadMillis > 0) pool = services[databaseKey] as io.kotandem.data.pool.ReloadableDatabase
        config.profileInvalidationTopic?.let { topic ->
            register(invalidationKey) {
                profileInvalidation(
                    scope, services[databaseKey], services[redis], services[profileLocal],
                    services[profileChannel], topic, monitor,
                )
            }
        }
        if (services[updates] == UpdateMode.LISTENING) {
            val signal = ChangeSignal(USER_PARTITIONS, ::userPartition)
            changes = signal
            val info = checkNotNull(config.postgres)
            register(listenerKey) {
                val listenerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val job = listenerScope.launch { listenForUpdates(info, signal, monitor) }
                resource(close = {
                    job.cancelAndJoin()
                    listenerScope.cancel()
                })
            }
        }
        config.otlp?.let { otlp ->
            register(otlpExporterKey) {
                val transport = BackendOtlpTransport(otlp.endpoint)
                otlpTransport = transport
                val exporter = OtlpBatchExporter(
                    scope,
                    monitor,
                    transport,
                    OtlpExportPolicy(
                        intervalMillis = otlp.intervalMillis,
                        queueCapacity = otlp.queueCapacity,
                        maxAttempts = otlp.maxAttempts,
                        retryBackoffMillis = otlp.retryBackoffMillis,
                        maxRetryBackoffMillis = otlp.maxRetryBackoffMillis,
                        shutdownTimeoutMillis = otlp.shutdownTimeoutMillis,
                    ),
                )
                resource(
                    start = { exporter.start() },
                    close = {
                        try {
                            exporter.close()
                        } finally {
                            transport.close()
                        }
                    },
                )
            }
        }
    }
    start {
        // 只由示例服务进程设置。提早启动并发回收，保留自动调堆和超出目标堆时的暂停保护。
        GC.heapTriggerCoefficient = config.gcTriggerPercent / 100.0
        val health = HealthRegistry()
        if (config.database.driver != BackendDriver.MEMORY) {
            val database = this[databaseKey]
            health.register(
                healthCheck(database.dialect.name, probes = setOf(HealthProbe.READINESS, HealthProbe.STARTUP)) {
                    database.transaction { query("SELECT 1") }
                    HealthResult(HealthStatus.UP)
                },
            )
        }
        val auth = if (config.accounts) this[authenticationKey] else null
        serve(config, monitor, health, this[profiles], auth, this[updates], this[idempotency], changes)
    }
}

/**
 * Project Name: KoTandem
 * Class Name: BackendOtlpTransport
 * Description: 在两次发送之间切换 HTTP 客户端，保留导出队列与采样序号，关闭前等待在途发送结束。
 */
private class BackendOtlpTransport(endpoint: String) : OtlpJsonTransport {
    private val lock = Mutex()
    private var active = OtlpHttpJsonTransport(endpoint)

    override suspend fun send(payload: String) {
        lock.withLock { active.send(payload) }
    }

    /** 新客户端创建失败时继续使用旧实例；切换后的旧客户端关闭异常不能回滚已生效的目标。 */
    @OptIn(ExperimentalForeignApi::class)
    suspend fun replace(endpoint: String) {
        lock.withLock {
            val previous = active
            active = OtlpHttpJsonTransport(endpoint)
            try {
                previous.close()
            } catch (_: Exception) {
                println("""{"event":"otlp.retire.failed"}""")
                fflush(null)
            }
        }
    }

    /** 在停止轮询并排空导出队列后关闭当前客户端。 */
    suspend fun close() {
        lock.withLock { active.close() }
    }
}

private const val USER_PARTITIONS = 64
private val invalidationKey = ModuleKey<Resource>("profile-invalidation")
private val listenerKey = ModuleKey<Resource>("update-listener")
private val otlpExporterKey = ModuleKey<Resource>("otlp-exporter")

// 与 005_user_update_partitions.sql 按 UTF-8 无符号字节计算相同分区。
private fun userPartition(subject: String): Int = subject.encodeToByteArray().fold(0) { bucket, byte ->
    (bucket * 31 + (byte.toInt() and 255)) % USER_PARTITIONS
}

private suspend fun serve(
    config: BackendConfig,
    monitor: Monitoring,
    health: HealthRegistry,
    users: UserRepository,
    auth: AuthService?,
    mode: UpdateMode,
    idempotency: IdempotencyStore,
    changes: ChangeSignal?,
): Unit {
    when (mode) {
        UpdateMode.DISABLED -> monitor.record(SyncEvent.DISABLED)
        UpdateMode.POLLING -> monitor.record(SyncEvent.POLLING)
        UpdateMode.LISTENING -> Unit
    }
    kotandem(
        port = config.port,
        host = config.server.host,
        maxRequestBytes = config.server.maxRequestBytes,
        authenticate = { supplied ->
            if (auth != null) auth.authenticate(supplied)
            else if (supplied == config.token) Principal("10001", roles = setOf("admin")) else null
        },
        events = monitor,
        changes = changes,
        idempotency = idempotency,
        limits = config.server.toServerLimits().copy(
            requestDispatcher = if (auth != null && config.concurrentPostgres) Dispatchers.IO else null,
        ),
        mapFailure = ::mapDatabaseFailure,
        health = health,
        prometheus = { monitor.exportPrometheus() },
    ) {
        if (auth != null) {
            bindAccountApi(AccountEndpoints(auth))
            bindSessionApi { actor -> SessionEndpoints(auth, actor) }
        }
        bindUserApi { actor -> UserService(actor.subject, users) }
        if (mode != UpdateMode.DISABLED) {
            bindUserUpdates { actor, input, after -> UserService(actor.subject, users).nextUser(input.id, after) }
        }
    }
}

private suspend fun listenForUpdates(info: String, changes: ChangeSignal, events: EventSink) {
    var retryMillis = 500L
    while (true) {
        try {
            listenPostgresPartitions(
                info,
                channel = "kotandem_user_updates",
                partitionCount = USER_PARTITIONS,
                onListening = {
                    retryMillis = 500L
                    events.record(SyncEvent.LISTENING)
                    changes.notifyChange()
                },
                onNotifications = { partitions ->
                    events.record(SyncEvent.NOTIFIED)
                    if (partitions == null) changes.notifyChange() else partitions.forEach { changes.notifyChange(it) }
                },
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: IllegalStateException) {
            // 心跳仍按游标补读，恢复监听后再主动补读一次。
            events.record(SyncEvent.DISCONNECTED)
            delay(retryMillis)
            retryMillis = minOf(retryMillis * 2, 30_000)
        }
    }
}
