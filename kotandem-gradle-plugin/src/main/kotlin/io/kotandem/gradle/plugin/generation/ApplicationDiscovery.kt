package io.kotandem.gradle.plugin.generation

import java.io.File
import java.nio.file.Files

/**
 * Project Name: KoTandem
 * Class Name: KoTandemApplicationConfig
 * Description: 描述基于目录约定的全栈应用自动发现选项，让开发者无需为每个接口或仓储重复手写 Gradle 登记。
 */
class KoTandemApplicationConfig internal constructor(
    packageName: String,
    clientModuleName: String,
    serverModuleName: String?,
) {
    /** 共享契约接口所在根包，默认扫描 `<packageName>.contract.api`。 */
    var apiPackage: String = "$packageName.contract.api"

    /** 生成客户端代理的目标包。 */
    var proxyPackage: String = "$packageName.$clientModuleName.proxy"

    /** 生成服务端路由绑定的目标包。 */
    var bindingPackage: String = "$packageName.${serverModuleName ?: "server"}.routing"

    /** 契约兼容性基线路径，设为 null 可关闭自动兼容检查。 */
    var compatibilityBaseline: String? = "contract.json"

    /** 是否在发现持久化包时自动登记仓储生成。 */
    var discoverRepositories: Boolean = true

    /** 是否在发现 sql 目录时自动登记版本迁移清单生成。 */
    var discoverMigrations: Boolean = true

    /** 是否在发现 src/commonMain/sql 目录时自动登记命名 SQL 生成。 */
    var discoverSql: Boolean = true

    /** 是否在服务包出现声明式或调度注解时自动登记声明式包装生成。 */
    var discoverDeclaratives: Boolean = true

    /** 是否在服务端源码出现 @Mapper 注解时自动登记映射器生成。 */
    var discoverMappers: Boolean = true

    /** 服务端静态装配目标源集，默认 commonMain。 */
    var assemblySourceSet: String = "commonMain"

    internal var assemblyBlock: (Assembly.() -> Unit)? = null

    /** 可选补充服务端静态依赖装配块。 */
    fun assembly(sourceSet: String = assemblySourceSet, configure: Assembly.() -> Unit) {
        assemblySourceSet = sourceSet
        assemblyBlock = configure
    }
}

private val contractEndpointAnnotations = listOf(
    "@RpcMethod",
    "@StreamMethod",
    "@Get",
    "@Post",
    "@Put",
    "@Patch",
    "@Delete",
)

private val repositoryAnnotations = listOf("@Entity", "@Repository")
private val declarativeAnnotations = listOf(
    "@Cacheable",
    "@CacheEvict",
    "@RateLimit",
    "@Audit",
    "@PublishChange",
    "@Scheduled",
)
private val transactionAnnotations = listOf("@Transactional")
private val mapperAnnotations = listOf("@Mapper")
private val packageDeclarationPattern = Regex("(?m)^\\s*package\\s+([a-z][a-z0-9]*(?:\\.[a-z][a-z0-9]*)+)\\b")
private val topLevelInterfacePattern = Regex(
    "(?m)^(?:(?:internal|public|sealed|fun)\\s+)*interface\\s+([A-Z][A-Za-z0-9]*)\\b",
)

/** 扫描约定契约目录中的接口源文件，按稳定字典序返回包含端点注解的顶层接口全名。 */
internal fun discoverContractApis(sourceRoot: File, apiPackage: String): List<String> {
    val apiDirectory = File(sourceRoot, apiPackage.replace('.', '/'))
    if (!apiDirectory.isDirectory) return emptyList()
    val discovered = linkedSetOf<String>()
    for (file in sortedKotlinFiles(apiDirectory)) {
        val code = stripCommentsAndStrings(file.readText())
        if (contractEndpointAnnotations.none { it in code }) continue
        val declaredPackage = packageDeclarationPattern.find(code)?.groupValues?.get(1) ?: continue
        if (declaredPackage != apiPackage && !declaredPackage.startsWith("$apiPackage.")) continue
        val expectedFileName = file.nameWithoutExtension
        val interfaces = topLevelInterfacePattern.findAll(code).map { it.groupValues[1] }.toList()
        val selected = if (expectedFileName in interfaces) {
            listOf(expectedFileName)
        } else {
            interfaces
        }
        for (name in selected) {
            discovered.add("$declaredPackage.$name")
        }
    }
    return discovered.sorted()
}

/** 检查目录下是否存在任一包含指定注解的 Kotlin 源文件。 */
internal fun directoryHasKotlinAnnotation(directory: File, annotations: List<String>): Boolean {
    if (!directory.isDirectory) return false
    return sortedKotlinFiles(directory).any { file ->
        val code = stripCommentsAndStrings(file.readText())
        annotations.any { it in code }
    }
}

/** 检查目录下是否存在至少一个 SQL 文件。 */
internal fun directoryHasSqlFiles(directory: File): Boolean {
    if (!directory.isDirectory) return false
    return directory.walkTopDown()
        .onEnter { !Files.isSymbolicLink(it.toPath()) }
        .any { it.isFile && !Files.isSymbolicLink(it.toPath()) && it.extension == "sql" }
}

private fun sortedKotlinFiles(directory: File): List<File> =
    directory.walkTopDown()
        .onEnter { !Files.isSymbolicLink(it.toPath()) }
        .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) && it.extension == "kt" }
        .sortedBy { it.relativeTo(directory).invariantSeparatorsPath }
        .toList()

/** 移除 Kotlin 源码中的注释与字符串字面量，避免把注释示例误识别为真实注解或接口声明。 */
internal fun stripCommentsAndStrings(source: String): String {
    val out = StringBuilder(source.length)
    var index = 0
    val length = source.length
    while (index < length) {
        val current = source[index]
        val next = if (index + 1 < length) source[index + 1] else '\u0000'
        when {
            current == '/' && next == '/' -> {
                index += 2
                while (index < length && source[index] != '\n') index++
            }
            current == '/' && next == '*' -> {
                index += 2
                var depth = 1
                while (index < length && depth > 0) {
                    val ch = source[index]
                    val ahead = if (index + 1 < length) source[index + 1] else '\u0000'
                    when {
                        ch == '/' && ahead == '*' -> {
                            depth++
                            index += 2
                        }
                        ch == '*' && ahead == '/' -> {
                            depth--
                            index += 2
                        }
                        ch == '\n' -> {
                            out.append('\n')
                            index++
                        }
                        else -> index++
                    }
                }
            }
            current == '"' && index + 2 < length && source[index + 1] == '"' && source[index + 2] == '"' -> {
                index += 3
                while (index < length) {
                    if (source[index] == '"' && index + 2 < length &&
                        source[index + 1] == '"' && source[index + 2] == '"'
                    ) {
                        index += 3
                        break
                    }
                    if (source[index] == '\n') out.append('\n')
                    index++
                }
            }
            current == '"' -> {
                index++
                while (index < length) {
                    val ch = source[index]
                    if (ch == '\\' && index + 1 < length) {
                        index += 2
                    } else if (ch == '"') {
                        index++
                        break
                    } else {
                        if (ch == '\n') out.append('\n')
                        index++
                    }
                }
            }
            current == '\'' -> {
                index++
                while (index < length) {
                    val ch = source[index]
                    if (ch == '\\' && index + 1 < length) {
                        index += 2
                    } else if (ch == '\'') {
                        index++
                        break
                    } else {
                        index++
                    }
                }
            }
            else -> {
                out.append(current)
                index++
            }
        }
    }
    return out.toString()
}
