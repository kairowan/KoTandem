package io.kotandem.cli.project

import java.nio.file.Path

/** 在 JVM 路径执行契约兼容检查或一键同步 contract.json 基线，避免触发生态无关的原生链接。 */
internal fun runContractSync(start: Path, command: ContractSyncCommand): Int {
    val project = loadProject(start)
    val arguments = buildContractSyncArguments(project, command, isWindowsHost())
    println("Running: ${arguments.joinToString(" ")}")
    return runGradleProcess(project.root, arguments, "kotandem-contract-shutdown")
}

/** 构造契约检查或同步的 Gradle Wrapper 命令参数，任务名按契约模块名自动推导。 */
internal fun buildContractSyncArguments(
    project: KoTandemProject,
    command: ContractSyncCommand,
    windows: Boolean = isWindowsHost(),
): List<String> {
    val module = project.contractModule
        ?: throw CliRuntimeException("Project does not declare a contract module")
    val suffix = contractTaskSuffix(module)
    val task = if (command.update) "sync${suffix}Baseline" else "check${suffix}Compatibility"
    val wrapper = resolveGradleWrapper(project.root, windows)
    val arguments = mutableListOf<String>()
    if (windows) arguments.addAll(listOf("cmd", "/c", wrapper.toString())) else arguments.add(wrapper.toString())
    arguments.add("--console=plain")
    arguments.add("--configuration-cache")
    arguments.add("-PkoTarget=jvm")
    arguments.add(task)
    return arguments
}

private fun contractTaskSuffix(moduleName: String): String =
    moduleName.split(':', '-').filter { it.isNotBlank() }
        .joinToString("") { it.replaceFirstChar(Char::uppercase) }
        .ifEmpty { "Contract" }
