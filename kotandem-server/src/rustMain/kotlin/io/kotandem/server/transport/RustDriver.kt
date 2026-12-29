@file:OptIn(io.ktor.utils.io.InternalAPI::class, kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.kotandem.server.transport

import io.kotandem.server.transport.ffi.kt_accept
import io.kotandem.server.transport.ffi.kt_disconnect
import io.kotandem.server.transport.ffi.kt_endpoint
import io.kotandem.server.transport.ffi.kt_headers
import io.kotandem.server.transport.ffi.kt_listen
import io.kotandem.server.transport.ffi.kt_notify
import io.kotandem.server.transport.ffi.kt_poll
import io.kotandem.server.transport.ffi.kt_port
import io.kotandem.server.transport.ffi.kt_read_rpc
import io.kotandem.server.transport.ffi.kt_release
import io.kotandem.server.transport.ffi.kt_split
import io.kotandem.server.transport.ffi.kt_transfer
import io.kotandem.server.transport.ffi.kt_waker
import kotlinx.coroutines.Job
import kotlin.concurrent.atomics.AtomicInt
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pin
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** 为一次启动绑定工作线程数与监听器生命周期。 */
internal fun rustEngine(lifecycle: Job, workers: Int): EngineOverride {
    require(workers in 1..4)
    lateinit var rpc: DirectRpc
    val factory = SocketEngineFactory({ host, port -> listen(host, port, rpc, workers) }, lifecycle = lifecycle)
    return EngineOverride(factory) { rpc = it }
}

private fun listen(host: String, port: Int, rpc: DirectRpc, workers: Int): List<SocketDriver> {
    val first = checkNotNull(kt_listen(if (host == "localhost") "127.0.0.1" else host, port)) {
        "Rust listener could not bind the configured address"
    }
    // 各事件队列独立限流，线程数变化时保留原有的进程总连接预算。
    fun capacity(index: Int) = 2048 / workers + if (index < 2048 % workers) 1 else 0
    val drivers = mutableListOf(RustDriver(first, rpc, capacity(0)))
    try {
        for (index in 1 until workers) {
            drivers.add(RustDriver(checkNotNull(kt_split(first)), rpc, capacity(index)))
        }
        return drivers
    } catch (error: Throwable) {
        drivers.forEach { it.release() }
        throw error
    }
}

/**
 * Project Name: KoTandem
 * Class Name: RustDriver
 * Description: 将线程独占的 Rust 就绪队列和连接令牌接入共享的 HTTP 请求管线。
 */
private class RustDriver(
    private val reactor: COpaquePointer,
    private val rpc: DirectRpc,
    override val capacity: Int,
) : DirectDriver {
    override fun createLoop(): SocketLoop = rustLoop(this, reactor)

    private val offsets = IntArray(8)
    private val pinnedOffsets = offsets.pin()
    private val output = ByteArray(4096)

    override fun readFrame(id: Int, buffer: ByteArray): Int = buffer.usePinned { input ->
        kt_read_rpc(reactor, id, input.addressOf(0), buffer.size, pinnedOffsets.addressOf(0))
    }

    override val frameLength: Int get() = offsets[7]

    override suspend fun dispatchFrame(
        buffer: ByteArray,
        size: Int,
        length: Int,
        receive: suspend (ByteArray) -> Unit,
        send: suspend (ByteArray, Int) -> Unit,
    ): Boolean {
        // Rust 验证 UTF-8 与帧长度，挂起之前把线程共用缓冲中的字段转成请求独有的不可变值。
        fun part(index: Int) = buffer.decodeToString(offsets[index], offsets[index] + offsets[index + 1])
        val key = if (offsets[5] == 0) null else part(4)
        val start = offsets[6]
        val input: suspend () -> String? = if (length == size) {
            val text = buffer.decodeToString(start, size)
            suspend { text }
        } else {
            // 先走正式准入。即使业务被调度到池线程，也只能由原事件线程补读正文。
            val loop = checkNotNull(currentCoroutineContext()[ContinuationInterceptor])
            val body = ByteArray(length - start)
            buffer.copyInto(body, startIndex = start, endIndex = size)
            suspend {
                withContext(loop) { receive(body) }
                try {
                    body.decodeToString(throwOnInvalidSequence = true)
                } catch (_: CharacterCodingException) {
                    null
                }
            }
        }
        return rpc.dispatch(part(0), part(2), key, input, length - start) {
                status, request, trace, replay, vary, json ->
            // 在同一个线程缓冲区尾部放入 ASCII 字段，Rust 只向前缀写入响应头。
            val tail = output.size - trace.length
            val middle = tail - request.length
            val statusStart = middle - status.length
            check(statusStart > 0)
            writeAscii(status, statusStart)
            writeAscii(request, middle)
            writeAscii(trace, tail)
            val ascii = json.length <= output.size && json.all { it.code < 128 }
            val body = if (ascii) null else json.encodeToByteArray()
            val bytes = body?.size ?: json.length
            val header = output.usePinned {
                kt_headers(it.addressOf(0), output.size, status.length, request.length, trace.length,
                    if (replay) 1 else 0, if (vary) 1 else 0, bytes)
            }
            check(header > 0)
            if (bytes <= output.size - header) {
                if (body == null) writeAscii(json, header) else body.copyInto(output, header)
                send(output, header + bytes)
            } else {
                send(output, header)
                send(body ?: json.encodeToByteArray(), bytes)
            }
        }
    }

    private fun writeAscii(value: String, offset: Int) {
        for (i in value.indices) {
            val code = value[i].code
            check(code < 128)
            output[offset + i] = code.toByte()
        }
    }

    private val waker = kt_waker(reactor)
    override fun open() = kt_port(reactor)
    override fun accept() = kt_accept(reactor)
    override fun waitForEvents(ms: Int, buffer: IntArray) = buffer.usePinned {
        kt_poll(reactor, ms, it.addressOf(0), buffer.size)
    }
    // 工作线程退出后，其他线程上已经开始的唤醒仍须持有独立引用。
    private val references = AtomicInt(1)

    override fun wake() {
        while (true) {
            val count = references.load()
            if (count == 0) return
            if (references.compareAndSet(count, count + 1)) break
        }
        try {
            kt_notify(waker)
        } finally {
            release()
        }
    }

    override fun transfer(id: Int, data: CPointer<ByteVar>, size: Int, writing: Int) =
        kt_transfer(reactor, id, data, size, writing)
    override fun disconnect(id: Int) = kt_disconnect(reactor, id)
    override fun release() {
        if (references.fetchAndAdd(-1) == 1) {
            pinnedOffsets.unpin()
            kt_release(reactor)
        }
    }

    override fun endpoints(id: Int) = memScoped {
        val address = allocArray<ByteVar>(64)
        check(kt_endpoint(reactor, id, 0, address, 64) > 0)
        val local = address.toKString()
        val port = kt_endpoint(reactor, id, 1, address, 64)
        check(port > 0)
        Endpoints(local, address.toKString(), port)
    }
}
