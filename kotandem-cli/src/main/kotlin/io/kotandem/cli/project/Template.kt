package io.kotandem.cli.project

private val placeholderPattern = Regex("@[A-Za-z]+@")

/** 读取类路径中的稳定模板，并用已校验的安全值替换占位符。 */
internal fun template(name: String, values: Map<String, String>): String {
    val stream = Thread.currentThread().contextClassLoader.getResourceAsStream("templates/$name.tpl")
        ?: throw CliRuntimeException("Missing template $name")
    var text = stream.bufferedReader().use { it.readText() }
    for ((key, value) in values) {
        if ('\u0000' in value) throw CliRuntimeException("Invalid template value for $key")
        text = text.replace("@$key@", value)
    }
    if (placeholderPattern.containsMatchIn(text)) {
        throw CliRuntimeException("Unresolved placeholder in template $name")
    }
    return text
}

/** 只允许用新模板升级内容完全匹配的旧模板，写入时由 applyPlan 再次核对原文。 */
internal fun KoTandemProject.planTemplate(
    path: String,
    name: String,
    values: Map<String, String>,
    replaceTemplate: String? = null,
): PlannedFile {
    val content = template(name, values)
    val existing = readExisting(root, path)
    if (existing == null || existing == content) return PlannedFile(path, content)
    if (replaceTemplate != null && existing == template(replaceTemplate, values)) {
        return PlannedFile(path, content, existing)
    }
    throw CliRuntimeException("Refusing to overwrite existing file: $path")
}
