package io.kotandem.cli.project

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private const val WATCH_POLL_MILLIS = 250L
private const val WATCH_DEBOUNCE_MILLIS = 200L

private val watchedRootFiles = setOf(
    "build.gradle.kts",
    "settings.gradle.kts",
    "kotandem.yaml",
)

private val watchedExtensions = setOf(
    "kt",
    "kts",
    "sql",
    "yaml",
    "yml",
    "json",
    "properties",
)

private val ignoredDirectories = setOf(
    "build",
    ".gradle",
    ".git",
    ".kotlin",
    ".idea",
    "node_modules",
)

/**
 * 监听工程契约、服务端源码与配置变更；优先通过 `prepareJvmDev` 导出类路径后直启 JVM 进程，
 * 省去重启时的二次 Gradle 启动开销；仅配置变更时跳过编译直接重启，编译失败则保留旧服务继续可用。
 */
internal fun runWatchingDevServer(root: Path, command: DevCommand): Int {
    val windows = isWindowsHost()
    val serverModuleName = serverModuleName(command.task)
    val supportsDirectLaunch = supportsDirectJvmLaunch(root, serverModuleName)
    val compileArgs = buildJvmCompileArguments(root, command.task, windows, directLaunch = supportsDirectLaunch)
    val fallbackRunArgs = buildDevGradleArguments(root, command.copy(watch = false, once = true), windows)
    val descriptorPath = jvmDevDescriptorPath(root, serverModuleName)
    val active = AtomicReference<Process?>(null)
    val commands = ConcurrentLinkedQueue<WatchAction>()
    startInteractiveCommandReader(commands)
    val hook = Thread({ stopChildProcess(active.getAndSet(null)) }, "kotandem-dev-watch-shutdown")
    Runtime.getRuntime().addShutdownHook(hook)
    println("Starting KoTandem auto-restarting JVM dev server (Ctrl-C or 'q' to stop)...")
    println("Watching contract/, server/, config/ and root build scripts.")
    println("[kotandem dev] Shortcuts: r + Enter (restart), e + Enter (endpoints), q + Enter (quit), h + Enter (help)")
    return try {
        var snapshot = snapshotWatchedFiles(root)
        var readyToLaunch = runGradleProcess(root, compileArgs, "kotandem-dev-watch-compile") == 0
        if (readyToLaunch) {
            printDevEndpointSummary(root)
            active.set(startServerProcess(root, resolveServerLaunchArguments(descriptorPath, fallbackRunArgs, windows)))
        } else {
            System.err.println("[kotandem dev] Initial build failed; waiting for file edits to retry...")
        }
        while (!Thread.currentThread().isInterrupted) {
            Thread.sleep(WATCH_POLL_MILLIS)
            val action = commands.poll()
            if (action != null) {
                when (action) {
                    WatchAction.QUIT -> {
                        println("[kotandem dev] Stopping JVM dev server...")
                        break
                    }
                    WatchAction.ENDPOINTS -> {
                        printDevEndpointSummary(root)
                        continue
                    }
                    WatchAction.HELP -> {
                        println("[kotandem dev] Shortcuts: r (restart), e (endpoints), q (quit), h (help)")
                        continue
                    }
                    WatchAction.RESTART -> {
                        println("[kotandem dev] Manual restart requested; rebuilding on JVM...")
                        val compileExit = runGradleProcess(root, compileArgs, "kotandem-dev-watch-compile")
                        if (compileExit != 0) {
                            System.err.println("[kotandem dev] Build failed; keeping previous server running.")
                            continue
                        }
                        readyToLaunch = true
                        snapshot = snapshotWatchedFiles(root)
                        printDevEndpointSummary(root)
                        println("[kotandem dev] Restarting JVM dev server...")
                        stopChildProcess(active.getAndSet(null))
                        active.set(startServerProcess(root, resolveServerLaunchArguments(descriptorPath, fallbackRunArgs, windows)))
                        continue
                    }
                }
            }
            val next = snapshotWatchedFiles(root)
            if (next == snapshot) continue
            // 等待短时间防抖，合并 IDE 一次保存触发的多文件写入。
            Thread.sleep(WATCH_DEBOUNCE_MILLIS)
            val settled = snapshotWatchedFiles(root)
            val changed = diffWatchedFiles(snapshot, settled)
            snapshot = settled
            if (changed.isEmpty()) continue
            val summary = changed.take(3).joinToString(", ") + if (changed.size > 3) " (+${changed.size - 3} more)" else ""
            val needsCompile = !readyToLaunch || requiresJvmRecompile(changed)
            if (needsCompile) {
                println("[kotandem dev] Change detected ($summary); rebuilding on JVM...")
                val compileExit = runGradleProcess(root, compileArgs, "kotandem-dev-watch-compile")
                if (compileExit != 0) {
                    System.err.println("[kotandem dev] Build failed; keeping previous server running until next edit.")
                    continue
                }
                readyToLaunch = true
            } else {
                println("[kotandem dev] Config change detected ($summary); restarting JVM directly...")
            }
            printDevEndpointSummary(root)
            println("[kotandem dev] Restarting JVM dev server...")
            stopChildProcess(active.getAndSet(null))
            active.set(startServerProcess(root, resolveServerLaunchArguments(descriptorPath, fallbackRunArgs, windows)))
        }
        0
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        130
    } finally {
        stopChildProcess(active.getAndSet(null))
        try {
            Runtime.getRuntime().removeShutdownHook(hook)
        } catch (_: IllegalStateException) {
            // JVM shutdown is already in progress.
        }
    }
}

