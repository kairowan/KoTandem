package io.kotandem.gradle.plugin.generation

import java.util.Properties
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Usage
import org.gradle.api.file.Directory
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskProvider
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/** 在构建期隔离生成器类路径，应用运行时无需加载 Gradle 或编译器。 */
class KoTandemPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val metadata = loadPluginMetadata()
        val autoCodegen = project.providers.gradleProperty("kotandem.autoCodegen").orNull != "false"
        val tools = project.configurations.create("kotandemGenerator") {
            it.isCanBeConsumed = false
            it.attributes.attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
            if (autoCodegen && metadata != null && !metadata.second.endsWith("-SNAPSHOT")) {
                it.defaultDependencies { deps ->
                    deps.add(project.dependencies.create("${metadata.first}:kotandem-codegen:${metadata.second}"))
                }
            }
        }
        project.extensions.add("kotandem", KoTandemExtension(project, tools))
    }

    private fun loadPluginMetadata(): Pair<String, String>? {
        val stream = KoTandemPlugin::class.java.classLoader.getResourceAsStream("META-INF/kotandem-plugin.properties")
            ?: return null
        val properties = Properties().apply { stream.use(::load) }
        val group = properties.getProperty("group")?.trim().orEmpty()
        val version = properties.getProperty("version")?.trim().orEmpty()
        if (group.isEmpty() || version.isEmpty()) return null
        return group to version
    }
}

/** 在应用根工程声明接口和模块装配，按消费模块连接生成源码。 */
class KoTandemExtension internal constructor(private val root: Project, private val tools: Configuration) {
    private val aliases = mutableMapOf<String, TaskProvider<Task>>()
    private val generatedNames = mutableSetOf<Pair<Project, String>>()
    private val compatibilityContracts = mutableSetOf<Project>()
    private val mapperTargets = mutableSetOf<Project>()

    private val registrations = mutableMapOf<Project, MutableMap<String, Set<String>>>()

    /** 返回指定契约已登记的接口全名和匿名路由，供构建期协议检查使用。 */
    fun registeredApis(contract: Project): Map<String, Set<String>> = registrations[contract].orEmpty().toMap()

    /**
     * 按目录约定自动发现契约接口、契约基线、仓储、迁移、命名 SQL、声明式服务与映射器，
     * 省去每次新增接口或仓储时手工编辑根构建脚本的步骤；仍支持可选 [Assembly] 装配块。
     */
    fun application(
        packageName: String,
        contract: Project,
        client: Project,
        server: Project? = null,
        configure: KoTandemApplicationConfig.() -> Unit = {},
    ) {
        require(packageName.matches(Regex("[a-z][a-z0-9]*(\\.[a-z][a-z0-9]*)+"))) {
            "Invalid application package: $packageName"
        }
        val config = KoTandemApplicationConfig(packageName, client.name, server?.name).apply(configure)
        val contractSources = contract.file("src/commonMain/kotlin")
        for (api in discoverContractApis(contractSources, config.apiPackage)) {
            rpc(
                api = api,
                contract = contract,
                client = client,
                server = server,
                proxyPackage = config.proxyPackage,
                bindingPackage = config.bindingPackage,
            )
        }
        val baseline = config.compatibilityBaseline
        if (baseline != null && contract.file(baseline).isFile) {
            compatibility(contract, baseline)
        }
        if (server != null) {
            val serverPackage = "$packageName.${server.name}"
            val serverKotlin = server.file("src/commonMain/kotlin")
            if (config.discoverRepositories) {
                val persistence = "$serverPackage.persistence"
                if (directoryHasKotlinAnnotation(serverKotlin.resolve(persistence.replace('.', '/')), listOf("@Entity", "@Repository"))) {
                    repositories(server, persistence)
                }
            }
            if (config.discoverMigrations && directoryHasSqlFiles(server.file("sql"))) {
                migrations(server, "$serverPackage.migration")
            }
            if (config.discoverSql && directoryHasSqlFiles(server.file("src/commonMain/sql"))) {
                sql(server, "$serverPackage.query")
            }
            if (config.discoverDeclaratives) {
                val service = "$serverPackage.service"
                val serviceDir = serverKotlin.resolve(service.replace('.', '/'))
                val declarativeMarks = listOf("@Cacheable", "@CacheEvict", "@RateLimit", "@Audit", "@Scheduled")
                if (directoryHasKotlinAnnotation(serviceDir, declarativeMarks)) {
                    declaratives(server, service)
                } else if (directoryHasKotlinAnnotation(serviceDir, listOf("@Transactional"))) {
                    transactions(server, service)
                }
            }
            if (config.discoverMappers && directoryHasKotlinAnnotation(serverKotlin, listOf("@Mapper"))) {
                mappers(server, "$serverPackage.mapping")
            }
            config.assemblyBlock?.let { block ->
                assembly(server, "$serverPackage.bootstrap", sourceSet = config.assemblySourceSet, configure = block)
            }
        }
    }

