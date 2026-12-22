package io.kotandem.example.engineering.backend.bootstrap

import io.kotandem.example.engineering.core.logging.Event
import io.kotandem.example.engineering.core.logging.Log
import io.kotandem.example.engineering.monitoring.lifecycle.Monitoring
import io.kotandem.example.engineering.server.plugin.withPlugins

/** 组装服务与示例插件，使用同一日志出口，便于测试替换。 */
internal fun runBackend(log: Log) {
    withPlugins(listOf(Monitoring(log))) {
        log.emit(Event.READY)
    }
}

/** 执行一个完整生命周期后退出，供各平台做启动冒烟检查。 */
fun main() {
    // ponytail: 两个字段均来自封闭枚举或构建期白名单，增加自由文本前改用 JSON 编码器。
    runBackend { event ->
        println("""{"build_id":"$BUILD_ID","event":"${event.code}"}""")
    }
}
