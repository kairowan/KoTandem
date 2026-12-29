package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** 保存从现有工程构建与目录推断出的应用包、模块和可用 SDK。 */
internal data class KoTandemProject(
    val root: Path,
    val appPackage: String,
    val modules: List<String>,
    val contractModule: String?,
    val clientModule: String?,
    val serverModule: String,
    val sdk: Path?,
    val sdkMode: SdkMode = SdkMode.LOCAL,
    val clientKind: ClientKind = ClientKind.NATIVE_CLI,
    val offline: Boolean = false,
    val androidApp: Boolean = false,
    val iosApp: Boolean = false,
)

/** 从可选的 kotandem.yaml 清单读取到的轻量工程元数据。 */
internal data class ProjectManifestInfo(
    val sdkMode: SdkMode,
    val clientKind: ClientKind,
    val offline: Boolean = false,
    val androidApp: Boolean = false,
    val iosApp: Boolean = false,
)

/** 从工程根目录的可选 kotandem.yaml 读取 SDK 模式与客户端形态，缺省时按本地原生工程处理。 */
internal fun readProjectManifest(root: Path): ProjectManifestInfo {
    val path = root.resolve("kotandem.yaml")
    if (!Files.isRegularFile(path)) return ProjectManifestInfo(SdkMode.LOCAL, ClientKind.NATIVE_CLI)
    val text = try {
        Files.readString(path)
    } catch (_: IOException) {
        return ProjectManifestInfo(SdkMode.LOCAL, ClientKind.NATIVE_CLI)
    }
    var section = ""
    var mode: SdkMode? = null
    var client: ClientKind? = null
    var offline = false
    var androidApp = false
    var iosApp = false
    for (raw in text.lines()) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
        val indent = raw.indexOfFirst { it != ' ' }
        when {
            indent == 2 && trimmed.endsWith(":") -> section = trimmed.removeSuffix(":")
            indent == 4 && section == "sdk" && trimmed.startsWith("mode:") -> {
                mode = SdkMode.parse(trimmed.substringAfter(':').trim().trim('"', '\''))
            }
            indent == 4 && section == "client" && trimmed.startsWith("kind:") -> {
                client = ClientKind.parse(trimmed.substringAfter(':').trim().trim('"', '\''))
            }
            indent == 4 && section == "client" && trimmed.startsWith("offline:") -> {
                offline = trimmed.substringAfter(':').trim().equals("true", ignoreCase = true)
            }
            indent == 4 && section == "mobile" && trimmed.startsWith("android:") -> {
                androidApp = trimmed.substringAfter(':').trim().equals("true", ignoreCase = true)
            }
            indent == 4 && section == "mobile" && trimmed.startsWith("ios:") -> {
                iosApp = trimmed.substringAfter(':').trim().equals("true", ignoreCase = true)
            }
        }
    }
    return ProjectManifestInfo(
        sdkMode = mode ?: SdkMode.LOCAL,
        clientKind = client ?: ClientKind.NATIVE_CLI,
        offline = offline,
        androidApp = androidApp,
        iosApp = iosApp,
    )
}

private val packageLine = Regex("(?m)^\\s*package\\s+([a-z][a-z0-9.]*)\\s*$")
private val entryPoint = Regex("entryPoint\\s*=\\s*\"([^\"]+)\"")
private val entryPointPattern = Regex("^(.+)\\.([A-Za-z0-9_-]+)\\.bootstrap\\.main$")

/** 从当前目录向上查找最近的 Kotandem Gradle 工程根目录。 */
internal fun findProjectRoot(start: Path): Path {
    var directory = start.toAbsolutePath().normalize()
    if (Files.isRegularFile(directory)) directory = directory.parent ?: directory
    while (true) {
        val settings = directory.resolve("settings.gradle.kts")
        val build = directory.resolve("build.gradle.kts")
        if (Files.isRegularFile(settings) && Files.isRegularFile(build)) {
            val source = try {
                Files.readString(build)
            } catch (_: IOException) {
                ""
            }
            if ("io.kotandem" in source || "io.github.kairowan.kotandem" in source ||
                Files.isRegularFile(directory.resolve(".kotandem-home"))
            ) {
                return try {
                    directory.toRealPath()
                } catch (error: IOException) {
                    throw CliRuntimeException("Cannot resolve project directory: ${error.message}")
                }
            }
        }
        directory = directory.parent ?: break
    }
    throw CliRuntimeException("Not inside a KoTandem project (missing settings.gradle.kts/build.gradle.kts)")
}

/** 读取工程配置并解析 SDK 与应用包，供各写入型生成命令共用。 */
internal fun loadProject(start: Path): KoTandemProject {
    val root = findProjectRoot(start)
    val build = readProjectFile(root.resolve("build.gradle.kts"))
    val settings = readProjectFile(root.resolve("settings.gradle.kts"))
    val modules = moduleDirectories(root)
    val server = "server".takeIf { it in modules } ?: "backend".takeIf { it in modules }
        ?: throw CliRuntimeException("No server or backend module with a src directory was found")
    val manifest = readProjectManifest(root)
    val sdk = if (manifest.sdkMode == SdkMode.MAVEN) inspectSdk(root).selected else requireSdk(root)
    return KoTandemProject(
        root = root,
        appPackage = inferApplicationPackage(root, build, settings, modules),
        modules = modules,
        contractModule = "contract".takeIf { it in modules },
        clientModule = "client".takeIf { it in modules },
        serverModule = server,
        sdk = sdk,
        sdkMode = manifest.sdkMode,
        clientKind = manifest.clientKind,
        offline = manifest.offline,
        androidApp = manifest.androidApp || "android" in modules,
        iosApp = manifest.iosApp || Files.isDirectory(root.resolve("ios")),
    )
}

