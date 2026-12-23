@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.app.client.bootstrap

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.F_SETLK
import platform.posix.F_WRLCK
import platform.posix.O_CREAT
import platform.posix.O_NOFOLLOW
import platform.posix.O_RDWR
import platform.posix.SEEK_SET
import platform.posix.close
import platform.posix.fcntl
import platform.posix.flock
import platform.posix.open

/** 锁住稳定的旁路文件，避免原子替换后锁定旧文件。进程退出自动解锁，不删除锁文件。 */
internal fun lockOfflineFile(path: String): AutoCloseable = memScoped {
    val fd = open("$path.lock", O_CREAT or O_RDWR or O_NOFOLLOW, 384)
    check(fd >= 0)
    val lock = alloc<flock>()
    lock.l_type = F_WRLCK.convert()
    lock.l_whence = SEEK_SET.convert()
    lock.l_start = 0
    lock.l_len = 0
    if (fcntl(fd, F_SETLK, lock.ptr) < 0) {
        close(fd)
        error("Offline file busy")
    }
    AutoCloseable { close(fd) }
}
