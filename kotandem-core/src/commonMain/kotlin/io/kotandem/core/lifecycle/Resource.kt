package io.kotandem.core.lifecycle

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 统一的挂起资源生命周期；关闭应幂等，默认启动无操作。 */
interface Resource {
    /** 启动资源，默认无操作。失败时必须自行回收已取得的部分资源，再向调用方抛出异常。 */
    suspend fun start() {}

    /** 释放资源。实现应幂等，重复关闭不得再次释放底层句柄。 */
    suspend fun close()
}

/** 将阻塞式 [AutoCloseable] 适配为资源，底层关闭最多执行一次。 */
private class AutoCloseableResource(private val closeable: AutoCloseable) : Resource {
    private val lock = Mutex()
    private var closed = false

    override suspend fun close() {
        lock.withLock {
            if (closed) return@withLock
            closed = true
            closeable.close()
        }
    }
}

/** 将插件适配为资源：启动插件并持有其关闭句柄，关闭句柄最多释放一次。 */
private class PluginResource(private val plugin: Plugin) : Resource {
    private val lock = Mutex()
    private var handle: AutoCloseable? = null
    private var closed = false

    override suspend fun start() {
        lock.withLock { check(!closed && handle == null) { "Resource already started" } }
        val started = plugin.start()
        val closeNow = lock.withLock {
            if (closed) true else {
                handle = started
                false
            }
        }
        if (closeNow) started.close()
    }

    override suspend fun close() {
        val current = lock.withLock {
            closed = true
            val value = handle
            handle = null
            value
        }
        current?.close()
    }
}

/** 由挂起 lambda 实现的资源，关闭动作最多执行一次。 */
private class LambdaResource(
    private val startAction: suspend () -> Unit,
    private val closeAction: suspend () -> Unit,
) : Resource {
    private val lock = Mutex()
    private var closed = false

    override suspend fun start() = startAction()

    override suspend fun close() {
        val closeNow = lock.withLock {
            if (closed) false else {
                closed = true
                true
            }
        }
        if (closeNow) closeAction()
    }
}

/** 适配阻塞式 [AutoCloseable] 为资源；启动无操作，重复关闭只调用一次底层关闭。 */
fun AutoCloseable.asResource(): Resource = AutoCloseableResource(this)

/** 把现有 [Plugin] 适配为资源，便于与其它资源共用同一顺序、取消和关闭超时语义。 */
fun Plugin.asResource(): Resource = PluginResource(this)

/** 由启动与关闭动作创建资源；[start] 默认为无操作，关闭动作在生命周期内最多执行一次。 */
fun resource(
    start: suspend () -> Unit = {},
    close: suspend () -> Unit,
): Resource = LambdaResource(start, close)