/** 返回源码根目录属于工程直接子目录的模块名，避免把构建输出当作模块。 */
internal fun moduleDirectories(root: Path): List<String> {
    val result = mutableListOf<String>()
    Files.list(root).use { paths ->
        val iterator = paths.iterator()
        while (iterator.hasNext()) {
            val path = iterator.next()
            val name = path.fileName.toString()
            if (Files.isDirectory(path) && !name.startsWith(".") && Files.isDirectory(path.resolve("src"))) {
                result.add(name)
            }
        }
    }
    return result.sorted()
}

/**
 * 先读取显式 kotandemApplicationPackage，再从 entryPoint 或源码包名推导应用包。
 * 只接受当前 init 模板的 `<app>.<module>.<responsibility>` 结构。
 */
internal fun inferApplicationPackage(
    root: Path,
    buildText: String,
    settingsText: String,
    modules: List<String> = moduleDirectories(root),
): String {
    val explicitLine = (buildText.lines() + settingsText.lines())
        .firstOrNull { "kotandemApplicationPackage" in it && '=' in it }
    if (explicitLine != null) {
        val after = explicitLine.substringAfter('=')
        val value = Regex("\"([^\"]+)\"").find(after)?.groupValues?.get(1)
            ?: throw CliRuntimeException("Cannot read kotandemApplicationPackage")
        if (!validPackage(value)) throw CliRuntimeException("Invalid kotandemApplicationPackage in Gradle build")
        return value
    }
    val buildTexts = buildList {
        add(buildText)
        add(settingsText)
        for (module in modules) {
            val path = root.resolve(module).resolve("build.gradle.kts")
            if (Files.isRegularFile(path)) {
                try {
                    add(Files.readString(path))
                } catch (_: IOException) {
                    // A module build file that cannot be read simply cannot contribute a package.
                }
            }
        }
    }
    val candidates = linkedSetOf<String>()
    for (text in buildTexts) {
        for (match in entryPoint.findAll(text)) {
            val prefix = entryPointPattern.matchEntire(match.groupValues[1])?.groupValues?.get(1) ?: continue
            if (validPackage(prefix)) candidates.add(prefix)
        }
    }
    if (candidates.size == 1) return candidates.single()
    if (candidates.size > 1) {
        throw CliRuntimeException("Ambiguous application packages in entryPoint declarations: ${candidates.joinToString()}")
    }
    val inferred = linkedSetOf<String>()
    for (module in modules) {
        val sourceRoot = root.resolve(module).resolve("src/commonMain/kotlin")
        if (!Files.isDirectory(sourceRoot)) continue
        Files.walk(sourceRoot).use { paths ->
            val iterator = paths.iterator()
            var inspected = 0
            while (iterator.hasNext() && inspected < 200) {
                val file = iterator.next()
                if (!Files.isRegularFile(file) || file.fileName.toString().substringAfterLast('.', "") != "kt") continue
                inspected++
                val packageName = try {
                    Files.readString(file).let { source -> packageLine.find(source)?.groupValues?.get(1) }
                } catch (_: IOException) {
                    null
                } ?: continue
                val base = stripResponsibility(packageName)
                if (validPackage(base)) inferred.add(base)
            }
        }
    }
    if (inferred.size == 1) return inferred.single()
    if (inferred.isEmpty()) {
        throw CliRuntimeException("Cannot infer the application package from build or Kotlin sources")
    }
    throw CliRuntimeException("Ambiguous application packages in Kotlin sources: ${inferred.joinToString()}")
}

private fun stripResponsibility(packageName: String): String {
    val segments = packageName.split('.')
    return if (segments.size >= 4 &&
        segments[segments.size - 2] in setOf("contract", "server", "client", "backend", "android")) {
        segments.dropLast(2).joinToString(".")
    } else packageName
}

/** 选择当前宿主机对应的 Native 目标，无法判断时返回 null 交由调用方要求 --target。 */
internal fun hostTargetOrNull(): String? {
    val os = System.getProperty("os.name").lowercase()
    val arch = System.getProperty("os.arch").lowercase()
    return when {
        os.startsWith("mac") && arch in setOf("aarch64", "arm64") -> "macosArm64"
        os.startsWith("linux") && arch in setOf("x86_64", "amd64") -> "linuxX64"
        os.startsWith("linux") && arch in setOf("aarch64", "arm64") -> "linuxArm64"
        else -> null
    }
}

/** 读取必需文本文件，失败时只报告本机路径，不吞掉非 UTF-8 输入。 */
internal fun readProjectFile(path: Path): String = try {
    Files.readString(path)
} catch (error: IOException) {
    throw CliRuntimeException("Cannot read ${path.fileName}: ${error.message ?: "I/O error"}")
}
