@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.server.transport

import kotlinx.cinterop.COpaquePointer

/** HTTP 版无需链接数据库驱动或监听数据库套接字。 */
internal fun rustLoop(driver: SocketDriver, reactor: COpaquePointer): SocketLoop = SocketLoop(driver)
