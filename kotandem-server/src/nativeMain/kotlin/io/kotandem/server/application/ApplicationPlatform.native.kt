package io.kotandem.server.application

import kotlin.system.exitProcess
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.fflush

@OptIn(ExperimentalForeignApi::class)
internal actual fun flushApplicationOutput() {
    fflush(null)
}

internal actual fun exitApplication(code: Int): Nothing = exitProcess(code)