/** 构造增量编译服务端 JVM 字节码（并导出直启描述符）的 Gradle 命令。 */
internal fun buildJvmCompileArguments(
    root: Path,
    runTask: String,
    windows: Boolean = isWindowsHost(),
    directLaunch: Boolean = false,
): List<String> {
    val wrapper = resolveGradleWrapper(root, windows)
    val serverModule = runTask.substringBeforeLast(':', ":server").ifEmpty { ":server" }
    val compileTask = if (directLaunch) "$serverModule:prepareJvmDev" else "$serverModule:jvmMainClasses"
    val arguments = mutableListOf<String>()
    if (windows) arguments.addAll(listOf("cmd", "/c", wrapper.toString())) else arguments.add(wrapper.toString())
    arguments.add("--console=plain")
    arguments.add("--configuration-cache")
    arguments.add("-PkoTarget=jvm")
    arguments.add(compileTask)
    return arguments
}

/** 根据直启描述符生成直接运行 `java -cp ... MainKt` 的命令；描述符不可用时退回 Gradle `runJvm`。 */
internal fun resolveServerLaunchArguments(
    descriptorPath: Path,
    fallbackGradleArgs: List<String>,
    windows: Boolean = isWindowsHost(),
): List<String> {
    if (!Files.isRegularFile(descriptorPath)) return fallbackGradleArgs
    val lines = try {
        Files.readAllLines(descriptorPath)
    } catch (_: IOException) {
        return fallbackGradleArgs
    }
    val mainClass = lines.getOrNull(0)?.trim().orEmpty()
    val classpath = lines.getOrNull(1)?.trim().orEmpty()
    if (mainClass.isEmpty() || classpath.isEmpty()) return fallbackGradleArgs
    val javaHome = System.getProperty("java.home").orEmpty()
    val executable = if (javaHome.isNotEmpty()) {
        Path.of(javaHome, "bin", if (windows) "java.exe" else "java").toString()
    } else {
        if (windows) "java.exe" else "java"
    }
    return listOf(executable, "-cp", classpath, mainClass)
}

/** 判断变更文件是否需要触发 Gradle 编译；仅 `config/` 下配置文件变化时可直接重启 JVM。 */
internal fun requiresJvmRecompile(changedPaths: List<String>): Boolean =
    changedPaths.any { path -> !path.startsWith("config/") }

