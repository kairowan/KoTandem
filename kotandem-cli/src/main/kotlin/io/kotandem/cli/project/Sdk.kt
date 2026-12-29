package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Files
import java.nio.file.Path

private val requiredSdkFiles = listOf(
    "gradlew",
    "settings.gradle.kts",
    "build.gradle.kts",
    "kotandem-gradle-plugin/settings.gradle.kts",
    "kotandem-gradle-plugin/build.gradle.kts",
    "kotandem-codegen/build.gradle.kts",
    "kotandem-cli/settings.gradle.kts",
    "gradle/libs.versions.toml",
    "tools/standards.gradle.kts",
)

/**
 * Project Name: KoTandem
 * Class Name: SdkResolution
 * Description: 保存 KOTANDEM_HOME 与 .kotandem-home 的解析事实、优先级和诊断消息。
 */
internal data class SdkResolution(
    val environment: String?,
    val marker: String?,
    val environmentPath: Path?,
    val markerPath: Path?,
    val selected: Path?,
    val source: String?,
    val problems: List<String>,
    val warnings: List<String>,
)

/**
 * 按 settings 模板的优先级解析 SDK：先 KOTANDEM_HOME，再 .kotandem-home。
 * 选中的路径必须是包含插件、生成器和规范检查的 SDK 目录；缺失时不会静默回退。
 */
internal fun inspectSdk(root: Path): SdkResolution {
    val environment = System.getenv("KOTANDEM_HOME")?.takeIf { it.isNotBlank() }
    val markerFile = root.resolve(".kotandem-home")
    val marker = if (Files.isRegularFile(markerFile)) {
        try {
            Files.readString(markerFile).trim().takeIf { it.isNotEmpty() }
        } catch (_: IOException) {
            null
        }
    } else null
    val markerProblem = if (Files.exists(markerFile) && marker == null) {
        listOf(".kotandem-home is unreadable or blank")
    } else emptyList()

    fun check(raw: String?, label: String): Pair<Path?, List<String>> {
        if (raw == null) return null to emptyList()
        val issues = mutableListOf<String>()
        val path = try {
            val value = Path.of(raw)
            if (value.isAbsolute) value.normalize() else root.resolve(value).normalize()
        } catch (_: InvalidPathException) {
            issues.add("$label is not a valid path")
            return null to issues
        }
        if (!Files.isDirectory(path)) {
            issues.add("$label does not point to an SDK directory")
            return null to issues
        }
        val real = try {
            path.toRealPath()
        } catch (_: IOException) {
            issues.add("$label cannot be resolved")
            return null to issues
        }
        val required = if (Files.isRegularFile(real.resolve("kotandem-sdk.version"))) {
            listOf(
                "gradlew", "gradle/libs.versions.toml", "tools/standards.gradle.kts",
                "repository/io/kotandem/kotandem-gradle-plugin/$CLI_VERSION/kotandem-gradle-plugin-$CLI_VERSION.jar",
            )
        } else requiredSdkFiles
        val missing = required.filterNot { Files.isRegularFile(real.resolve(it)) }
        if (missing.isNotEmpty()) {
            issues.add("$label is missing SDK files: ${missing.joinToString()}")
            return null to issues
        }
        return real to emptyList()
    }

    val (environmentPath, environmentIssues) = check(environment, "KOTANDEM_HOME")
    val (markerPath, markerIssues) = check(marker, ".kotandem-home")
    val problems = mutableListOf<String>()
    val warnings = mutableListOf<String>()
    var selected: Path? = null
    var source: String? = null
    if (environment != null) {
        problems.addAll(environmentIssues)
        if (environmentPath != null) {
            selected = environmentPath
            source = "KOTANDEM_HOME"
        }
        if (marker == null) {
            if (markerProblem.isEmpty()) warnings.add(".kotandem-home is absent; KOTANDEM_HOME takes precedence")
            else warnings.addAll(markerProblem)
        } else if (markerPath == null) {
            warnings.addAll(markerIssues)
        } else if (environmentPath != null && environmentPath != markerPath) {
            warnings.add("KOTANDEM_HOME and .kotandem-home point to different SDKs; KOTANDEM_HOME wins")
        } else if (environmentPath == null) {
            warnings.add(".kotandem-home is valid but KOTANDEM_HOME takes precedence and is invalid")
        }
    } else if (marker != null) {
        problems.addAll(markerIssues)
        if (markerPath != null) {
            selected = markerPath
            source = ".kotandem-home"
        }
    } else {
        problems.addAll(markerProblem)
        if (markerProblem.isEmpty()) problems.add("Set KOTANDEM_HOME or add .kotandem-home with the SDK path")
    }
    return SdkResolution(
        environment = environment,
        marker = marker,
        environmentPath = environmentPath,
        markerPath = markerPath,
        selected = selected,
        source = source,
        problems = problems,
        warnings = warnings,
    )
}

/** 为写入型命令要求一个可用 SDK；失败消息只包含路径和文件检查，不读取任何凭证。 */
internal fun requireSdk(root: Path): Path {
    val resolution = inspectSdk(root)
    return resolution.selected ?: throw CliRuntimeException(
        "KoTandem SDK is not usable: " + resolution.problems.joinToString("; ")
    )
}
