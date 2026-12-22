package io.kotandem.example.engineering.monitoring.lifecycle

import io.kotandem.example.engineering.core.logging.Event
import io.kotandem.example.engineering.core.logging.Log
import io.kotandem.example.engineering.server.plugin.Plugin

/**
 * Project Name: KoTandem
 * Class Name: Monitoring
 * Description: 记录插件启动和关闭事件。日志出口由调用方持有，插件不关闭它。
 */
class Monitoring(private val log: Log) : Plugin {
    override val id = "monitoring"

    override fun start(): AutoCloseable {
        log.emit(Event.STARTED)
        return AutoCloseable { log.emit(Event.STOPPED) }
    }
}
