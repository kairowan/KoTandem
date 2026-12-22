package io.kotandem.test.server

import io.kotandem.core.lifecycle.Plugin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Project Name: KoTandem
 * Class Name: RecordingPlugin
 * Description: 记录启动与关闭回调的测试插件，用于断言插件生命周期和资源释放。
 */
class RecordingPlugin(override val id: String = "recording") : Plugin {
    private val state = MutableStateFlow<List<String>>(emptyList())

    /** 按发生顺序记录 `start` 与 `close`。 */
    val events: StateFlow<List<String>> get() = state

    override fun start(): AutoCloseable {
        state.update { it + "start" }
        return AutoCloseable { state.update { events -> events + "close" } }
    }
}
