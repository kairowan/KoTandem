package io.kotandem.cli.project

/** 命令行可预期失败的基类，携带已脱敏并可直接展示的消息。 */
internal sealed class CliFailure(message: String) : RuntimeException(message)

/** 参数或命令用法不符合约定时使用，进程退出码为 2。 */
internal class CliUsageException(message: String) : CliFailure(message)

/** 工程状态、冲突或文件系统不满足操作前提时使用，进程退出码为 1。 */
internal class CliRuntimeException(message: String) : CliFailure(message)
