package io.kotandem.core.lifecycle

/**
 * Project Name: KoTandem
 * Class Name: Plugin
 * Description: 声明应用扩展的启动依赖和资源所有权，实例由应用入口注入。
 */
interface Plugin {
    /** 应用内唯一的稳定标识。 */
    val id: String

    /** 插件公开接口的正整数版本。 */
    val apiVersion: Int get() = 1

    /** 带最低接口版本的依赖，同时参与启动排序。 */
    val minimumVersions: Map<String, Int> get() = emptyMap()

    /** 必须先启动的插件标识。 */
    val requires: Set<String> get() = emptySet()

    /** 成功时移交关闭句柄，失败时自行回收尚未移交的资源。 */
    fun start(): AutoCloseable
}

/** 在任何资源启动前验证依赖图。独立插件按注册顺序启动，退出和失败时逆序释放。 */
suspend fun <T> withPlugins(plugins: List<Plugin>, serve: suspend () -> T): T {
    return withModules({ registerPlugins(plugins) }) { serve() }
}

/** 仅校验插件版本和依赖，不启动任何插件。 */
fun pluginOrder(plugins: List<Plugin>): List<String> = moduleOrder { registerPlugins(plugins) }

private fun Modules.registerPlugins(plugins: List<Plugin>) {
    val byId = plugins.associateBy { it.id }
    require(byId.size == plugins.size) { "Duplicate plugin ID" }
    val keys = byId.keys.associateWith { ModuleKey<AutoCloseable>(it) }
    for (plugin in plugins) {
        require(plugin.apiVersion > 0) { "Invalid plugin version: ${plugin.id}" }
        val versions = plugin.minimumVersions
        val dependencies = (plugin.requires + versions.keys).sorted().map { id ->
            val dependency = requireNotNull(byId[id]) { "Missing plugin: $id" }
            val minimum = versions[id] ?: 1
            require(minimum > 0 && dependency.apiVersion >= minimum) {
                "Plugin ${plugin.id} requires $id API >= $minimum"
            }
            keys.getValue(id)
        }
        provide(keys.getValue(plugin.id), *dependencies.toTypedArray(), close = { it.close() }) {
            plugin.start()
        }
    }
}
