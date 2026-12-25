package io.kotandem.config.source

/** 在 JVM 平台读取进程环境变量，供开发态快速启动与配置加载复用。 */
actual fun environmentValue(name: String): String? = System.getenv(name)
