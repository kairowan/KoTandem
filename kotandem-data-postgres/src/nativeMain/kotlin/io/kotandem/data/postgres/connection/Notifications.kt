@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.data.postgres.connection

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import platform.posix.POLLIN
import platform.posix.poll
import platform.posix.pollfd

/**
 * 用池外独占连接监听一个小写 ASCII 频道，直到取消或连接失败。频道最长 63 字符。
 * LISTEN 生效后先调用 [onListening] 补读，再合并已到达的通知。忽略载荷，回调只负责唤醒。
 * 调用者负责重连。等待期间每 250 毫秒检查取消，连接和 SQL 执行沿用驱动超时。
 */
suspend fun listenPostgres(
    connectionInfo: String,
    channel: String,
    onListening: () -> Unit,
    onNotification: () -> Unit,
): Unit = listenPostgresPartitions(connectionInfo, channel, 1, onListening) { onNotification() }

/** 合并同批 v1 分区号。空载荷、未知版本或越界时以 null 提示调用方全量补读。 */
suspend fun listenPostgresPartitions(
    connectionInfo: String,
    channel: String,
    partitionCount: Int,
    onListening: () -> Unit,
    onNotifications: (Set<Int>?) -> Unit,
): Unit = withContext(Dispatchers.IO) {
    require(partitionCount in 1..256)
    require(connectionInfo.isNotBlank() && '\u0000' !in connectionInfo)
    val handle = openConnection(connectionInfo)
    val connection = PostgresConnection(handle)
    try {
        connection.listen(channel)
        val fd = pq.socket(handle)
        check(fd >= 0) { "PostgreSQL listener socket unavailable" }
        onListening()
        memScoped {
            val descriptor = alloc<pollfd>()
            descriptor.fd = fd
            descriptor.events = POLLIN.convert()
            while (true) {
                ensureActive()
                // LISTEN 返回时 libpq 可能已经缓存通知，先清空再等待套接字可读。
                var broadcast = false
                val partitions = mutableSetOf<Int>()
                while (true) {
                    val notification = pq.notifies(handle) ?: break
                    try {
                        if (!broadcast) {
                            val index = notificationPartition(notification, partitionCount)
                            if (index == null) broadcast = true else partitions.add(index)
                        }
                    } finally {
                        pq.free(notification)
                    }
                }
                if (broadcast) onNotifications(null)
                else if (partitions.isNotEmpty()) onNotifications(partitions)
                val ready = poll(descriptor.ptr, 1.convert(), 250)
                check(ready >= 0) { "PostgreSQL listener poll failed" }
                if (ready > 0) {
                    check(descriptor.revents.toInt() and POLLIN != 0 && pq.consume(handle) == 1) {
                        "PostgreSQL listener disconnected"
                    }
                }
            }
        }
    } finally {
        connection.close()
    }
}

private fun notificationPartition(notification: COpaquePointer, count: Int): Int? {
    // libpq-fe.h 的 PGnotify 依次为 char *relname、int be_pid、按指针对齐的 char *extra。
    val payload = notification.reinterpret<CPointerVar<ByteVar>>()[2]?.toKString() ?: return null
    if (!payload.startsWith("v1:") || payload.length !in 4..6) return null
    val index = payload.substring(3).toIntOrNull() ?: return null
    return index.takeIf { it in 0 until count && payload == "v1:$it" }
}
