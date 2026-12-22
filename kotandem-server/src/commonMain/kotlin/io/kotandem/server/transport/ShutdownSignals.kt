package io.kotandem.server.transport

/**
 * Project Name: KoTandem
 * Class Name: ShutdownSignals
 * Description: 在协程内检查进程停机请求，等待引擎排空后再恢复信号处理器。
 */
internal class ShutdownSignals(val requested: () -> Boolean, val restore: () -> Unit)

internal expect fun installShutdownSignals(): ShutdownSignals?
