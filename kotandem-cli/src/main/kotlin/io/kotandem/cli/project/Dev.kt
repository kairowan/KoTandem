package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** 委托 Gradle Wrapper 的单轮或持续构建；只传递参数，不读取环境、配置或凭证。 */
internal fun runDev(start: Path, command: DevCommand): Int {
    val root = findProjectRoot(start)
    val target = command.target ?: hostTargetOrNull()
        ?: throw CliUsageException("Cannot infer the host target; pass --target TARGET")
    val windows = System.getProperty("os.name").lowercase().startsWith("windows")
    val wrapperName = if (windows) "gradlew.bat" else "gradlew"
    val wrapper = root.resolve(wrapperName)
    if (!Files.isRegularFile(wrapper)) throw CliRuntimeException("Missing Gradle wrapper: $wrapperName")
    if (!windows && !Files.isExecutable(wrapper)) {
        throw CliRuntimeException("Gradle wrapper is not executable: $wrapperName")
    }
    val arguments = mutableListOf<String>()
    if (windows) arguments.addAll(listOf("cmd", "/c", wrapper.toString())) else arguments.add(wrapper.toString())
    arguments.add("--console=plain")
    arguments.add("-PkoTarget=$target")
    if (!command.once) arguments.add("--continuous")
    arguments.add(command.task)
    val displayArguments = arguments.joinToString(" ")
    println("Running: $displayArguments")
    println(
        if (command.once) "Single Gradle round; rerun after edits or omit --once for the continuous loop."
        else "Gradle watches its declared inputs and reruns on change; press Ctrl-C to stop."
    )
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
    }, "kotandem-dev-shutdown")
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
