package io.kotandem.cli.project

private val kotlinKeywords = setOf(
    "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface", "is",
    "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias", "typeof",
    "val", "var", "when", "while",
)
private val packagePattern = Regex("[a-z][a-z0-9]*(\\.[a-z][a-z0-9]*)+")
private val featurePattern = Regex("[a-z][a-z0-9]{0,31}")
private val repositoryPattern = Regex("[A-Z][A-Za-z0-9]{0,31}")
private val migrationPattern = Regex("[a-z][a-z0-9_]{0,47}")

/** 校验项目或应用的 Kotlin 包名，禁止保留字与路径片段。 */
internal fun validPackage(value: String): Boolean =
    packagePattern.matches(value) && value.split('.').none { it in kotlinKeywords }

/** 验证 CLI 功能名使用小写标识符，避免生成路径或类型名需要转义。 */
internal fun validFeatureName(value: String): Boolean = featurePattern.matches(value) && value !in kotlinKeywords

/** 验证仓储类型名使用大驼峰标识符。 */
internal fun validRepositoryName(value: String): Boolean = repositoryPattern.matches(value)

/** 验证迁移名称使用小写字母、数字和下划线，且不能以数字开头。 */
internal fun validMigrationName(value: String): Boolean = migrationPattern.matches(value)

/** 判断小写标识符是否是 Kotlin 保留字，供生成与校验共用。 */
internal fun isKotlinKeyword(value: String): Boolean = value in kotlinKeywords

/** 将生成器接受的大驼峰名称转换为安全的蛇形 SQL 标识符。 */
internal fun snakeCase(value: String): String = buildString {
    for ((index, char) in value.withIndex()) {
        if (!char.isUpperCase()) {
            append(char)
            continue
        }
        val previous = value.getOrNull(index - 1)
        val next = value.getOrNull(index + 1)
        if (index > 0 && (previous?.isLowerCase() == true || previous?.isDigit() == true ||
                next?.isLowerCase() == true)) append('_')
        append(char.lowercaseChar())
    }
}.lowercase()
