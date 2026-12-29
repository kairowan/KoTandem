@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    io.ktor.utils.io.InternalAPI::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package io.kotandem.server.transport

import io.ktor.server.cio.HttpRequestHandler
import io.ktor.server.cio.backend.ServerIncomingConnection
import io.ktor.server.cio.backend.startServerConnectionPipeline
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.readAvailable
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.native.concurrent.ThreadLocal
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds

/** 连接级地址快照，避免每个 HTTP 请求重新查询远端地址。 */
internal class Endpoints(val local: String, val remote: String, val port: Int) :
    kotlin.coroutines.AbstractCoroutineContextElement(Endpoints) {
    /** 当前连接的端点键。 */
    companion object : CoroutineContext.Key<Endpoints>
}

/** 监听及套接字只由所属线程访问。跨线程仅允许唤醒。 */
internal interface SocketDriver {
    val capacity: Int
    fun createLoop(): SocketLoop = SocketLoop(this)
    fun open(): Int
    fun accept(): Int
    fun endpoints(id: Int): CoroutineContext
    fun waitForEvents(ms: Int, buffer: IntArray): Int
    fun wake()
    fun transfer(id: Int, data: CPointer<ByteVar>, size: Int, writing: Int): Int
    fun disconnect(id: Int)
    fun release()
}

/** 仅消费可完整处理的请求。返回 false 时调用方仍拥有原始帧，且尚未发生挂起。 */
internal interface DirectDriver : SocketDriver {
    fun readFrame(id: Int, buffer: ByteArray): Int
    // 仅读取成功后、下一次挂起前有效。0 回退，其余值为含正文在内的总帧长。
    val frameLength: Int
    suspend fun dispatchFrame(
        buffer: ByteArray,
        size: Int,
        length: Int,
        receive: suspend (ByteArray) -> Unit,
        send: suspend (ByteArray, Int) -> Unit,
    ): Boolean
}

@ThreadLocal
private var owner: SocketLoop? = null

/** 每个工作线程持有独立的任务队列、读写状态和解析缓冲区。 */
internal open class SocketLoop(private val driver: SocketDriver) : CoroutineDispatcher() {
    private val readScratch = ByteArray(4096)
    private val local = ArrayDeque<Runnable>()
    private val tasks = Channel<Runnable>(Channel.UNLIMITED)
    private val sleeping = AtomicBoolean(false)
    private val connections = mutableMapOf<Int, ProbeSocket>()
    private var ticket = 0
    private val reads = mutableMapOf<Int, CancellableContinuation<Unit>>()

    protected suspend fun waitForRead(register: (Int) -> Unit) {
        check(owner === this)
        do {
            ticket = if (ticket == 0x3fffffff) 1 else ticket + 1
        } while (ticket in reads)
        val key = ticket
        register(key)
        try {
            suspendCancellableCoroutine<Unit> { reads[key] = it }
        } finally {
            reads.remove(key)
        }
    }

