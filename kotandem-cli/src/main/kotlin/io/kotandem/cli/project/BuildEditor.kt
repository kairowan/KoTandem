package io.kotandem.cli.project

/** 找到构建根中唯一的 kotandem { ... } 块，返回开闭花括号下标。 */
internal fun kotandemBlock(text: String): Pair<Int, Int> {
    val matches = Regex("(?m)^[ \\t]*kotandem[ \\t]*\\{").findAll(text).toList()
    if (matches.size != 1) {
        throw CliRuntimeException("Expected exactly one kotandem { ... } block in build.gradle.kts")
    }
    val open = text.indexOf('{', matches.single().range.first)
    return open to matchingDelimiter(text, open)
}

/** 找到为指定模块登记的 assembly(...) 块；未找到时返回 null。 */
internal fun assemblyBlock(text: String, module: String): Pair<Int, Int>? {
    val pattern = Regex("\\bassembly\\s*\\(\\s*project\\s*\\(\\s*\":?${Regex.escape(module)}\"\\s*\\)")
    val match = pattern.find(text) ?: return null
    val open = text.indexOf('{', match.range.last + 1)
    if (open < 0) throw CliRuntimeException("Cannot find the assembly block for :$module")
    return open to matchingDelimiter(text, open)
}

/** 在单独成行的闭括号前插入缩进后的 Kotlin DSL 片段。 */
internal fun appendToBlock(text: String, closeIndex: Int, snippet: String): String {
    val lineStart = text.lastIndexOf('\n', closeIndex - 1) + 1
    if (lineStart == 0) throw CliRuntimeException("Expected a block close on its own line")
    val before = text.substring(lineStart, closeIndex)
    if (before.trim().isNotEmpty()) throw CliRuntimeException("Expected a block close on its own line")
    val childIndent = before + "    "
    val body = snippet.trimEnd('\n').lines().joinToString("\n") {
        if (it.isEmpty()) "" else childIndent + it
    }
    return text.substring(0, lineStart) + body + "\n" + text.substring(lineStart)
}

/** 插入显式的完全限定导入；已存在时保持不变。 */
internal fun addImport(text: String, fqcn: String): String {
    if (Regex("(?m)^[ \\t]*import[ \\t]+${Regex.escape(fqcn)}[ \\t]*$").containsMatchIn(text)) return text
    val imports = Regex("(?m)^import[ \\t]+\\S+.*$").findAll(text).toList()
    val line = "import $fqcn"
    if (imports.isNotEmpty()) {
        val end = imports.last().range.last + 1
        return text.substring(0, end) + "\n" + line + text.substring(end)
    }
    val packageLine = Regex("(?m)^package[ \\t]+\\S+[ \\t]*$").find(text)
    if (packageLine != null) {
        val end = packageLine.range.last + 1
        return text.substring(0, end) + "\n\n" + line + text.substring(end)
    }
    return line + "\n" + text
}

/**
 * 扫描 kotandem 的 repositories(...) 或 migrations(...) 调用，返回可识别的模块字面量与包名。
 * 仅用于识别本 CLI 生成的接线，不尝试执行 Kotlin DSL。
 */
internal fun dataRegistrations(text: String, kind: String): List<Pair<String?, String>> {
    val result = mutableListOf<Pair<String?, String>>()
    val pattern = Regex("\\b${Regex.escape(kind)}\\s*\\(")
    for (match in pattern.findAll(text)) {
        val open = text.indexOf('(', match.range.first)
        val close = try {
            matchingDelimiter(text, open)
        } catch (_: CliFailure) {
            continue
        }
        val call = text.substring(open + 1, close)
        val literals = Regex("\"([^\"\\n]+)\"").findAll(call).map { it.groupValues[1] }.toList()
        val packageName = literals.lastOrNull { validPackage(it) } ?: continue
        val module = literals.firstOrNull { it.startsWith(":") && it.drop(1).matches(Regex("[A-Za-z0-9_-]+")) }
            ?.drop(1)
        result.add(module to packageName)
    }
    return result
}

/** 在脚手架根构建的 commonMain 依赖块中加入 kotandem-data，已有依赖时由调用方跳过。 */
internal fun insertDataDependency(text: String, module: String, version: String): String {
    val anchors = Regex("(?m)^([ \\t]*)implementation\\(coroutineLibrary\\)[ \\t]*$").findAll(text).toList()
    if (anchors.size != 1) {
        throw CliRuntimeException(
            "Cannot locate the scaffold commonMain dependency line; add io.kotandem:kotandem-data:$version " +
                "to the :$module commonMain dependencies and rerun"
        )
    }
    if (!Regex("\\bval\\s+role\\s*=\\s*name\\b").containsMatchIn(text)) {
        throw CliRuntimeException("The scaffold subprojects role binding was not found; add kotandem-data dependency manually")
    }
    val anchor = anchors.single()
    val indent = anchor.groupValues[1]
    val line = "${indent}if (role == \"$module\") implementation(\"io.kotandem:kotandem-data:$version\")"
    val end = anchor.range.last + 1
    return text.substring(0, end) + "\n" + line + text.substring(end)
}
