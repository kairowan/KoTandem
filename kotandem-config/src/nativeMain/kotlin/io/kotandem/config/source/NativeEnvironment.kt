package io.kotandem.config.source

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/** 在原生平台通过 POSIX getenv 读取进程环境变量。 */
@OptIn(ExperimentalForeignApi::class)
actual fun environmentValue(name: String): String? = getenv(name)?.toKString()