    private val root = Job()
    private val clients = CoroutineScope(root + this)

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (owner === this) {
            local.addLast(block)
        } else {
            check(tasks.trySend(block).isSuccess)
            wakeIfSleeping()
        }
    }

    private fun wakeIfSleeping() {
        if (sleeping.compareAndSet(true, false)) driver.wake()
    }

    private val stopping = CompletableDeferred<Long>()

    fun stop(graceMillis: Long = 0) {
        stopping.complete(graceMillis)
        wakeIfSleeping()
    }

    fun run(ready: (Int) -> Unit, handler: HttpRequestHandler) {
        try {
            owner = this
            val port = driver.open()
            check(port > 0) { "Cannot open HTTP listener" }
            val events = IntArray(64)
            ready(port)
            var nextSweep = TimeSource.Monotonic.markNow()
            var backlog = false
            var retryAccept: kotlin.time.TimeMark? = null
            var drainUntil: kotlin.time.TimeMark? = null
            while (root.isActive) {
                if (stopping.isCompleted) {
                    if (connections.isEmpty()) break
                    val end = drainUntil ?: (TimeSource.Monotonic.markNow() + runBlocking { stopping.await() }.milliseconds)
                    drainUntil = end
                    if (end.hasPassedNow()) break
                }
                if (driver is DirectDriver && nextSweep.hasPassedNow()) {
                    for (socket in connections.values) socket.checkIdle()
                    nextSweep = TimeSource.Monotonic.markNow() + 100.milliseconds
                }
                // 每批限制连续恢复次数，让其他连接有机会读写。
                var count = 0
                while (count < 64) {
                    // 两个队列都有积压时轮流恢复，限制数据库结果在本地任务之后的排队时间。
                    val task = if (count % 2 == 0) {
                        tasks.tryReceive().getOrNull() ?: local.removeFirstOrNull()
                    } else {
                        local.removeFirstOrNull() ?: tasks.tryReceive().getOrNull()
                    }
                    if (task == null) break
                    task.run()
                    count++
                    // 正在等待数据库的连接仍占用池名额。繁忙时提前检查就绪事件，空闲时照常休眠。
                    if (count >= 8 && reads.isNotEmpty()) break
                }
                // 先登记休眠再复查队列，覆盖最后一次取空和进入系统调用之间的跨线程投递。
                var timeout = 0
                if (count < 64 && local.isEmpty()) {
                    sleeping.store(true)
                    val late = tasks.tryReceive().getOrNull()
                    if (late != null) {
                        sleeping.store(false)
                        late.run()
                    } else {
                        timeout = 25
                    }
                }
                val size = driver.waitForEvents(if (backlog) 0 else timeout, events)
                sleeping.store(false)
                check(size >= 0) { "Readiness queue failed" }
                var pendingAccept = backlog || retryAccept?.hasPassedNow() == true
                for (i in 0 until size) {
                    val event = events[i]
                    if (event < 0) reads.remove(-event)?.resume(Unit)
                    else if (event == 1) pendingAccept = true
                    else connections[(event shr 2) - 1]?.resume(event and 3)
                }
                // 本批事件处理完之前不接收新连接，防止文件描述符复用后误投递。
                // 边缘触发监听器必须排至 EAGAIN。每轮最多接收 64 个连接，避免挤占已连接请求。
                backlog = false
                if (pendingAccept && !stopping.isCompleted && retryAccept?.hasPassedNow() != false) {
                    retryAccept = null
                    for (i in 1..64) {
                        val id = driver.accept()
                        if (id == -1) break
                        if (id < 0) {
                            // 文件描述符耗尽时延后重试，避免空转，也不依赖下一次监听事件。
                            retryAccept = TimeSource.Monotonic.markNow() + 50.milliseconds
                            break
                        }
                        accept(id, handler)
                        backlog = i == 64
                    }
                }
            }
        } finally {
            root.invokeOnCompletion { tasks.close() }
            root.cancel()
            runBlocking {
                while (!root.isCompleted) {
                    val task = local.removeFirstOrNull() ?: tasks.receiveCatching().getOrNull() ?: break
                    task.run()
                }
            }
            connections.keys.forEach { driver.disconnect(it) }
            owner = null
        }
    }

    private fun accept(fd: Int, handler: HttpRequestHandler) {
        if (connections.size >= driver.capacity) {
            driver.disconnect(fd)
            return
        }
        val socket = ProbeSocket(fd, driver)
        connections[fd] = socket
        clients.launch {
            try {
                kotlinx.coroutines.withContext(driver.endpoints(fd)) { socket.serve(handler, readScratch) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // 解析失败或对端断开时只关闭本连接，不能将请求数据写入日志。
            } finally {
                connections.remove(fd)
                driver.disconnect(fd)
            }
        }
    }
}

/** 一个读者、一个写者各自等待就绪，通道背压只暂停本连接。 */
private class ProbeSocket(private val fd: Int, private val driver: SocketDriver) {
    private var reader: CancellableContinuation<Unit>? = null
    private var writer: CancellableContinuation<Unit>? = null

    private var active: Job? = null
    private var idle = TimeSource.Monotonic.markNow()

    fun checkIdle() {
        if (reader != null && active != null && idle.hasPassedNow()) active?.cancel()
    }

    fun resume(events: Int) {
        if (events == 0) active?.cancel()
        if (events == 0 || events and 1 != 0) reader?.let {
            reader = null
            it.resume(Unit)
        }
        if (events == 0 || events and 2 != 0) writer?.let {
            writer = null
            it.resume(Unit)
        }
    }