/** 扫描受监听目录并返回“相对路径 -> 大小:修改时间”指纹映射，跳过构建产物和隐藏临时文件。 */
internal fun snapshotWatchedFiles(root: Path): Map<String, String> {
    val result = linkedMapOf<String, String>()
    for (fileName in watchedRootFiles) {
        val path = root.resolve(fileName)
        if (Files.isRegularFile(path)) recordFile(root, path, result)
    }
    val directories = listOf("contract/src", "server/src", "server/sql", "config")
    for (relative in directories) {
        val dir = root.resolve(relative)
        if (!Files.isDirectory(dir)) continue
        try {
            Files.walk(dir).use { stream ->
                val iterator = stream.iterator()
                while (iterator.hasNext()) {
                    val path = iterator.next()
                    if (!Files.isRegularFile(path)) continue
                    val rel = root.relativize(path).toString().replace('\\', '/')
                    if (!isWatchableRelativePath(rel)) continue
                    recordFile(root, path, result)
                }
            }
        } catch (_: IOException) {
            // 文件在保存瞬间被重命名时跳过本次扫描，下一轮立即收敛。
        }
    }
    return result
}

/** 判断相对路径是否属于需要触发开发热重启的源码或配置文件。 */
internal fun isWatchableRelativePath(relativePath: String): Boolean {
    val segments = relativePath.split('/')
    if (segments.any { it.isEmpty() || it in ignoredDirectories || it.startsWith('.') }) return false
    val name = segments.last()
    if (name.endsWith("~") || name.endsWith(".swp") || name.endsWith(".tmp")) return false
    val extension = name.substringAfterLast('.', "")
    return extension in watchedExtensions
}

/** 计算两次文件指纹快照之间发生新增、修改或删除的排序路径列表。 */
internal fun diffWatchedFiles(before: Map<String, String>, after: Map<String, String>): List<String> {
    val keys = linkedSetOf<String>()
    keys.addAll(before.keys)
    keys.addAll(after.keys)
    return keys.filter { before[it] != after[it] }.sorted()
}

private fun serverModuleName(runTask: String): String =
    runTask.substringBeforeLast(':', ":server").trimStart(':').ifEmpty { "server" }

private fun jvmDevDescriptorPath(root: Path, serverModule: String): Path =
    root.resolve(serverModule).resolve("build/kotandem/jvm-dev.txt")

private fun supportsDirectJvmLaunch(root: Path, serverModule: String): Boolean {
    val build = root.resolve(serverModule).resolve("build.gradle.kts")
    if (!Files.isRegularFile(build)) return false
    return try {
        "prepareJvmDev" in Files.readString(build)
    } catch (_: IOException) {
        false
    }
}

private fun recordFile(root: Path, path: Path, target: MutableMap<String, String>) {
    try {
        val mtime = Files.getLastModifiedTime(path).toMillis()
        val size = Files.size(path)
        val rel = root.relativize(path).toString().replace('\\', '/')
        target[rel] = "$size:$mtime"
    } catch (_: IOException) {
        // 跳过瞬时不可读文件。
    }
}

/**
 * Project Name: KoTandem
 * Class Name: WatchAction
 * Description: 监听模式下支持的控制台交互快捷键动作。
 */
internal enum class WatchAction { RESTART, ENDPOINTS, HELP, QUIT }

/** 将交互控制台输入的一行指令解析为监听动作；未知输入返回 null。 */
internal fun parseWatchAction(line: String): WatchAction? = when (line.trim().lowercase()) {
    "r", "restart" -> WatchAction.RESTART
    "e", "endpoints" -> WatchAction.ENDPOINTS
    "h", "help", "?" -> WatchAction.HELP
    "q", "quit", "exit" -> WatchAction.QUIT
    else -> null
}

