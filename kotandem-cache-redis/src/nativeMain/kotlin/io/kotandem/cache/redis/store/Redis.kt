package io.kotandem.cache.redis.store

import io.kotandem.cache.policy.WindowCounter
import io.kotandem.cache.policy.WindowPolicy
import io.kotandem.cache.store.CacheStore
import io.kotandem.cache.store.CacheUnavailable
import io.kotandem.cache.store.CacheWrite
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout

private const val DEFAULT_MAX_CONNECTIONS = 8
private const val MAX_VALUE_BYTES = 65536

// 一个窗口只对应一个有期限的哈希，额度检查和计数更新不与其他请求交错。
private val acquireScript = """
    local total = tonumber(redis.call('HGET', KEYS[1], 'total') or '0')
    local used = tonumber(redis.call('HGET', KEYS[1], ARGV[1]) or '0')
    if total >= tonumber(ARGV[2]) or used >= tonumber(ARGV[3]) then return 0 end
    redis.call('HINCRBY', KEYS[1], 'total', 1)
    redis.call('HINCRBY', KEYS[1], ARGV[1], 1)
    if total == 0 then redis.call('EXPIRE', KEYS[1], ARGV[4]) end
    return 1
""".trimIndent()

/**
 * Project Name: KoTandem
 * Class Name: Redis
 * Description: 通过 Unix 套接字或 TCP 连接访问独立命名空间的二进制缓存和共享限流窗口。
 *
 * 应用持有并关闭实例。默认最多复用 8 条连接，可通过构造参数调整；每条连接同时只执行一条命令。
 * 每次操作最多等待一秒，并在当前 RequestContext 有期限时进一步收紧；超时映射为 [CacheUnavailable]，外部取消原样传播。
 * 批量命令通过 pipeline 在一条连接上一次写出并完整读取响应，失败时不重放且连接不复用；批量不是事务，可能部分生效。
 * 缓存键最多 256 字节，值最多 64 KiB，命名空间必须在不同数据源间隔离。
 */
