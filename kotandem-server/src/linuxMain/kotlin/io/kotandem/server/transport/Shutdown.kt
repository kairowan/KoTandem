package io.kotandem.server.transport

import io.kotandem.server.transport.signals.install_stop_signals
import io.kotandem.server.transport.signals.restore_stop_signals
import io.kotandem.server.transport.signals.stop_requested
import kotlinx.cinterop.ExperimentalForeignApi

// Ktor 在启动时安装同步停机回调，Linux 上该回调可能阻塞主线程的事件循环。
@OptIn(ExperimentalForeignApi::class)
internal actual fun installShutdownSignals(): ShutdownSignals? {
    check(install_stop_signals() == 0) { "Cannot install shutdown signals" }
    return ShutdownSignals({ stop_requested() != 0 }, { restore_stop_signals() })
}
