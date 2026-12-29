@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.server.transport

import io.kotandem.server.transport.ffi.kt_pg_unwatch
import io.kotandem.server.transport.ffi.kt_pg_watch
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.postgres.connection.PostgresReadWaiter
import kotlinx.cinterop.COpaquePointer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 仅 PostgreSQL 版在网络事件队列中登记借用的数据库套接字。 */
internal fun rustLoop(driver: SocketDriver, reactor: COpaquePointer): SocketLoop =
    object : SocketLoop(driver), PostgresReadWaiter {
        override suspend fun awaitReadable(fd: Int) {
            var registered = false
            try {
                waitForRead { token ->
                    if (kt_pg_watch(reactor, fd, token) != 0) throw DatabaseUnavailable()
                    registered = true
                }
            } finally {
                // 取消也先从当前队列撤销登记，然后才允许驱动回收或关闭连接。
                if (registered && kt_pg_unwatch(reactor, fd) != 0) {
                    currentCoroutineContext().ensureActive()
                    throw DatabaseUnavailable()
                }
            }
        }
    }
