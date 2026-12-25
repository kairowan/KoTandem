package io.kotandem.server.application

import kotlin.system.exitProcess

internal actual fun flushApplicationOutput() {
    System.out.flush()
}

internal actual fun exitApplication(code: Int): Nothing = exitProcess(code)
