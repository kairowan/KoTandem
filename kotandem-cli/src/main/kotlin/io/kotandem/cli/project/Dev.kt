package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** 委托 Gradle Wrapper 的单轮或持续构建；启用配置缓存，--fast 走 JVM 极速验证循环而不链接原生二进制。 */
internal fun runDev(start: Path, command: DevCommand): Int {
    val root = findProjectRoot(start)
    if (command.run && command.watch) {
        return runWatchingDevServer(root, command)
    }
    val windows = isWindowsHost()
    val arguments = buildDevGradleArguments(root, command, windows)
    println("Running: ${arguments.joinToString(" ")}")
    println(
        when {
            command.run ->
                "Starting KoTandem dev server on JVM (no Native LLVM link); press Ctrl-C to stop."
            command.fast && command.once ->
                "Fast JVM dev round (no Native LLVM link); rerun after edits or omit --once for continuous mode."
            command.fast ->
                "Fast JVM continuous dev loop (no Native LLVM link); press Ctrl-C to stop."
            command.once ->
                "Single Gradle round; rerun after edits or omit --once for the continuous loop."
            else ->
                "Gradle watches its declared inputs and reruns on change; press Ctrl-C to stop."
        },
    )
    return runGradleProcess(root, arguments, "kotandem-dev-shutdown")
}

/** 根据 dev 参数构造 Gradle Wrapper 命令参数，便于单测验证且不启动外部进程。 */
internal fun buildDevGradleArguments(root: Path, command: DevCommand, windows: Boolean = isWindowsHost()): List<String> {
    val target = command.target ?: if (command.fast || command.run) "jvm" else hostTargetOrNull()
        ?: throw CliUsageException("Cannot infer the host target; pass --target TARGET")
    val wrapper = resolveGradleWrapper(root, windows)
    val arguments = mutableListOf<String>()
    if (windows) arguments.addAll(listOf("cmd", "/c", wrapper.toString())) else arguments.add(wrapper.toString())
    arguments.add("--console=plain")
    arguments.add("--configuration-cache")
    arguments.add("-PkoTarget=$target")
    if (!command.once && !command.run) arguments.add("--continuous")
    arguments.add(command.task)
    return arguments
}

internal fun isWindowsHost(): Boolean = System.getProperty("os.name").lowercase().startsWith("windows")

internal fun resolveGradleWrapper(root: Path, windows: Boolean = isWindowsHost()): Path {
    val wrapperName = if (windows) "gradlew.bat" else "gradlew"
    val wrapper = root.resolve(wrapperName)
    if (!Files.isRegularFile(wrapper)) throw CliRuntimeException("Missing Gradle wrapper: $wrapperName")
    if (!windows && !Files.isExecutable(wrapper)) {
        throw CliRuntimeException("Gradle wrapper is not executable: $wrapperName")
    }
    return wrapper
}

internal fun runGradleProcess(root: Path, arguments: List<String>, hookName: String): Int {
    val process = try {
        ProcessBuilder(arguments).directory(root.toFile()).inheritIO().start()
    } catch (error: IOException) {
        throw CliRuntimeException("Cannot start Gradle wrapper: ${error.message ?: "I/O error"}")
    }
    val hook = Thread({
        if (process.isAlive) {
            process.destroy()
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
            } catch (_: InterruptedException) {
                process.destroyForcibly()
            }
        }
    }, hookName)
    Runtime.getRuntime().addShutdownHook(hook)
    return try {
        process.waitFor()
    } catch (_: InterruptedException) {
        process.destroy()
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        130
    } finally {
        try {
            Runtime.getRuntime().removeShutdownHook(hook)
        } catch (_: IllegalStateException) {
            // JVM shutdown is already in progress and is running the hook.
        }
    }
}
