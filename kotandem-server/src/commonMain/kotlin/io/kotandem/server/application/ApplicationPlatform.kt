package io.kotandem.server.application

/** 刷新应用标准输出缓冲区，使结构化就绪与配置事件立即对宿主可见。 */
internal expect fun flushApplicationOutput()

/** 以给定退出码结束当前应用进程。 */
internal expect fun exitApplication(code: Int): Nothing