    /** 从显式契约生成请求、代理和绑定。仅客户端目标可以省略服务端。 */
    fun rpc(
        api: String,
        contract: Project,
        client: Project,
        server: Project?,
        proxyPackage: String,
        bindingPackage: String,
        anonymousRoutes: Set<String> = emptySet(),
    ) {
        require(api.matches(Regex("([a-z][a-z0-9]*\\.)+[A-Z][a-zA-Z0-9]*"))) { "Invalid API: $api" }
        val source = contract.file("src/commonMain/kotlin/${api.replace('.', '/')}.kt")
        val contractSources = contract.file("src/commonMain/kotlin")
        val output = root.layout.buildDirectory.dir("generated/kotandem/$api")
        val arguments = listOf(
            "--contract-sources", root.relativePath(contractSources),
            root.relativePath(source), api, proxyPackage, bindingPackage, root.relativePath(output.get()),
        ) + anonymousRoutes.sorted()
        registrations.getOrPut(contract) { mutableMapOf() }[api] = anonymousRoutes.toSet()
        val simple = api.substringAfterLast('.')
        require(generatedNames.add(client to "$proxyPackage.Remote$simple")) {
            "Duplicate client proxy for $api, choose a distinct proxyPackage"
        }
        require(server == null || generatedNames.add(server to "$bindingPackage.bind$simple")) {
            "Duplicate server binding for $api, choose a distinct bindingPackage"
        }
        val task = registerCodegenTask("generateRpc.$api") {
            it.inputs.dir(contractSources).withPathSensitivity(PathSensitivity.RELATIVE)
            it.inputs.file(source).withPathSensitivity(PathSensitivity.RELATIVE)
            it.outputs.dir(output)
            it.arguments.set(arguments)
        }
        // 保留原有短命令，跨包同名时聚合所有同名接口。消费模块只依赖各自的生成任务。
        aliases.getOrPut(simple) {
            root.tasks.register("generate$simple") { it.group = "kotandem" }
        }.configure { it.dependsOn(task) }
        attach(contract, "commonMain", output.map { it.dir("contract") }, task)
        attach(client, "commonMain", output.map { it.dir("client") }, task)
        if (server != null) attach(server, "commonMain", output.map { it.dir("server") }, task)
    }

    /** 生成源码级契约清单并检查其相对基线的兼容性；同时注册一键同步基线任务。 */
    fun compatibility(contract: Project, baseline: String = "contract.json") {
        require(compatibilityContracts.add(contract)) {
            "Contract compatibility is already registered for ${contract.path}"
        }
        require(baseline.isNotBlank()) { "Contract baseline path must not be blank" }
        val suffix = contract.path.split(':', '-').filter { it.isNotBlank() }
            .joinToString("") { it.replaceFirstChar(Char::uppercase) }.ifEmpty { "Root" }
        val sources = contract.file("src/commonMain/kotlin")
        val manifest = contract.layout.buildDirectory.file("reports/contract-manifest.json")
        val baselineFile = contract.file(baseline)
        val apiNames: Provider<List<String>> = root.provider {
            registrations[contract].orEmpty().keys.sorted()
        }
        val manifestArguments = ContractManifestArguments(
            sources = root.relativePath(sources),
            output = root.relativePath(manifest.get().asFile),
            apis = apiNames,
        )
        val generate = registerCodegenTask("generate${suffix}Manifest") {
            it.description = "Generate the source-level contract manifest for ${contract.path}"
            it.inputs.files(contract.fileTree(sources) { tree -> tree.include("**/*.kt") })
                .withPathSensitivity(PathSensitivity.RELATIVE)
            it.inputs.property("apis", apiNames)
            it.outputs.file(manifest)
            it.arguments.set(root.provider { manifestArguments.asArguments().toList() })
        }
        val check = registerCodegenTask("check${suffix}Compatibility", group = "verification") {
            it.description = "Check the source-level contract manifest for ${contract.path}"
            it.dependsOn(generate)
            it.inputs.files(baselineFile, manifest).withPathSensitivity(PathSensitivity.RELATIVE)
            it.arguments.set(
                listOf(
                    "--contract-check",
                    root.relativePath(baselineFile),
                    root.relativePath(manifest.get().asFile),
                ),
            )
        }
        root.tasks.register("sync${suffix}Baseline", SyncContractBaselineTask::class.java) {
            it.group = "kotandem"
            it.description = "Update the contract compatibility baseline from the generated manifest for ${contract.path}"
            it.dependsOn(generate)
            it.manifest.set(manifest)
            it.baseline.set(baselineFile)
        }
        contract.tasks.matching { it.name == "jvmTest" }.configureEach { it.dependsOn(check) }
    }

