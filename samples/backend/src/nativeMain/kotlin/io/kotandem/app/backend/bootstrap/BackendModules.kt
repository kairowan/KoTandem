package io.kotandem.app.backend.bootstrap

import io.kotandem.app.backend.config.BackendConfig
import io.kotandem.app.backend.persistence.GeneratedUserRecords
import io.kotandem.app.backend.persistence.generatedSchema
import io.kotandem.app.backend.repository.CachedUsers
import io.kotandem.app.backend.repository.MemoryIdempotency
import io.kotandem.app.backend.repository.PostgresAuthStore
import io.kotandem.app.backend.repository.PostgresIdempotency
import io.kotandem.app.backend.repository.PostgresUsers
import io.kotandem.auth.authentication.AuthService
import io.kotandem.auth.authentication.OpenSslCrypto
import io.kotandem.cache.policy.LocalWindow
import io.kotandem.cache.policy.WindowCounter
import io.kotandem.cache.redis.store.Redis
import io.kotandem.config.database.PostgresSettings
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.core.lifecycle.Modules
import io.kotandem.core.logging.EventSink
import io.kotandem.data.postgres.connection.postgres
import io.kotandem.data.postgres.schema.validateSchema
import io.kotandem.data.statement.SqlTelemetry
import io.kotandem.data.transaction.Database
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.service.repository.InMemoryUsers
import io.kotandem.feature.user.service.repository.UserRepository
import io.kotandem.server.transport.IdempotencyStore

/**
 * Project Name: KoTandem
 * Class Name: UpdateMode
 * Description: 按实际数据库迁移状态选择关闭订阅、短轮询或提交通知。
 */
internal enum class UpdateMode { DISABLED, POLLING, LISTENING }

internal val profiles = ModuleKey<UserRepository>("profiles")
internal val updates = ModuleKey<UpdateMode>("updates")
internal val idempotency = ModuleKey<IdempotencyStore>("idempotency")
private val storedUsers = ModuleKey<PostgresUsers>("stored-users")
private val redis = ModuleKey<Redis>("redis")

/** 服务和迁移命令使用同一套连接池策略，迁移只需一个连接。 */
internal fun PostgresSettings.openDatabase(capacity: Int = poolSize, events: EventSink? = null): Database = postgres(
    connectionInfo = checkNotNull(connection),
    capacity = capacity,
    acquireTimeoutMillis = acquireTimeoutMillis,
    idleTimeoutMillis = idleTimeoutMillis,
    maxLifetimeMillis = maxLifetimeMillis,
    transactionTimeoutMillis = transactionTimeoutMillis,
    telemetry = if (monitoringEnabled && events != null) {
        SqlTelemetry(events, slowQueryMillis, logStatements, traceTransactions)
    } else null,
)

/** 只登记当前配置需要的工厂。资源创建与回收由应用作用域统一管理。 */
internal fun Modules.backend(config: BackendConfig, events: EventSink) {
    if (config.postgres == null) {
        provide(profiles) { InMemoryUsers(listOf(UserDto("10001", "Ada"))) }
        provide(updates) { UpdateMode.POLLING }
        provide(idempotency) { MemoryIdempotency() }
        return
    }

    provide(databaseKey, close = { it.close() }) {
        config.datasource.openDatabase(events = events)
    }
    provide(idempotency, databaseKey) { PostgresIdempotency(this[databaseKey]) }
    provide(storedUsers, databaseKey) {
        val db = this[databaseKey]
        db.transaction { validateSchema(generatedSchema) }
        val users = PostgresUsers(db, GeneratedUserRecords(db))
        if (!config.accounts) checkNotNull(users.find("10001")) { "Missing demo user. Apply 001_users.sql first" }
        users
    }
    provide(updates, storedUsers) {
        val users = this[storedUsers]
        when {
            !users.supportsUpdates() -> UpdateMode.DISABLED
            users.supportsNotifications() -> UpdateMode.LISTENING
            else -> UpdateMode.POLLING
        }
    }

    val cache = config.redis
    if (cache != null && (config.profileCache || config.accounts)) {
        provide(redis, updates, close = { it.close() }) {
            require(!config.profileCache || this[updates] != UpdateMode.DISABLED) {
                "Profile cache requires 003_user_updates.sql"
            }
            val socket = cache.socket
            if (socket != null) Redis(socket, cache.namespace, cache.password, cache.database)
            else Redis(checkNotNull(cache.host), cache.port, cache.namespace, cache.password, cache.database)
        }
    }
    if (config.profileCache) {
        provide(profiles, storedUsers, redis) { CachedUsers(this[storedUsers], this[redis], events) }
    } else {
        provide(profiles, storedUsers) { this[storedUsers] }
    }
    if (config.accounts) {
        if (cache != null) provide(limitsKey, redis) { this[redis] }
        else provide(limitsKey) { LocalWindow() }
        installGeneratedModules()
    }
}

/** 账号模式的静态工厂，数据库与限流策略由启动配置决定。 */
internal suspend fun createAuthentication(database: Database, limits: WindowCounter): AuthService {
    val store = PostgresAuthStore(database)
    store.checkSchema()
    return AuthService(store, OpenSslCrypto, limits)
}
