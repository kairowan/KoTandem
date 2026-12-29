package io.kotandem.server.plugin

import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.server.application.ApplicationPlugin
import io.kotandem.server.application.createApplicationPlugin
import io.kotandem.server.transport.StaticFilesConfig

/**
 * Project Name: KoTandem
 * Class Name: StaticFilesPluginConfig
 * Description: 静态资源托管插件配置，支持从应用配置白名单或 DSL 覆盖根目录、前缀与 SPA 回退策略。
 */
class StaticFilesPluginConfig {
    /** 静态文件根目录路径；未设置时读取配置键 `STATIC_ROOT`。 */
    var rootDirectory: String? = null

    /** HTTP 挂载前缀，默认 `"/"`。 */
    var mountPrefix: String = "/"

    /** 默认目录索引文件名。 */
    var indexFile: String = "index.html"

    /** 是否开启 SPA 单页应用回退。 */
    var spaFallback: Boolean = false

    /** 单文件字节上限，默认 16 MiB。 */
    var maxFileBytes: Long = 16L * 1024 * 1024

    /** 普通静态资源缓存控制头。 */
    var cacheControl: String = "public, max-age=300"

    /** 索引页缓存控制头。 */
    var indexCacheControl: String = "no-cache"
}

/** 静态资源配置在 DI 容器中的稳定键，供 `kotandemApplication` 自动挂载。 */
val StaticFilesConfigKey: ModuleKey<StaticFilesConfig> = ModuleKey("kotandem.static.files.config")

/**
 * 单二进制静态资源托管插件：支持在无 JVM 原生后端中直接托管 Web / Compose Web 前端构建产物与 SPA 路由，
 * 搭配内置 SQLite / 认证 / 实时同步即可单文件独立交付全栈应用。
 */
val StaticFilesPlugin: ApplicationPlugin<StaticFilesPluginConfig> = createApplicationPlugin(
    id = "kotandem.static.files",
    configFields = mapOf(
        "static.root" to "STATIC_ROOT",
        "static.prefix" to "STATIC_PREFIX",
        "static.spaFallback" to "STATIC_SPA_FALLBACK",
    ),
    createConfig = ::StaticFilesPluginConfig,
) {
    validate { cfg, pluginCfg ->
        val root = pluginCfg.rootDirectory ?: cfg["STATIC_ROOT"]
        if (root.isNullOrBlank() || root.any { it.isISOControl() }) {
            throw InvalidSetting("STATIC_ROOT")
        }
        val prefix = cfg["STATIC_PREFIX"] ?: pluginCfg.mountPrefix
        if (!prefix.startsWith("/") || prefix.any { it.isWhitespace() || it.isISOControl() }) {
            throw InvalidSetting("STATIC_PREFIX")
        }
        val reserved = prefix == "/health" || prefix.startsWith("/health/") ||
            prefix == "/ready" || prefix == "/metrics" ||
            prefix == "/rpc" || prefix.startsWith("/rpc/") ||
            prefix == "/events" || prefix.startsWith("/events/") ||
            prefix == "/sync" || prefix.startsWith("/sync/") ||
            prefix == "/files" || prefix.startsWith("/files/") ||
            prefix == "/_dev" || prefix.startsWith("/_dev/")
        if (reserved) throw InvalidSetting("STATIC_PREFIX")
    }
    val captured = config
    val cfgSnapshot = configuration
    modules {
        provide(StaticFilesConfigKey) {
            val root = requireNotNull(captured.rootDirectory ?: cfgSnapshot["STATIC_ROOT"])
            val prefix = cfgSnapshot["STATIC_PREFIX"] ?: captured.mountPrefix
            val spa = cfgSnapshot["STATIC_SPA_FALLBACK"]?.toBooleanStrictOrNull() ?: captured.spaFallback
            StaticFilesConfig(
                rootDirectory = root,
                mountPrefix = prefix,
                indexFile = captured.indexFile,
                spaFallback = spa,
                maxFileBytes = captured.maxFileBytes,
                cacheControl = captured.cacheControl,
                indexCacheControl = captured.indexCacheControl,
            )
        }
    }
}
