package io.kotandem.example.engineering.server.plugin

/**
 * Project Name: KoTandem
 * Class Name: Plugin
 * Description: 约定应用级扩展的启动和资源移交方式。
 *
 * 启动失败时插件自行清理尚未交付的资源，成功后由入口负责关闭。
 */
interface Plugin {
    /** 在同一应用内唯一且非空白的稳定标识。 */
    val id: String

    /** 启动成功后返回由入口逆序关闭的资源句柄。 */
    fun start(): AutoCloseable
}

/**
 * 在插件存活期间执行 [serve]，按启动逆序关闭所有已启动的插件。
 * 关闭异常附加到原始错误，保留启动或业务失败的原因。
 * @throws IllegalArgumentException 插件标识重复或为空时，任何插件启动前即失败。
 */
fun withPlugins(plugins: List<Plugin>, serve: () -> Unit) {
    val ids = mutableSetOf<String>()
    for (plugin in plugins) {
        require(plugin.id.isNotBlank() && ids.add(plugin.id)) { "Invalid or duplicate plugin ID" }
    }
    val started = mutableListOf<AutoCloseable>()
    var failure: Throwable? = null
    try {
        for (plugin in plugins) started.add(plugin.start())
        serve()
    } catch (error: Throwable) {
        failure = error
    } finally {
        for (resource in started.asReversed()) {
            try {
                resource.close()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
    }
    failure?.let { throw it }
}