    // 读写循环持续到 EAGAIN 才挂起。登记、恢复与关闭都在同一事件线程，取消后不复用连接。
    private suspend fun await(writing: Boolean) = suspendCancellableCoroutine<Unit> {
        if (writing) writer = it else reader = it
    }

    private var remaining = 0

    // 只消费已声明的正文。等待或被取消时不持有线程共用缓冲区。
    private suspend fun receiveBody(body: ByteArray) {
        while (remaining > 0) {
            val n = body.usePinned { driver.transfer(fd, it.addressOf(body.size - remaining), remaining, 0) }
            if (n == -2) {
                idle = TimeSource.Monotonic.markNow() + 10.seconds
                try {
                    await(false)
                } finally {
                    reader = null
                }
            } else {
                check(n > 0)
                remaining -= n
            }
        }
    }

    private suspend fun sendShared(bytes: ByteArray, length: Int) {
        var buffer = bytes
        var end = length
        var offset = 0
        while (offset < end) {
            val sent = buffer.usePinned { driver.transfer(fd, it.addressOf(offset), end - offset, 1) }
            if (sent == -2) {
                // 首次遇到背压时才复制剩余字节，挂起后同线程其他连接可以复用暂存区。
                if (buffer === bytes) {
                    buffer = bytes.copyOfRange(offset, end)
                    end -= offset
                    offset = 0
                }
                await(true)
            } else {
                check(sent > 0)
                offset += sent
            }
        }
    }

    suspend fun serve(handler: HttpRequestHandler, readScratch: ByteArray) = coroutineScope {
        var prefix = 0
        if (driver is DirectDriver) {
            active = coroutineContext[Job]
            val send = ::sendShared
            val receive = ::receiveBody
            while (true) {
                ensureActive()
                val n = driver.readFrame(fd, readScratch)
                if (n == -2) {
                    idle = TimeSource.Monotonic.markNow() + 10.seconds
                    await(false)
                } else if (n <= 0) {
                    return@coroutineScope
                } else {
                    val length = driver.frameLength
                    remaining = length - n
                    if (length !in n..readScratch.size || !driver.dispatchFrame(readScratch, n, length, receive, send)) {
                        active = null
                        prefix = n
                        break
                    }
                    // 鉴权等提前拒绝时尚未调用正文读取器，不能把剩余正文当作下一条请求。
                    if (remaining > 0) withTimeout(10.seconds) { receiveBody(ByteArray(remaining)) }
                }
            }
        }
        val input = ByteChannel(true)
        if (prefix > 0) {
            input.writeBuffer.write(readScratch, 0, prefix)
            input.flush()
        }
        val output = ByteChannel(true)
        val disconnected = CompletableDeferred<Unit>()
        val pipeline = startServerConnectionPipeline(
            ServerIncomingConnection(input, output, null, null), 10.seconds,
        ) { request ->
            // SSE 在心跳之间没有写入，等待写失败才回收会耗尽同一用户的订阅额度。
            // 普通请求允许客户端半关闭后继续读响应。WebSocket 由升级管线转发 EOF。
            val onDisconnect = if (request.uri.startsWith("/events/")) {
                val stream = checkNotNull(coroutineContext[Job])
                disconnected.invokeOnCompletion { stream.cancel() }
            } else null
            try {
                handler(request)
            } finally {
                onDisconnect?.dispose()
            }
        }
        val reading = launch {
            try {
                while (true) {
                    ensureActive()
                    val n = readScratch.usePinned { driver.transfer(fd, it.addressOf(0), readScratch.size, 0) }
                    when {
                        n == -2 -> await(false)
                        n <= 0 -> break
                        else -> {
                            // 同一事件线程上，先同步复制到本连接，再允许 flush 挂起和复用暂存区。
                            input.writeBuffer.write(readScratch, 0, n)
                            input.flush()
                        }
                    }
                }
            } finally {
                disconnected.complete(Unit)
                input.close()
            }
        }
        try {
            val buffer = ByteArray(4096)
            while (true) {
                val n = output.readAvailable(buffer)
                if (n < 0) break
                var offset = 0
                while (offset < n) {
                    ensureActive()
                    val sent = buffer.usePinned { driver.transfer(fd, it.addressOf(offset), n - offset, 1) }
                    if (sent == -2) await(true) else {
                        check(sent > 0)
                        offset += sent
                    }
                }
            }
        } finally {
            reading.cancel()
            pipeline.cancel()
        }
    }
}
