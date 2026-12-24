package io.kotandem.cache.redis.store

import io.kotandem.cache.policy.CacheInvalidationChannel
import io.kotandem.cache.policy.CacheInvalidationSubscription
import io.kotandem.cache.store.CacheUnavailable
import io.kotandem.core.context.requestContextOrNull
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.SocketAddress
import io.ktor.network.sockets.UnixSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private const val INVALIDATION_PAYLOAD_VERSION = 1
private const val INVALIDATION_LENGTH_BYTES = 4
private const val INVALIDATION_MAX_KEYS = 4096
private const val MAX_INVALIDATION_FRAME_BYTES = 1 shl 20
private const val REDIS_SUBSCRIPTION_RETRY_MILLIS = 500L

/**
 * Project Name: KoTandem
 * Class Name: RedisInvalidationChannel
 * Description: 用独立 Redis 连接实现缓存失效通知的 PUBLISH/SUBSCRIBE 通道，不占用 CacheStore 连接池。
 *
 * 发布按需建立短连接，订阅由后台协程独占一条连接并在断开后重连；[close] 取消所有订阅并释放选择器。
 * 通道名由命名空间派生，载荷只包含键名，任何键和值都不写入日志。
 * 多个实例共享同一 Redis 与命名空间即可互相收到失效通知。
 */