/** 从工程配置推断本地开发服务基址（默认 http://127.0.0.1:8080）。 */
internal fun resolveDevServerBaseUrl(root: Path, env: Map<String, String> = System.getenv()): String {
    var host = "127.0.0.1"
    var port = "8080"
    val configFile = root.resolve("config/application.yaml")
    if (Files.isRegularFile(configFile)) {
        try {
            var inServer = false
            var serverIndent = -1
            for (raw in Files.readAllLines(configFile)) {
                val clean = raw.substringBefore('#')
                if (clean.isBlank()) continue
                val indent = clean.indexOfFirst { !it.isWhitespace() }
                val trimmed = clean.trim()
                if (trimmed == "server:") {
                    inServer = true
                    serverIndent = indent
                    continue
                }
                if (inServer && indent <= serverIndent) {
                    inServer = false
                }
                if (inServer) {
                    when {
                        trimmed.startsWith("host:") -> {
                            val parsed = trimmed.substringAfter(':').trim().trim('"', '\'')
                            if (parsed.isNotEmpty() && !parsed.startsWith("\${")) host = parsed
                        }
                        trimmed.startsWith("port:") -> {
                            val parsed = trimmed.substringAfter(':').trim().trim('"', '\'')
                            if (parsed.toIntOrNull() in 1..65535) port = parsed
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // 配置瞬时不可读时回退默认本地地址。
        }
    }
    env["HOST"]?.takeIf { it.isNotBlank() }?.let { host = it.trim() }
    env["PORT"]?.trim()?.takeIf { it.toIntOrNull() in 1..65535 }?.let { port = it }
    val displayHost = if (host == "0.0.0.0") "127.0.0.1" else host
    return "http://$displayHost:$port"
}

/** 读取最新契约清单并生成适合开发终端展示的本地路由摘要。 */
internal fun formatDevEndpointSummary(root: Path, env: Map<String, String> = System.getenv()): List<String> {
    val baseUrl = resolveDevServerBaseUrl(root, env)
    val lines = mutableListOf("[kotandem dev] Local server: $baseUrl")
    val manifestFile = listOf(
        root.resolve("contract/build/generated/kotandem/contract.json"),
        root.resolve("contract/contract.json"),
    ).firstOrNull { Files.isRegularFile(it) } ?: return lines
    val manifest = try {
        parseContractManifest(Files.readString(manifestFile), root.relativize(manifestFile).toString())
    } catch (_: RuntimeException) {
        return lines
    } catch (_: IOException) {
        return lines
    }
    val methods = manifest.apis.flatMap { it.methods }.sortedBy { it.route }
    if (methods.isEmpty()) return lines
    lines.add("[kotandem dev] Endpoints (${methods.size}):")
    for (method in methods) {
        val endpoint = when {
            method.streaming -> "GET  /events/${method.route} (stream)"
            method.httpMethod != null -> "${method.httpMethod.uppercase().padEnd(4)} ${method.httpPath ?: "/"} (${method.route})"
            else -> "POST /rpc/${method.route}"
        }
        val errors = if (method.errorCodes.isNotEmpty()) " [errors: ${method.errorCodes.joinToString(", ")}]" else ""
        lines.add("  $endpoint$errors")
    }
    return lines
}

private fun printDevEndpointSummary(root: Path) {
    for (line in formatDevEndpointSummary(root)) println(line)
}

private fun startInteractiveCommandReader(queue: ConcurrentLinkedQueue<WatchAction>) {
    val readerThread = Thread(
        {
            try {
                val reader = BufferedReader(InputStreamReader(System.`in`))
                while (!Thread.currentThread().isInterrupted) {
                    val line = reader.readLine() ?: break
                    parseWatchAction(line)?.let { queue.add(it) }
                }
            } catch (_: IOException) {
                // 非交互或关闭的标准输入直接结束监听线程。
            }
        },
        "kotandem-dev-watch-stdin",
    )
    readerThread.isDaemon = true
    readerThread.start()
}

private fun startServerProcess(root: Path, arguments: List<String>): Process = try {
    val process = ProcessBuilder(arguments)
        .directory(root.toFile())
        .redirectOutput(ProcessBuilder.Redirect.INHERIT)
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .start()
    try {
        process.outputStream.close()
    } catch (_: IOException) {
        // 子进程已关闭标准输入时忽略。
    }
    process
} catch (error: IOException) {
    throw CliRuntimeException("Cannot start JVM dev server: ${error.message ?: "I/O error"}")
}

private fun stopChildProcess(process: Process?) {
    if (process == null || !process.isAlive) return
    process.descendants().forEach { child -> child.destroy() }
    process.destroy()
    try {
        if (!process.waitFor(3, TimeUnit.SECONDS)) {
            process.descendants().forEach { child -> child.destroyForcibly() }
            process.destroyForcibly()
            process.waitFor(2, TimeUnit.SECONDS)
        }
    } catch (_: InterruptedException) {
        process.descendants().forEach { child -> child.destroyForcibly() }
        process.destroyForcibly()
        Thread.currentThread().interrupt()
    }
}
