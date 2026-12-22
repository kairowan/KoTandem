import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtPsiFactory

buildscript {
    repositories { mavenCentral() }
    dependencies { classpath("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.4.10") }
}

/**
 * Project Name: KoTandem
 * Class Name: CheckStandards
 * Description: 解析手写 Kotlin 声明，在编译前报告类描述、包路径和导入违规。
 */
abstract class CheckStandards : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input
    abstract val applicationPackage: Property<String>

    @get:Internal
    abstract val workspace: DirectoryProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    // 只在构建工具中使用 PSI。升级 Kotlin 时同步验证环境初始化和具名声明解析。
    @OptIn(org.jetbrains.kotlin.K1Deprecation::class, CompilerConfiguration.Internals::class)
    @TaskAction
    fun verify() {
        val disposable = Disposer.newDisposable()
        try {
            val environment = KotlinCoreEnvironment.createForProduction(
                disposable, CompilerConfiguration(), EnvironmentConfigFiles.JVM_CONFIG_FILES
            )
            val parser = KtPsiFactory(environment.project, false)
            val errors = mutableListOf<String>()
            val app = applicationPackage.get()
            val base = app.ifEmpty { "io.kotandem" }
            val packagePattern = Regex(Regex.escape(base) + """(\.[a-z][a-z0-9]*){2,}""")
            for (source in sources.files.sorted()) {
                val path = source.relativeTo(workspace.get().asFile).invariantSeparatorsPath
                val file = parser.createFile(source.name, source.readText().replace("\r\n", "\n"))
                val declarations = PsiTreeUtil.findChildrenOfType(file, KtClassOrObject::class.java)
                val topLevelTypes = file.declarations.filterIsInstance<KtClassOrObject>()
                    .filter { it.nameIdentifier != null }
                val allowShortKDoc = path.endsWith(".kt") && topLevelTypes.size > 1
                for (type in declarations) {
                    val name = type.name ?: continue
                    if (type is KtEnumEntry || type.nameIdentifier == null) continue
                    val fields = type.docComment?.text.orEmpty().removePrefix("/**").removeSuffix("*/")
                        .lines().map { it.trim().removePrefix("*").trim() }.filter { it.isNotEmpty() }
                    val shortForm = allowShortKDoc && type in topLevelTypes && fields.take(3).none {
                        it.startsWith("Project Name") || it.startsWith("Class Name") || it.startsWith("Description:")
                    }
                    val valid = if (shortForm) {
                        val summary = fields.firstOrNull().orEmpty()
                        !summary.startsWith("@") && isDescription(summary, name)
                    } else {
                        fields.getOrNull(0) == "Project Name: KoTandem" &&
                            fields.getOrNull(1) == "Class Name: $name" &&
                            fields.getOrNull(2)?.startsWith("Description: ") == true &&
                            isDescription(fields[2].removePrefix("Description: ").trim(), name)
                    }
                    if (!valid) {
                        val line = file.text.take(type.textOffset).count { it == '\n' } + 1
                        val rule = if (shortForm) {
                            "须直接说明类型职责"
                        } else {
                            "须依次填写 Project Name: KoTandem、Class Name: $name、Description: 具体职责"
                        }
                        errors.add("$path:$line  $name 的 KDoc $rule")
                    }
                }
                if (file.importDirectives.any { it.isAllUnder }) errors.add("$path  禁止星号导入")
                if ("/src/commonMain/" in path && file.importDirectives.any {
                        it.importedFqName?.asString()?.substringBefore('.') in setOf("java", "javax", "android", "platform")
                    }) {
                    errors.add("$path  commonMain 不允许导入平台类型")
                }
                if (!path.endsWith(".kt")) continue
                val pkg = file.packageFqName.asString()
                val expected = path.substringAfter("/kotlin/", "").substringBeforeLast('/', "").replace('/', '.')
                if (expected != pkg || !pkg.matches(packagePattern)) {
                    errors.add("$path  包名 $pkg 应以 $base 开头、包含模块与职责并匹配 kotlin/ 下的目录")
                }
                val module = path.substringBeforeLast("/src/").substringAfterLast('/')
                val prefix = when {
                    app.isNotEmpty() -> "$app.$module."
                    path.startsWith("examples/engineering/") -> "io.kotandem.example.engineering.$module."
                    module.startsWith("kotandem-") -> "io.kotandem." + module.removePrefix("kotandem-").replace('-', '.') + "."
                    else -> null
                }
                if (prefix != null && !pkg.startsWith(prefix)) {
                    errors.add("$path  包名必须以 $prefix 开头并包含职责子包")
                }
            }
            check(sources.files.isNotEmpty()) { "未找到 Kotlin 源文件" }
            if (errors.isNotEmpty()) throw GradleException(errors.joinToString("\n"))
            report.get().asFile.writeText("Checked ${sources.files.size} Kotlin files\n")
        } finally {
            Disposer.dispose(disposable)
        }
    }

    private fun isDescription(value: String, name: String): Boolean =
        value !in setOf("", name, "TODO", "待补充", "...")
}

val repo = requireNotNull(buildscript.sourceFile).parentFile.parentFile
val applicationNamespace = extensions.extraProperties.properties["kotandemApplicationPackage"] as? String
val checkStandards = tasks.register<CheckStandards>("checkStandards") {
    group = "verification"
    workspace.set(repo)
    applicationPackage.set(applicationNamespace.orEmpty())
    sources.from(fileTree(repo) {
        include("**/*.kt", "**/*.kts")
        exclude("**/build/**", "**/.*/**", "**/node_modules/**")
        // CLI 创建的独立工程在自己的构建中按应用包名检查。
        exclude { entry ->
            entry.isDirectory && entry.file.resolve(".kotandem-home").isFile &&
                entry.file.resolve("tools/standards.gradle.kts").isFile
        }
    })
    report.set(layout.buildDirectory.file("reports/standards/result.txt"))
}
allprojects {
    tasks.matching { it.name == "check" || it.name.startsWith("compileKotlin") || it.name.startsWith("compileTestKotlin") }.configureEach {
        dependsOn(checkStandards)
    }
}