    /** 每个目标模块登记一个静态依赖图。仅在对应源集被编译时执行生成。 */
    fun assembly(
        target: Project,
        packageName: String,
        sourceSet: String = "commonMain",
        configure: Assembly.() -> Unit,
    ) {
        val arguments = Assembly().apply(configure).arguments.toList()
        val output = target.layout.buildDirectory.dir("generated/kotandem/assembly")
        val destination = root.relativePath(output.get())
        // 生成器配置和执行任务必须属于同一工程，避免并行保存配置缓存时跨工程解析类路径。
        val suffix = target.path.split(':', '-').joinToString("") { it.replaceFirstChar(Char::uppercase) }
        val task = registerCodegenTask("generate${suffix}Assembly") {
            it.outputs.dir(output)
            it.arguments.set(listOf("--assembly", packageName, destination) + arguments)
        }
        attach(target, sourceSet, output, task)
    }

    /** 将模块的 src/commonMain/sql 独立查询生成为事务内的类型化挂起调用。 */
    fun sql(target: Project, packageName: String) {
        generateData(target, packageName, "sql", "src/commonMain/sql")
    }

    /** 仅解析指定包目录内的实体与仓储接口，不扫描应用或依赖的其他源码。 */
    fun repositories(target: Project, packageName: String) {
        require(packageName.matches(Regex("[a-z][a-z0-9]*(\\.[a-z][a-z0-9]*)+"))) { "Invalid persistence package" }
        generateData(target, packageName, "repositories", "src/commonMain/kotlin/${packageName.replace('.', '/')}")
    }

    /** 为指定服务包的事务方法生成无反射的接口包装类。 */
    fun transactions(target: Project, packageName: String) {
        require(packageName.matches(Regex("[a-z][a-z0-9]*(\\.[a-z][a-z0-9]*)+"))) { "Invalid transaction package" }
        generateData(target, packageName, "transactions", "src/commonMain/kotlin/${packageName.replace('.', '/')}")
    }

    /** 为指定服务包生成含授权、限流、缓存、事务、提交后失效与审计的声明式包装类，以及 @Scheduled 注册器。 */
    fun declaratives(target: Project, packageName: String) {
        require(packageName.matches(Regex("[a-z][a-z0-9]*(\\.[a-z][a-z0-9]*)+"))) { "Invalid declarative package" }
        generateData(target, packageName, "declaratives", "src/commonMain/kotlin/${packageName.replace('.', '/')}")
    }

    /** 将模块 sql 目录下已审核的版本脚本编入应用，构建时不访问数据库。 */
    fun migrations(target: Project, packageName: String) {
        generateData(target, packageName, "migrations", "sql")
    }

    /** 独立生成 sql/<variant> 内的版本清单，不与默认清单混合编号。 */
    fun migrations(target: Project, packageName: String, variant: String) {
        require(variant.matches(Regex("[a-z][a-z0-9]*"))) { "Invalid migration variant" }
        generateData(target, packageName, "migrations", "sql/$variant", variant.replaceFirstChar(Char::uppercase))
    }

