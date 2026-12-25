package io.kotandem.gradle.plugin.generation

import java.io.File
import java.lang.reflect.InvocationTargetException
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.gradle.workers.WorkerExecutor

/**
 * Project Name: KoTandem
 * Class Name: KoTandemCodegenTask
 * Description: 在隔离类加载器中进程内执行代码生成器，省去逐任务派生子 JVM 的启动开销并保留可重定位缓存。
 */
@CacheableTask
abstract class KoTandemCodegenTask : DefaultTask() {
    @get:Classpath
    abstract val generatorClasspath: ConfigurableFileCollection

    @get:Input
    abstract val arguments: ListProperty<String>

    @get:Internal
    abstract val workingDirectory: DirectoryProperty

    @get:Inject
    abstract val workerExecutor: WorkerExecutor

    /** 将相对路径参数相对工程根解析后提交给类加载器隔离工作单元执行。 */
    @TaskAction
    fun generate() {
        val resolved = resolveCodegenArguments(workingDirectory.get().asFile, arguments.get())
        val queue = workerExecutor.classLoaderIsolation { spec ->
            spec.classpath.from(generatorClasspath)
        }
        queue.submit(KoTandemCodegenWorkAction::class.java) { parameters ->
            parameters.resolvedArguments.set(resolved)
        }
    }
}

/**
 * Project Name: KoTandem
 * Class Name: KoTandemCodegenParameters
 * Description: 向类加载器隔离的生成工作单元传递已解析参数列表。
 */
interface KoTandemCodegenParameters : WorkParameters {
    val resolvedArguments: ListProperty<String>
}

/**
 * Project Name: KoTandem
 * Class Name: KoTandemCodegenWorkAction
 * Description: 在独立类加载器内调用生成器入口，并串行化编译器解析环境初始化以避免并发竞争。
 */
abstract class KoTandemCodegenWorkAction : WorkAction<KoTandemCodegenParameters> {
    override fun execute() {
        val args = parameters.resolvedArguments.get().toTypedArray()
        val loader = Thread.currentThread().contextClassLoader
        val mainClass = Class.forName("io.kotandem.codegen.generator.MainKt", true, loader)
        val mainMethod = mainClass.getMethod("main", Array<String>::class.java)
        synchronized(codegenExecutionLock) {
            try {
                mainMethod.invoke(null, args)
            } catch (error: InvocationTargetException) {
                throw error.targetException ?: error
            }
        }
    }
}

/**
 * Project Name: KoTandem
 * Class Name: SyncContractBaselineTask
 * Description: 将最新生成的契约清单写回基线文件，省去人工复制构建产物路径的步骤。
 */
abstract class SyncContractBaselineTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val manifest: RegularFileProperty

    @get:OutputFile
    abstract val baseline: RegularFileProperty

    /** 仅在内容变化时写入契约基线，保留文件时间戳以减少无关重建。 */
    @TaskAction
    fun sync() {
        val source = manifest.get().asFile
        val target = baseline.get().asFile
        val content = source.readText()
        target.parentFile?.mkdirs()
        if (!target.isFile || target.readText() != content) {
            target.writeText(content)
        }
        logger.lifecycle("Updated contract baseline: ${target.path}")
    }
}

private val codegenExecutionLock = Any()

private val dataCodegenFlags = setOf(
    "--sql",
    "--repositories",
    "--transactions",
    "--declaratives",
    "--migrations",
)

/** 将生成器参数中的相对路径按根工程目录解析为规范绝对路径，保持非路径参数与输入缓存键不变。 */
internal fun resolveCodegenArguments(workingDirectory: File, arguments: List<String>): List<String> {
    if (arguments.isEmpty()) return arguments
    fun resolve(path: String): String {
        val candidate = File(path)
        return if (candidate.isAbsolute) candidate.normalize().path else File(workingDirectory, path).normalize().path
    }
    val result = arguments.toMutableList()
    when (arguments[0]) {
        "--contract-sources" -> {
            if (result.size > 1) result[1] = resolve(result[1])
            if (result.size > 2) result[2] = resolve(result[2])
            if (result.size > 6) result[6] = resolve(result[6])
        }
        "--contract-manifest", "--contract-check" -> {
            if (result.size > 1) result[1] = resolve(result[1])
            if (result.size > 2) result[2] = resolve(result[2])
        }
        "--assembly" -> {
            if (result.size > 2) result[2] = resolve(result[2])
        }
        "--mappers" -> {
            for (index in 2 until result.size) result[index] = resolve(result[index])
        }
        in dataCodegenFlags -> {
            if (result.size > 2) result[2] = resolve(result[2])
            if (result.size > 3) result[3] = resolve(result[3])
        }
        else -> {
            if (result.size > 0) result[0] = resolve(result[0])
            if (result.size > 4) result[4] = resolve(result[4])
        }
    }
    return result
}
