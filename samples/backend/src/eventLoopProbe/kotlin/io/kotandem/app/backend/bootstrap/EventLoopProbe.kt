@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, io.ktor.utils.io.InternalAPI::class)

package io.kotandem.app.backend.bootstrap

import io.kotandem.app.backend.bootstrap.probe.pr_accept
import io.kotandem.app.backend.bootstrap.probe.pr_cleanup
import io.kotandem.app.backend.bootstrap.probe.pr_open
import io.kotandem.app.backend.bootstrap.probe.pr_transfer
import io.kotandem.app.backend.bootstrap.probe.pr_wait
import io.kotandem.app.backend.bootstrap.probe.pr_wake
import io.kotandem.server.transport.EngineOverride
import io.kotandem.server.transport.SocketDriver
import io.kotandem.server.transport.SocketEngineFactory
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.newFixedThreadPoolContext

/** 仅替换回环 HTTP 引擎，沿用正式入口的模块、身份、路由、监控和停机流程。 */
@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
fun eventLoopMain(args: Array<String>) {
    var workers: AutoCloseable? = null
    try {
        runBackend(args, EngineOverride(SocketEngineFactory({ host, port ->
            require(host == "127.0.0.1" && port == 0)
            listOf(ProbeDriver)
        }, probe = true))) { capacity ->
            // 网络线程不等待数据库。只为 PostgreSQL 建池，线程数不超过实际连接数和四线程预算。
            newFixedThreadPoolContext(minOf(capacity, 4), "profile-worker").also { workers = it }
        }
    } finally {
        workers?.close()
    }
}

/**
 * Project Name: KoTandem
 * Class Name: ProbeDriver
 * Description: 仅为旧回环探针提供单线程 POSIX 驱动。
 */
internal object ProbeDriver : SocketDriver {
    override val capacity = 32
    override fun open() = pr_open()
    override fun accept() = pr_accept()
    override fun endpoints(id: Int) = kotlin.coroutines.EmptyCoroutineContext
    override fun waitForEvents(ms: Int, buffer: IntArray) = buffer.usePinned {
        pr_wait(ms, it.addressOf(0), buffer.size)
    }
    override fun wake() = pr_wake()
    override fun transfer(id: Int, data: CPointer<ByteVar>, size: Int, writing: Int) = pr_transfer(id, data, size, writing)
    override fun disconnect(id: Int) { platform.posix.close(id) }
    override fun release() = pr_cleanup()
}