    /** 从模块源根解析显式 @Mapper 接口与 DTO，在 commonMain 生成无反射实现类。 */
    fun mappers(target: Project, packageName: String, sourceRoot: String = "src/commonMain/kotlin") {
        mappers(target, packageName, listOf(sourceRoot))
    }

    /** 从多个相对目标模块的源根解析映射接口与 DTO，生成实现类到指定包并接入 commonMain。 */
    fun mappers(target: Project, packageName: String, sourceRoots: List<String>) {
        require(packageName.matches(Regex("[a-z][a-z0-9]*(\\.[a-z][a-z0-9]*)+"))) { "Invalid mapper package" }
        require(
            sourceRoots.isNotEmpty() && sourceRoots.none { it.isBlank() } && sourceRoots.distinct().size == sourceRoots.size,
        ) { "Mapper source roots must be non-empty and distinct" }
        require(mapperTargets.add(target)) { "Mapper generation is already registered for ${target.path}" }
        val sources = sourceRoots.map { target.file(it) }
        val output = target.layout.buildDirectory.dir("generated/kotandem/mappers")
        val arguments = listOf("--mappers", packageName, root.relativePath(output.get())) +
            sources.map { root.relativePath(it) }
        val suffix = target.path.split(':', '-').joinToString("") { it.replaceFirstChar(Char::uppercase) }
        val task = registerCodegenTask("generate${suffix}Mappers") {
            it.inputs.files(sources.map { source -> target.fileTree(source) { tree -> tree.include("**/*.kt") } })
                .withPathSensitivity(PathSensitivity.RELATIVE)
            it.outputs.dir(output)
            it.arguments.set(arguments)
        }
        attach(target, "commonMain", output, task)
    }

    private fun generateData(target: Project, packageName: String, kind: String, path: String, variant: String = "") {
        val source = target.file(path)
        val output = target.layout.buildDirectory.dir("generated/kotandem/$kind$variant")
        val arguments = listOf("--$kind", packageName, root.relativePath(source), root.relativePath(output.get()))
        val suffix = target.path.split(':', '-').joinToString("") { it.replaceFirstChar(Char::uppercase) }
        val task = registerCodegenTask("generate$suffix${kind.replaceFirstChar(Char::uppercase)}$variant") {
            it.inputs.dir(source).withPathSensitivity(PathSensitivity.RELATIVE)
            it.outputs.dir(output)
            it.arguments.set(arguments)
        }
        attach(target, "commonMain", output, task)
    }

    private fun registerCodegenTask(
        name: String,
        group: String = "kotandem",
        configure: (KoTandemCodegenTask) -> Unit,
    ): TaskProvider<KoTandemCodegenTask> = root.tasks.register(name, KoTandemCodegenTask::class.java) {
        it.group = group
        it.generatorClasspath.from(tools)
        it.workingDirectory.set(root.layout.projectDirectory)
        configure(it)
    }

    private fun attach(
        consumer: Project,
        name: String,
        path: Provider<Directory>,
        task: TaskProvider<KoTandemCodegenTask>,
    ) {
        val sources = consumer.files(path).builtBy(task)
        consumer.pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
            val kotlin = consumer.extensions.getByType(KotlinMultiplatformExtension::class.java)
            kotlin.sourceSets.matching { it.name == name }.configureEach { it.kotlin.srcDir(sources) }
        }
    }
}

/** 记录受限的符号名与依赖顺序，不接受内联 Kotlin 表达式。 */
class Assembly internal constructor() {
    internal val arguments = mutableListOf<String>()

    /** 生成类型键，实例由入口根据启动配置提供。 */
    fun input(name: String, type: String, id: String = name) {
        arguments.addAll(listOf("input", name, type, id, "", "", "0"))
    }

    /** 工厂按参数顺序接收依赖。替换要求原名称、类型和稳定 ID 一致。 */
    fun bind(
        name: String,
        type: String,
        factory: String,
        vararg dependencies: String,
        id: String = name,
        close: String = "",
        replace: Boolean = false,
    ) {
        arguments.addAll(listOf(if (replace) "replace" else "bind", name, type, id, factory, close, dependencies.size.toString()))
        arguments.addAll(dependencies)
    }
}
