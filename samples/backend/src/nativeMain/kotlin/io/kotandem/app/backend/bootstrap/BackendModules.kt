package io.kotandem.app.backend.bootstrap

import io.kotandem.app.backend.config.BackendConfig
import io.kotandem.app.backend.config.BackendDriver
import io.kotandem.app.backend.persistence.GeneratedUserRecords
import io.kotandem.app.backend.query.profileInvalidationEnabled
import io.kotandem.app.backend.query.replayLookupEnabled
import io.kotandem.app.backend.query.updatesEnabled
import io.kotandem.app.backend.repository.CachedUsers
import io.kotandem.app.backend.repository.MemoryIdempotency
import io.kotandem.app.backend.repository.PollingAuthStore
import io.kotandem.app.backend.repository.PollingUsers
import io.kotandem.app.backend.repository.PostgresAuthStore
import io.kotandem.app.backend.repository.PostgresIdempotency
import io.kotandem.app.backend.repository.PostgresUsers
import io.kotandem.app.backend.repository.ProfileIdempotency
import io.kotandem.app.backend.repository.ProfileWriteAdmission
import io.kotandem.app.backend.repository.VersionedUsers
import io.kotandem.app.backend.repository.localProfiles
import io.kotandem.auth.authentication.AuthService
import io.kotandem.auth.authentication.OpenSslCrypto
import io.kotandem.cache.policy.Cache
import io.kotandem.cache.policy.LocalWindow
import io.kotandem.cache.policy.WindowCounter
import io.kotandem.cache.redis.store.Redis
import io.kotandem.cache.redis.store.RedisInvalidationChannel
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.core.lifecycle.Modules
import io.kotandem.core.logging.EventSink
import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.outbox.OutboxMessage
import io.kotandem.data.postgres.outbox.PostgresOutboxStore
import io.kotandem.data.transaction.Database
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.service.repository.InMemoryUsers
import io.kotandem.feature.user.service.repository.UserRepository
import io.kotandem.server.transport.IdempotencyStore
import kotlinx.coroutines.CoroutineDispatcher

/**
 * Project Name: KoTandem
 * Class Name: UpdateMode
 * Description: 按实际数据库迁移状态选择关闭订阅、短轮询或提交通知。
 */
internal enum class UpdateMode { DISABLED, POLLING, LISTENING }

internal val profiles = ModuleKey<UserRepository>("profiles")
internal val updates = ModuleKey<UpdateMode>("updates")
internal val idempotency = ModuleKey<IdempotencyStore>("idempotency")
private val storedUsers = ModuleKey<VersionedUsers>("stored-users")
internal val profileLocal = ModuleKey<Cache<UserDto>>("profile-local")
internal val profileChannel = ModuleKey<RedisInvalidationChannel>("profile-channel")
internal val redis = ModuleKey<Redis>("redis")

/** 固定单连接池已串行执行事务。可热重载的池保留并发保护，以便扩容后仍能限制热点写入。 */
internal val BackendConfig.concurrentPostgres: Boolean
    get() = database.driver == BackendDriver.POSTGRESQL && (database.pool.poolSize > 1 || poolReloadMillis > 0)

/** 只登记当前配置需要的工厂。资源创建与回收由应用作用域统一管理。 */
internal fun Modules.backend(config: BackendConfig, events: EventSink, workers: CoroutineDispatcher? = null) {
    if (config.database.driver == BackendDriver.MEMORY) {
        provide(profiles) { InMemoryUsers(listOf(UserDto("10001", "Ada"))) }
        provide(updates) { UpdateMode.POLLING }
        provide(idempotency) { MemoryIdempotency() }
        return
    }

    provide(databaseKey, close = { it.close() }) {
        val pool = config.database.openDatabase(events = events, workers = workers)
        if (config.poolReloadMillis == 0) pool else io.kotandem.data.pool.ReloadableDatabase(pool) {
            println("""{"event":"database.retire.failed"}""")
        }
    }
    provide(idempotency, databaseKey) {
        val db = this[databaseKey]
        if (db.dialect == PostgresDialect) {
            // 可重载池在运行中可能换库，不缓存初始容量或函数探测结果。
            val fixedSize = config.database.pool.poolSize.takeIf { config.poolReloadMillis == 0 }
            PostgresIdempotency(
                db,
                writes = if (config.concurrentPostgres) ProfileWriteAdmission(fixedSize, workers) else null,
                combineRename = config.database.combineProfileRename,
                combinedLookup = fixedSize != null && db.transaction { replayLookupEnabled().enabled },
            )
        } else ProfileIdempotency(db)
    }
    provide(storedUsers, databaseKey) {
        val db = this[databaseKey]
        config.database.checkSchema(db)
        val topic = config.profileInvalidationTopic
        val users = when {
            db.dialect != PostgresDialect -> PollingUsers(db)
            topic == null -> PostgresUsers(db, GeneratedUserRecords(db))
            else -> {
                if (!db.transaction { profileInvalidationEnabled().enabled && updatesEnabled().enabled }) {
                    throw InvalidSetting("REDIS_PROFILE_INVALIDATION")
                }
                val outbox = PostgresOutboxStore(db, topic)
                PostgresUsers(db, GeneratedUserRecords(db)) { eventId, key ->
                    outbox.enqueue(this, OutboxMessage(eventId, topic, key))
                }
            }
        }
        if (!config.accounts) checkNotNull(users.find("10001")) { "Missing demo user. Run migrations first" }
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
    if (config.profileInvalidationTopic != null) {
        checkNotNull(cache)
        provide(profileLocal) { localProfiles() }
        provide(profileChannel, close = { it.close() }) {
            val socket = cache.socket
            if (socket != null) RedisInvalidationChannel(socket, cache.namespace, cache.password, cache.database)
            else RedisInvalidationChannel(checkNotNull(cache.host), cache.port, cache.namespace, cache.password, cache.database)
        }
        provide(profiles, storedUsers, redis, profileLocal) {
            CachedUsers(this[storedUsers], this[redis], events, this[profileLocal])
        }
    } else if (config.profileCache) {
        provide(profiles, storedUsers, redis) { CachedUsers(this[storedUsers], this[redis], events) }
    } else {
        provide(profiles, storedUsers) { this[storedUsers] }
    }
    if (config.accounts) {
        // 热切换后的池可能使用不同的事务时限或结构，保留显式事务边界。
        provide(sessionLookupKey) {
            config.poolReloadMillis == 0 && config.database.pool.transactionTimeoutMillis == 0L
        }
        if (cache != null) provide(limitsKey, redis) { this[redis] }
        else provide(limitsKey) { LocalWindow() }
        installGeneratedModules()
    }
}

/** 账号模式的静态工厂，数据库与限流策略由启动配置决定。 */
internal suspend fun createAuthentication(database: Database, limits: WindowCounter, sessionLookup: Boolean): AuthService {
    val store = if (database.dialect == PostgresDialect) {
        PostgresAuthStore.open(database, sessionLookup)
    } else PollingAuthStore(database)
    return AuthService(store, OpenSslCrypto, limits)
}
