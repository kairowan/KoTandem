package io.kotandem.config.source

import io.kotandem.core.config.InvalidSetting
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/** 在启动阶段读取进程环境，配置解析与检查保持平台无关。 */
@OptIn(ExperimentalForeignApi::class)
fun environmentValue(name: String): String? = getenv(name)?.toKString()

/** 桌面命令行客户端独立读取公开端点，不加载服务端数据源或身份配置。 */
fun clientEndpoint(portArgument: String? = null): String {
    val config = loadConfiguration(clientFields, ::environmentValue, environmentValue("KOTANDEM_CLIENT_CONFIG"), "config/client.yaml")
    val scheme = config["CLIENT_SCHEME"] ?: "http"
    val host = config["CLIENT_HOST"] ?: "127.0.0.1"
    val port = config.integer("CLIENT_PORT", 1..65535, 8080, portArgument)
    if (!validHost(host) || !(scheme == "https" || scheme == "http" && host == "127.0.0.1")) {
        throw InvalidSetting("CLIENT_HOST")
    }
    return "$scheme://$host:$port"
}
