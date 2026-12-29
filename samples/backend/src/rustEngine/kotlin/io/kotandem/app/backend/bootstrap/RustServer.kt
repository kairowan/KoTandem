@file:OptIn(io.ktor.utils.io.InternalAPI::class)

package io.kotandem.app.backend.bootstrap

import io.kotandem.server.transport.rustEngine

/** 只替换传输，迁移、配置校验与业务装配由原入口处理。 */
fun rustMain(args: Array<String>) = backendMain(args, ::rustEngine)
