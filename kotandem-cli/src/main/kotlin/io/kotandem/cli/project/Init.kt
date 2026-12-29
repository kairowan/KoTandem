package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 按解析后的项目规格创建独立工程或执行 --dry-run 预览；所有校验失败都在写入任何文件之前发生。 */
internal fun createProject(command: InitCommand) {
    val spec = resolveProjectSpec(command)
    val target = command.target
    val empty = !Files.exists(target) ||
        Files.isDirectory(target) && Files.list(target).use { it.findAny().isEmpty }
    if (Files.isSymbolicLink(target) || !empty) {
        throw CliUsageException("Destination must be absent or an empty directory")
    }
    val home = resolveInitSdkHome(command)
    val plan = planProject(spec, home)
    if (!command.dryRun) {
        for (entry in plan.files) {
            val file = target.resolve(entry.relativePath)
            Files.createDirectories(file.parent)
            Files.write(file, entry.bytes, CREATE_NEW)
            if (entry.executable) {
                if (!file.toFile().setExecutable(true)) {
                    throw IOException("Cannot make ${entry.relativePath} executable")
                }
            }
        }
    }
    if (command.json) {
        val payload = buildJsonObject {
            put("format", "kotandem-init")
            put("version", 1)
            put("dryRun", command.dryRun)
            put("target", target.toString())
            put("spec", spec.toJson())
            put("files", buildJsonArray { plan.files.map { it.relativePath }.sorted().forEach { add(JsonPrimitive(it)) } })
        }
        println(encodeCliJson(payload))
    } else if (command.dryRun) {
        println("Dry run for $target (preset=${spec.preset.cliValue}, client=${spec.client.cliValue}, db=${spec.database.cliValue}, sdk=${spec.sdkMode.cliValue}).")
        println("Planned files (${plan.files.size}):")
        plan.files.map { it.relativePath }.sorted().forEach { println("  $it") }
    } else if (spec.mobile) {
        println("Created $target. Run these commands from the project root (see README.md).")
        println("Server: set KOTANDEM_TOKEN to a local demo token (32–128 letters, digits, _ or -), then ./build.sh run")
        if (spec.androidApp) println("Android: open the project root in Android Studio, start an emulator, then ./build.sh run-android")
        if (spec.iosApp) println("iOS: ./build.sh run-ios or open ios/${spec.appTypePrefix()}.xcodeproj in Xcode")
        println("Enter the same token in the app and tap Call backend.")
    } else {
        println("Created $target. Run ./build.sh in that directory.")
    }
}

private fun resolveInitSdkHome(command: InitCommand): Path? {
    val raw = System.getenv("KOTANDEM_HOME")?.takeIf { it.isNotBlank() }
    if (raw == null) {
        if (command.dryRun) return null
        throw CliUsageException("Set KOTANDEM_HOME to the SDK directory")
    }
    return try {
        Path.of(raw).toRealPath()
    } catch (_: IOException) {
        throw CliRuntimeException("KOTANDEM_HOME does not point to a readable directory")
    }
}
