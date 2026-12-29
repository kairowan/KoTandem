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

/** 找到为指定模块登记的 assembly(...) 块；支持显式模块绑定以及 application(...) 内的嵌套 assembly 块。 */
internal fun assemblyBlock(text: String, module: String): Pair<Int, Int>? {
    val direct = Regex("\\bassembly\\s*\\(\\s*project\\s*\\(\\s*\":?${Regex.escape(module)}\"\\s*\\)")
    val indirect = Regex("\\bassembly\\s*\\(\\s*${Regex.escape(module)}\\s*,")
    val appNested = if (Regex("\\bapplication\\s*\\(").containsMatchIn(text)) {
        Regex("\\bassembly\\s*(?:\\([^)]*\\))?\\s*\\{")
    } else {
        null
    }
    val match = direct.find(text) ?: indirect.find(text) ?: appNested?.find(text) ?: return null
    val open = if (text[match.range.last] == '{') match.range.last else text.indexOf('{', match.range.last + 1)
    if (open < 0) throw CliRuntimeException("Cannot find the assembly block for :$module")
    return open to matchingDelimiter(text, open)
}

/** 找到根构建中针对指定模块的 findProject(":module")?.let { ... } 块；未找到返回 null。 */
internal fun findServerLetBlock(text: String, module: String): Pair<Int, Int>? {
    val pattern = Regex("\\bfindProject\\s*\\(\\s*\":${Regex.escape(module)}\"\\s*\\)\\s*\\?\\.let\\s*\\{")
    val match = pattern.find(text) ?: return null
    val open = text.indexOf('{', match.range.first)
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
        val literalModule = literals.firstOrNull { it.startsWith(":") && it.drop(1).matches(Regex("[A-Za-z0-9_-]+")) }
            ?.drop(1)
        val variableModule = if (literalModule == null) {
            Regex("^\\s*([a-z][a-z0-9_-]*)\\s*,").find(call)?.groupValues?.get(1)
        } else null
        result.add((literalModule ?: variableModule) to packageName)
    }
    return result
}

/** 合并仓储或迁移注册与数据依赖变更，兼容根构建和独立模块两种布局。 */
internal fun planDataBuildEdits(
    module: String,
    original: String,
    registered: String,
    originalModule: String?,
): List<PlannedFile> {
    var build = registered
    var moduleBuild = originalModule
    val dependency = Regex("\\b(?:implementation|api|compileOnly)\\s*\\([^\\n)]*kotandem-data")
    if (!dependency.containsMatchIn(build) && !dependency.containsMatchIn(moduleBuild.orEmpty())) {
        val version = Regex("\\bsdkVersion\\s*=\\s*\"([A-Za-z0-9_.+-]+)\"").find(build)?.groupValues?.get(1)
            ?: throw CliRuntimeException(
                "Add io.kotandem:kotandem-data to the :$module commonMain dependencies and rerun " +
                    "(sdkVersion was not found in build.gradle.kts)"
            )
        if (moduleBuild != null) {
            moduleBuild = insertModuleDataDependency(moduleBuild, version)
        } else {
            build = insertDataDependency(build, module, version)
        }
    }
    return buildList {
        if (build != original) add(PlannedFile("build.gradle.kts", build, original))
        if (moduleBuild != null && moduleBuild != originalModule) {
            add(PlannedFile("$module/build.gradle.kts", moduleBuild, originalModule))
        }
    }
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

/** 在分模块构建脚本的 commonMain 依赖块中加入 kotandem-data，已有依赖时由调用方跳过。 */
internal fun insertModuleDataDependency(text: String, version: String): String {
    val anchors = Regex("(?m)^([ \\t]*)implementation\\(libs\\.coroutines\\)[ \\t]*$").findAll(text).toList()
    if (anchors.size != 1) {
        throw CliRuntimeException(
            "Cannot locate commonMain dependency line in module build; add io.kotandem:kotandem-data:$version manually"
        )
    }
    val anchor = anchors.single()
    val indent = anchor.groupValues[1]
    val notation = when {
        "io.github.kairowan:kotandem-bom" in text -> "\"io.github.kairowan:kotandem-data\""
        "kotandem-bom" in text -> "\"io.kotandem:kotandem-data\""
        else -> "\"io.kotandem:kotandem-data:$version\""
    }
    val line = "${indent}implementation($notation)\n"
    return text.substring(0, anchor.range.first) + line + text.substring(anchor.range.first)
}
