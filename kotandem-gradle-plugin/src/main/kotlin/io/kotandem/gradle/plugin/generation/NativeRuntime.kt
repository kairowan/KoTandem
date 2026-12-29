package io.kotandem.gradle.plugin.generation

import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.net.ssl.HttpsURLConnection
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.artifacts.MinimalExternalModuleDependency
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.plugin.mpp.Executable
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

/** 只在创建服务端 Native 可执行文件时选择运行库。默认入口不解析归档，也不注册互操作任务。 */
fun Project.serverExecutable(
    target: KotlinNativeTarget,
    bootstrap: String,
    sdk: String,
    ktor: Provider<MinimalExternalModuleDependency>,
    postgres: Boolean = false,
) {
    val profile = providers.gradleProperty("koRuntime").orElse("minimal").get()
    require(profile in setOf("minimal", "standard", "performance")) { "Invalid koRuntime" }
    val pg = providers.gradleProperty("koRuntimePostgres").orNull?.toBooleanStrict()
        ?: (profile == "performance" && postgres)
    require(!pg || (postgres && profile == "performance")) { "PostgreSQL readiness requires a performance PostgreSQL server" }
    // 与样例服务的 Linux ARM64 发布配置保持一致，减少小对象分配页的常驻开销。
    if (target.name == "linuxArm64") {
        target.binaries.withType(Executable::class.java).configureEach {
            if (it.buildType == NativeBuildType.RELEASE) it.binaryOption("fixedBlockPageSize", "4")
        }
    }
    if (profile == "minimal") {
        target.binaries.executable { entryPoint = "$bootstrap.main" }
        return
    }
    val feature = if (pg) "postgres" else "http"
    val name = "kotandem-runtime-$sdk-${target.name}-$profile-$feature.zip"
    val source = providers.gradleProperty("koRuntimeBundle").orNull
        ?: error("Set koRuntimeBundle to a local file or HTTPS URL for $name")
    val bundle = if (source.endsWith('/')) source + name else source
    val digest = providers.gradleProperty("koRuntimeSha256.${target.name}.$profile.$feature")
        .orElse(providers.gradleProperty("koRuntimeSha256")).orNull
    require(digest != null && digest.matches(Regex("[a-fA-F0-9]{64}"))) { "Set koRuntimeSha256 for $name" }
    val metadata = "format=1\nsdk=$sdk\ntarget=${target.name}\nprofile=$profile\nfeature=$feature\n"
    val offline = gradle.startParameter.isOffline
    val root = rootProject
    val folder = layout.buildDirectory.dir("kotandem/runtime/${target.name}/$profile-$feature")
    val pack = tasks.register("prepareKoTandemRuntime", PrepareNativeRuntime::class.java) { task ->
        if (bundle.startsWith("https://")) task.url.set(bundle)
        else task.archive.set(root.file(bundle))
        task.offline.set(offline)
        task.sha256.set(digest.lowercase())
        task.metadata.set(metadata)
        task.bootstrap.set(bootstrap)
        task.output.set(folder)
    }
    val main = target.compilations.getByName("main")
    main.defaultSourceSet.kotlin.srcDir(files(folder.map { it.dir("kotlin") }).builtBy(pack))
    main.defaultSourceSet.dependencies { implementation(ktor) }
    main.cinterops.create("rustTransport") {
        it.definitionFile.set(folder.map { it.file("rustTransport.def") })
        it.includeDirs(folder)
        tasks.named(it.interopProcessingTaskName).configure { task -> task.dependsOn(pack) }
    }
    val library = folder.map { it.file("libkotandem_transport.a") }
    target.binaries.executable {
        entryPoint = "$bootstrap.rustMain"
        linkerOpts(folder.get().file("libkotandem_transport.a").asFile.absolutePath)
        linkTaskProvider.configure {
            it.dependsOn(pack)
            it.inputs.file(library)
        }
    }
}

/**
 * Project Name: KoTandem
 * Class Name: PrepareNativeRuntime
 * Description: 从校验后的固定清单提取适配器和单一平台的静态库，禁止随归档执行构建脚本。
 */
abstract class PrepareNativeRuntime : DefaultTask() {
    @get:Optional @get:InputFile @get:PathSensitive(PathSensitivity.NONE)
    abstract val archive: RegularFileProperty
    @get:Optional @get:Input abstract val url: Property<String>
    @get:Input abstract val offline: Property<Boolean>
    @get:Input abstract val sha256: Property<String>
    @get:Input abstract val metadata: Property<String>
    @get:Input abstract val bootstrap: Property<String>
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction
    fun prepare() {
        val zip = archive.orNull?.asFile ?: temporaryDir.resolve("verified.zip").also {
            if (!it.isFile || it.length() !in 1..MAX_BYTES || digest(it) != sha256.get()) download(it)
        }
        require(zip.length() in 1..MAX_BYTES && digest(zip) == sha256.get()) { "Runtime SHA-256 mismatch" }
        val expected = setOf("runtime.properties", "rustTransport.def", "transport.h", "libkotandem_transport.a",
            "kotlin/NativeCall.kt", "kotlin/SocketLoop.kt", "kotlin/SocketEngine.kt", "kotlin/RustDriver.kt", "kotlin/RustLoop.kt")
        val dir = output.get().asFile
        ZipFile(zip).use { files ->
            val entries = files.entries().asSequence().toList()
            require(entries.size == expected.size && entries.map { it.name }.toSet() == expected)
            require(entries.all { it.size in 1..MAX_BYTES } && entries.sumOf { it.size } <= MAX_BYTES)
            val info = files.getInputStream(files.getEntry("runtime.properties")).bufferedReader().use { it.readText() }
            require(info == metadata.get()) { "Runtime SDK, target, profile or feature mismatch" }
            dir.resolve("kotlin").mkdirs()
            for (entry in entries) {
                files.getInputStream(entry).use { input ->
                    dir.resolve(entry.name).outputStream().use { input.copyTo(it) }
                }
            }
        }
        dir.resolve("kotlin/RustEntry.kt").writeText(
            """
            @file:OptIn(io.ktor.utils.io.InternalAPI::class)

            package ${bootstrap.get()}

            import io.kotandem.server.transport.rustEngine
            import kotlinx.coroutines.job

            fun rustMain(args: Array<String>) = startServer(args) {
                engine(rustEngine(scope.coroutineContext.job, 2))
            }
            """.trimIndent() + "\n",
        )
    }

    private fun digest(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun download(file: File) {
        require(!offline.get()) { "Runtime unavailable offline. Supply a local koRuntimeBundle." }
        val uri = URI(url.get())
        require(uri.scheme == "https" && uri.userInfo == null && uri.query == null && uri.fragment == null)
        val connection = uri.toURL().openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            require(connection.responseCode == 200) { "Runtime download failed" }
            val data = connection.inputStream.use { it.readNBytes(MAX_BYTES.toInt() + 1) }
            require(data.size in 1..MAX_BYTES)
            file.writeBytes(data)
        } finally {
            connection.disconnect()
        }
    }
}

private const val MAX_BYTES = 32L * 1024 * 1024
