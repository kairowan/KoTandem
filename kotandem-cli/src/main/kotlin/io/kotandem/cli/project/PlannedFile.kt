package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** 一个生成计划中的相对路径、目标内容和可选的计划前内容。 */
internal data class PlannedFile(
    val relativePath: String,
    val content: String,
    val original: String? = null,
)

/** 一次生成的前置文件计划与命令输出的下一步提示。 */
internal class GenerationPlan(
    val files: List<PlannedFile>,
    val nextSteps: List<String>,
    val notes: List<String> = emptyList(),
)

/** 应用生成计划后的实际写入分类。 */
internal data class AppliedChanges(
    val created: List<String>,
    val updated: List<String>,
    val unchanged: List<String>,
)

/** 在不跟随符号链接的前提下解析工程内的正斜杠相对路径。 */
internal fun resolveSafe(root: Path, relative: String): Path {
    if (relative.isEmpty() || relative.startsWith("/") || '\\' in relative) {
        throw CliRuntimeException("Unsafe generation path: $relative")
    }
    val segments = relative.split('/')
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
        throw CliRuntimeException("Unsafe generation path: $relative")
    }
    var current = root
    for ((index, segment) in segments.withIndex()) {
        current = current.resolve(segment)
        if (Files.isSymbolicLink(current)) {
            throw CliRuntimeException("Refusing symbolic link in target path: $relative")
        }
        if (index < segments.lastIndex && Files.exists(current, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isDirectory(current)) {
            throw CliRuntimeException("Target path is not a directory: $relative")
        }
    }
    val normalized = current.normalize()
    if (!normalized.startsWith(root)) throw CliRuntimeException("Unsafe generation path: $relative")
    return normalized
}

/** 安全读取计划的现有文件；不存在时返回 null，非 UTF-8 或目录会拒绝。 */
internal fun readExisting(root: Path, relative: String): String? {
    val path = resolveSafe(root, relative)
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        throw CliRuntimeException("Generation target is not a regular file: $relative")
    }
    return try {
        Files.readString(path)
    } catch (_: IOException) {
        throw CliRuntimeException("Cannot read existing generation target as UTF-8: $relative")
    }
}

/** 先验证全部目标再写入；冲突时不做任何改动，写失败时回滚已写文件。 */
internal fun applyPlan(root: Path, plan: GenerationPlan): AppliedChanges {
    val seen = mutableSetOf<String>()
    val creates = mutableListOf<PlannedFile>()
    val updates = mutableListOf<PlannedFile>()
    val originals = mutableMapOf<String, ByteArray>()
    val unchanged = mutableListOf<String>()
    val writePaths = mutableMapOf<String, Path>()
    for (file in plan.files) {
        if (!seen.add(file.relativePath)) throw CliRuntimeException("Duplicate generation target: ${file.relativePath}")
        val path = resolveSafe(root, file.relativePath)
        writePaths[file.relativePath] = path
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw CliRuntimeException("Generation target is not a regular file: ${file.relativePath}")
            }
            val bytes = try {
                Files.readAllBytes(path)
            } catch (_: IOException) {
                throw CliRuntimeException("Cannot read existing generation target: ${file.relativePath}")
            }
            val existing = try {
                bytes.toString(Charsets.UTF_8)
            } catch (_: Exception) {
                null
            }
            if (existing == file.content) {
                unchanged.add(file.relativePath)
                continue
            }
            if (file.original == null) {
                throw CliRuntimeException("Refusing to overwrite existing file: ${file.relativePath}")
            }
            if (existing != file.original) {
                throw CliRuntimeException("File changed while planning: ${file.relativePath}")
            }
            originals[file.relativePath] = bytes
            updates.add(file)
        } else {
            if (file.original != null) {
                throw CliRuntimeException("Expected existing file is missing: ${file.relativePath}")
            }
            creates.add(file)
        }
    }
    val writtenCreates = mutableListOf<Path>()
    val writtenUpdates = mutableListOf<String>()
    try {
        for (file in creates) {
            val path = writePaths.getValue(file.relativePath)
            createParents(root, path)
            Files.write(path, file.content.toByteArray(Charsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            writtenCreates.add(path)
        }
        for (file in updates) {
            Files.write(
                writePaths.getValue(file.relativePath),
                file.content.toByteArray(Charsets.UTF_8),
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            )
            writtenUpdates.add(file.relativePath)
        }
    } catch (error: IOException) {
        for (relative in writtenUpdates) {
            val original = originals[relative] ?: continue
            try {
                Files.write(writePaths.getValue(relative), original, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
            } catch (_: IOException) {
                // Keep the original failure below; rollback is best effort.
            }
        }
        for (path in writtenCreates) {
            try {
                Files.deleteIfExists(path)
            } catch (_: IOException) {
                // Keep the original failure below; rollback is best effort.
            }
        }
        throw CliRuntimeException("Cannot write generation files: ${error.message ?: "I/O error"} (partial writes rolled back)")
    }
    return AppliedChanges(
        created = creates.map { it.relativePath },
        updated = updates.map { it.relativePath },
        unchanged = unchanged,
    )
}

private fun createParents(root: Path, target: Path) {
    val relative = root.relativize(target.parent)
    var current = root
    for (segment in relative) {
        current = current.resolve(segment.toString())
        if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(current) || !Files.isDirectory(current)) {
                throw IOException("Parent path is not a safe directory")
            }
        } else {
            Files.createDirectory(current)
        }
    }
}