class Redis private constructor(
    private val address: SocketAddress,
    namespace: String,
    private val password: String?,
    private val database: Int,
    private val maxConnections: Int,
) : CacheStore, WindowCounter, AutoCloseable {
    constructor(
        socketPath: String,
        namespace: String,
        password: String? = null,
        database: Int = 0,
        maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
    ) :
        this(UnixSocketAddress(socketPath.also {
            require(it.startsWith('/') && '\u0000' !in it && it.encodeToByteArray().size <= 103)
        }), namespace, password, database, maxConnections)

    constructor(
        host: String,
        port: Int,
        namespace: String,
        password: String? = null,
        database: Int = 0,
        maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
    ) :
        this(
            InetSocketAddress(host.also { require(it.isNotBlank() && port in 1..65535) }, port),
            namespace,
            password,
            database,
            maxConnections,
        )

    init {
        require(namespace.matches(Regex("[a-z0-9_-]{1,48}")))
        require(database >= 0 && (password == null || password.isNotEmpty()))
        require(maxConnections > 0)
    }

    private val prefix = "kotandem:$namespace:v1:"
    private val selector = SelectorManager(Dispatchers.IO)
    private val slots = Semaphore(maxConnections)
    private val idle = Channel<Connection>(maxConnections, onUndeliveredElement = { it.socket.close() })

    /**
     * Project Name: KoTandem
     * Class Name: Connection
     * Description: 将套接字与其唯一的 RESP 读写通道一起借出，避免丢弃已缓冲的数据。
     */
    private class Connection(val socket: Socket) {
        val input = socket.openReadChannel()
        val output = socket.openWriteChannel()
    }

    private fun key(name: String): String {
        require(name.isNotEmpty() && name.encodeToByteArray().size <= 256)
        return "${prefix}cache:$name"
    }

    override suspend fun get(key: String): ByteArray? = command("GET", key(key)) { readBulk() }

    override suspend fun put(key: String, value: ByteArray, ttlSeconds: Int) {
        require(value.size <= MAX_VALUE_BYTES && ttlSeconds > 0)
        command("SET", key(key), value, "EX", ttlSeconds.toString()) { check(header() == "+OK") }
    }

    override suspend fun remove(key: String): Boolean = command("DEL", key(key)) { flag() }

    override suspend fun getAll(keys: List<String>): Map<String, ByteArray> {
        if (keys.isEmpty()) return emptyMap()
        val names = keys.map { key(it) }
        return exchange { connection ->
            connection.output.sendAll(names.map { listOf<Any>("GET", it) })
            val values = LinkedHashMap<String, ByteArray>()
            for (name in keys) {
                val value = connection.input.readBulk()
                if (value != null) values[name] = value
            }
            values
        }
    }

    override suspend fun applyAll(writes: List<CacheWrite>) {
        if (writes.isEmpty()) return
        val commands = ArrayList<List<Any>>(writes.size)
        for (write in writes) {
            when (write) {
                is CacheWrite.Put -> {
                    require(write.value.size <= MAX_VALUE_BYTES && write.ttlSeconds > 0)
                    commands += listOf("SET", key(write.key), write.value, "EX", write.ttlSeconds.toString())
                }
                is CacheWrite.Remove -> commands += listOf("DEL", key(write.key))
            }
        }
        exchange { connection ->
            connection.output.sendAll(commands)
            for (write in writes) {
                when (write) {
                    is CacheWrite.Put -> check(connection.input.header() == "+OK")
                    is CacheWrite.Remove -> connection.input.integer()
                }
            }
        }
    }

    override suspend fun acquire(subject: String, policy: WindowPolicy): Boolean {
        require(subject.isNotEmpty() && subject.encodeToByteArray().size <= 256)
        return command(
            "EVAL", acquireScript, "1", "${prefix}window", "subject:$subject",
            policy.total.toString(), policy.perSubject.toString(), policy.seconds.toString(),
        ) { flag() }
    }

    private suspend fun borrow(): Connection {
        while (true) {
            val cached = idle.tryReceive()
            check(!cached.isClosed)
            val connection = cached.getOrNull() ?: break
            if (!connection.input.isClosedForRead && !connection.output.isClosedForWrite) return connection
            connection.socket.close()
        }
        val socket = aSocket(selector).tcp().connect(address)
        try {
            val connection = Connection(socket)
            if (password != null) {
                connection.output.send("AUTH", password)
                check(connection.input.header() == "+OK")
            }
            if (database != 0) {
                connection.output.send("SELECT", database.toString())
                check(connection.input.header() == "+OK")
            }
            return connection
        } catch (error: Throwable) {
            socket.close()
            throw error
        }
    }

    private suspend fun commandTimeoutMillis(): Long =
        redisCommandTimeoutMillis(requestContextOrNull()?.deadline)

    private suspend fun <T> exchange(block: suspend (Connection) -> T): T {
        try {
            return withTimeout(commandTimeoutMillis()) {
                slots.withPermit {
                    val connection = borrow()
                    var reusable = false
                    try {
                        val result = block(connection)
                        currentCoroutineContext().ensureActive()
                        reusable = true
                        result
                    } finally {
                        // 只归还完整消费响应的连接，超时、取消和协议错误都可能留下半帧。
                        if (!reusable || idle.trySend(connection).isFailure) connection.socket.close()
                    }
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

    private suspend fun <T> command(vararg args: Any, read: suspend ByteReadChannel.() -> T): T =
        exchange { connection ->
            connection.output.send(*args)
            connection.input.read()
        }

    override fun close() {
        try {
            idle.cancel()
        } finally {
            selector.close()
        }
    }
}

private suspend fun ByteWriteChannel.send(vararg args: Any) {
    writeFully(encodeRespCommand(*args))
    flush()
}

private suspend fun ByteWriteChannel.sendAll(commands: List<List<Any>>) {
    writeFully(encodeRespCommands(commands))
    flush()
}

private suspend fun ByteReadChannel.readBulk(): ByteArray? {
    val header = header()
    if (header == "\$-1") return null
    check(header.startsWith('$'))
    val size = header.substring(1).toIntOrNull() ?: throw CacheUnavailable()
    check(size in 0..MAX_VALUE_BYTES)
    val data = ByteArray(size)
    readFully(data)
    check(readByte().toInt() == 13 && readByte().toInt() == 10)
    return data
}

private suspend fun ByteReadChannel.integer(): Long {
    val line = header()
    check(line.startsWith(':'))
    return line.substring(1).toLongOrNull() ?: throw CacheUnavailable()
}

private suspend fun ByteReadChannel.flag(): Boolean = when (header()) {
    ":1" -> true
    ":0" -> false
    else -> throw CacheUnavailable()
}

private suspend fun ByteReadChannel.header(): String {
    val line = StringBuilder()
    while (line.length < 24) {
        val code = readByte().toInt()
        if (code == 13) {
            check(readByte().toInt() == 10)
            return line.toString()
        }
        check(code in 32..126)
        line.append(code.toChar())
    }
    throw CacheUnavailable()
}
