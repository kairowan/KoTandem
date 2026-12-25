package io.kotandem.declarative.runtime

import io.kotandem.cache.store.CacheStore
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.data.transaction.Database
import io.kotandem.server.application.ApplicationPlugin
import io.kotandem.server.application.LiveSyncHubKey
import io.kotandem.server.application.createApplicationPlugin
import io.kotandem.server.plugin.AuditLogKey

/**
 * Project Name: KoTandem
 * Class Name: DeclarativePluginConfig
 * Description: 声明式运行期插件配置项，一键串联缓存、限流、数据库事务、审计插件与实时推送插件。
 */
class DeclarativePluginConfig {
    /** 本地 L1 声明式缓存条目上限。 */
    var localCacheEntries: Int = 256

    /** 可选外部缓存后端（如 Redis `CacheStore`）；为 null 时使用进程内本地缓存。 */
    var cacheStoreFactory: ((Configuration) -> CacheStore)? = null

    /** 可选限流后端工厂；为 null 时使用进程内 [InMemoryRateLimitBackend]。 */
    var rateLimitBackendFactory: ((Configuration) -> RateLimitBackend)? = null

    /** 可选数据库模块键；传入后自动向 `@Transactional`、`@CacheEvict(afterCommit)` 与 `@PublishChange` 提供事务支持。 */
    var databaseKey: ModuleKey<Database>? = null

    /** 为 true 时自动注入 [AuditLogKey]（需同时安装 `AuditPlugin`），驱动 `@Audit`。 */
    var useAuditPlugin: Boolean = false

    /** 为 true 时自动桥接 [LiveSyncHubKey]（需同时安装 `LiveSyncPlugin`），驱动 `@PublishChange`。 */
    var useLiveSyncPlugin: Boolean = false

    /** 自定义 [LiveChangePublisher]；设置时优先于 [useLiveSyncPlugin]。 */
    var publisher: LiveChangePublisher? = null
}

/** 声明式缓存实例在 DI 容器中的稳定键。 */
val DeclarativeCacheKey: ModuleKey<DeclarativeCache> = ModuleKey("kotandem.declarative.cache")

/** 声明式限流后端在 DI 容器中的稳定键。 */
val RateLimitBackendKey: ModuleKey<RateLimitBackend> = ModuleKey("kotandem.declarative.rateLimit")

/** [DeclarativeRuntime] 在 DI 容器中的稳定键，供生成的 `Declarative*Service` 包装类直接注入。 */
val DeclarativeRuntimeKey: ModuleKey<DeclarativeRuntime> = ModuleKey("kotandem.declarative.runtime")

/**
 * 官方声明式运行期插件：一行装配 `@Cacheable`、`@CacheEvict`、`@RateLimit`、`@Audit`、`@Transactional`
 * 与 `@PublishChange` 所需的全部运行期依赖，并可无缝联动 `AuditPlugin` 与 `LiveSyncPlugin`。
 */
val DeclarativePlugin: ApplicationPlugin<DeclarativePluginConfig> = createApplicationPlugin(
    id = "kotandem.declarative",
    createConfig = ::DeclarativePluginConfig,
) {
    validate { _, cfg ->
        if (cfg.localCacheEntries <= 0) throw InvalidSetting("DECLARATIVE_CACHE_ENTRIES")
    }
    val capturedCfg = config
    val capturedConfiguration = configuration
    modules {
        provide(DeclarativeCacheKey) {
            DeclarativeCache(
                store = capturedCfg.cacheStoreFactory?.invoke(capturedConfiguration),
                localEntries = capturedCfg.localCacheEntries,
            )
        }
        provide(RateLimitBackendKey) {
            capturedCfg.rateLimitBackendFactory?.invoke(capturedConfiguration) ?: InMemoryRateLimitBackend()
        }
        val runtimeDeps = buildList<ModuleKey<*>> {
            add(DeclarativeCacheKey)
            add(RateLimitBackendKey)
            capturedCfg.databaseKey?.let(::add)
            if (capturedCfg.useAuditPlugin) add(AuditLogKey)
            if (capturedCfg.publisher == null && capturedCfg.useLiveSyncPlugin) add(LiveSyncHubKey)
        }
        provide(DeclarativeRuntimeKey, *runtimeDeps.toTypedArray()) {
            val resolvedPublisher = capturedCfg.publisher ?: if (capturedCfg.useLiveSyncPlugin) {
                val hub = this[LiveSyncHubKey]
                LiveChangePublisher { topic, value -> hub.publishDynamic(topic, value) }
            } else {
                null
            }
            DeclarativeRuntime(
                database = capturedCfg.databaseKey?.let { this[it] },
                cache = this[DeclarativeCacheKey],
                rateLimits = this[RateLimitBackendKey],
                audit = if (capturedCfg.useAuditPlugin) this[AuditLogKey] else null,
                publisher = resolvedPublisher,
            )
        }
    }
}