class RedisInvalidationChannel private constructor(
    private val address: SocketAddress,
    namespace: String,
    private val password: String?,
    private val database: Int,
) : CacheInvalidationChannel, AutoCloseable {
    constructor(
        socketPath: String,
        namespace: String,
        password: String? = null,
        database: Int = 0,
    ) : this(
        UnixSocketAddress(socketPath.also {
            require(it.startsWith('/') && '\u0000' !in it && it.encodeToByteArray().size <= 103)
        }),
        namespace,
        password,
        database,
    )

    constructor(
        host: String,
        port: Int,
        namespace: String,
        password: String? = null,
        database: Int = 0,
    ) : this(
        InetSocketAddress(host.also { require(it.isNotBlank() && port in 1..65535) }, port),
        namespace,
        password,
        database,
    )

    init {
        require(namespace.matches(Regex("[a-z0-9_-]{1,48}")))
        require(database >= 0 && (password == null || password.isNotEmpty()))
    }

    private val channelName = "kotandem:$namespace:v1:invalidate"
    private val selector = SelectorManager(Dispatchers.IO)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var closed = false

    override suspend fun publish(keys: List<String>) {
        if (keys.isEmpty()) return
        check(!closed) { "Redis invalidation channel closed" }
        val payload = encodeInvalidationKeys(keys)
        try {
            withTimeout(redisCommandTimeoutMillis(requestContextOrNull()?.deadline)) {
                val socket = aSocket(selector).tcp().connect(address)
                try {
                    val input = socket.openReadChannel()
                    val output = socket.openWriteChannel()
                    authenticate(input, output)
                    output.writeInvalidationCommand("PUBLISH", channelName, payload)
                    check(readInvalidationLine(input).startsWith(':'))
                } finally {
                    socket.close()
                }
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw CacheUnavailable()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            throw CacheUnavailable()
        }
    }

    override suspend fun subscribe(onInvalidated: suspend (List<String>) -> Unit): CacheInvalidationSubscription {
        check(!closed) { "Redis invalidation channel closed" }
        val job = scope.launch { listen(onInvalidated) }
        return CacheInvalidationSubscription { job.cancel() }
    }

    override fun close() {
        closed = true
        try {
            scope.cancel()
        } finally {
            selector.close()
        }
    }

    private suspend fun listen(onInvalidated: suspend (List<String>) -> Unit) {
        while (currentCoroutineContext().isActive) {
            var socket: Socket? = null
            try {
                val input = withTimeout(REDIS_COMMAND_TIMEOUT_MILLIS) {
                    val connected = aSocket(selector).tcp().connect(address)
                    socket = connected
                    val channelInput = connected.openReadChannel()
                    val output = connected.openWriteChannel()
                    authenticate(channelInput, output)
                    output.writeInvalidationCommand("SUBSCRIBE", channelName)
                    channelInput
                }
                while (true) {
                    val frame = readInvalidationValue(input) as? List<*> ?: continue
                    val type = (frame.getOrNull(0) as? ByteArray)?.decodeToString() ?: continue
                    if (type == "message") {
                        val payload = frame.getOrNull(2) as? ByteArray ?: continue
                        val keys = decodeInvalidationKeys(payload) ?: continue
                        if (keys.isNotEmpty()) onInvalidated(keys)
                    }
                }
            } catch (cancel: CancellationException) {
                currentCoroutineContext().ensureActive()
                // 建连或等待确认超时但协程仍活动：按连接失败处理并重连。
            } catch (_: Exception) {
                // 订阅连接失败只重连，不把键或原始错误写入日志。
            } finally {
                socket?.close()
            }
            delay(REDIS_SUBSCRIPTION_RETRY_MILLIS)
        }
    }

    private suspend fun authenticate(input: ByteReadChannel, output: ByteWriteChannel) {
        if (password != null) {
            output.writeInvalidationCommand("AUTH", password)
            check(readInvalidationLine(input) == "+OK")
        }
        if (database != 0) {
            output.writeInvalidationCommand("SELECT", database.toString())
            check(readInvalidationLine(input) == "+OK")
        }
    }
}

/** 把键名列表编码为带版本的长度前缀二进制载荷，保留键的原始字节。 */
internal fun encodeInvalidationKeys(keys: List<String>): ByteArray {
    var size = 1
    val encodedKeys = ArrayList<ByteArray>(keys.size)
    for (key in keys) {
        val bytes = key.encodeToByteArray()
        val length = ByteArray(INVALIDATION_LENGTH_BYTES)
        writeInvalidationIntBe(length, 0, bytes.size)
        encodedKeys += length
        encodedKeys += bytes
        size += INVALIDATION_LENGTH_BYTES + bytes.size
    }
    val payload = ByteArray(size)
    payload[0] = INVALIDATION_PAYLOAD_VERSION.toByte()
    var offset = 1
    for (part in encodedKeys) {
        part.copyInto(payload, destinationOffset = offset)
        offset += part.size
    }
    return payload
}

/** 解码长度前缀失效载荷；版本、长度或 UTF-8 无效时返回 null。 */
internal fun decodeInvalidationKeys(payload: ByteArray): List<String>? {
    if (payload.isEmpty() || payload[0].toInt() != INVALIDATION_PAYLOAD_VERSION) return null
    val keys = ArrayList<String>()
    var offset = 1
    while (offset < payload.size) {
        if (keys.size >= INVALIDATION_MAX_KEYS) return null
        if (offset + INVALIDATION_LENGTH_BYTES > payload.size) return null
        val length = readInvalidationIntBe(payload, offset)
        offset += INVALIDATION_LENGTH_BYTES
        if (length < 0 || length > payload.size - offset) return null
        val key = try {
            payload.decodeToString(
                startIndex = offset,
                endIndex = offset + length,
                throwOnInvalidSequence = true,
            )
        } catch (_: Exception) {
            return null
        }
        keys += key
        offset += length
    }
    return keys
}

private fun writeInvalidationIntBe(target: ByteArray, offset: Int, value: Int) {
    target[offset] = (value ushr 24).toByte()
    target[offset + 1] = (value ushr 16).toByte()
    target[offset + 2] = (value ushr 8).toByte()
    target[offset + 3] = value.toByte()
}

private fun readInvalidationIntBe(source: ByteArray, offset: Int): Int =
    ((source[offset].toInt() and 0xff) shl 24) or
        ((source[offset + 1].toInt() and 0xff) shl 16) or
        ((source[offset + 2].toInt() and 0xff) shl 8) or
        (source[offset + 3].toInt() and 0xff)

private suspend fun ByteWriteChannel.writeInvalidationCommand(vararg args: Any) {
    writeFully(encodeRespCommand(*args))
    flush()
}

private suspend fun readInvalidationLine(input: ByteReadChannel): String {
    val line = StringBuilder()
    while (line.length < 32) {
        val code = input.readByte().toInt()
        if (code == 13) {
            check(input.readByte().toInt() == 10)
            return line.toString()
        }
        check(code in 32..126)
        line.append(code.toChar())
    }
    throw CacheUnavailable()
}

private suspend fun readInvalidationValue(input: ByteReadChannel): Any? {
    val line = readInvalidationLine(input)
    if (line.isEmpty()) throw CacheUnavailable()
    return when (line[0]) {
        '+' -> line.substring(1)
        '-' -> throw CacheUnavailable()
        ':' -> line.substring(1).toLongOrNull() ?: throw CacheUnavailable()
        '$' -> {
            val size = line.substring(1).toIntOrNull() ?: throw CacheUnavailable()
            if (size == -1) {
                null
            } else {
                check(size in 0..MAX_INVALIDATION_FRAME_BYTES)
                val data = ByteArray(size)
                input.readFully(data)
                check(input.readByte().toInt() == 13 && input.readByte().toInt() == 10)
                data
            }
        }
        '*' -> {
            val count = line.substring(1).toIntOrNull() ?: throw CacheUnavailable()
            check(count in 0..16)
            val items = ArrayList<Any?>(count)
            for (index in 0 until count) items += readInvalidationValue(input)
            items
        }
        else -> throw CacheUnavailable()
    }
}
