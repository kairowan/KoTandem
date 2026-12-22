package io.kotandem.core.lifecycle

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** 类型化依赖键，生产者与消费者共享同一个键对象，名称仅用于诊断和冲突检查。 */
class ModuleKey<T : Any>(val id: String) {
    init {
        require(id.isNotBlank()) { "Empty module ID" }
    }
}

/** 已装配实例的只读视图。工厂只能访问自己声明的上游，业务对象直接接收构造参数。 */
class Services internal constructor(
    private val values: Map<ModuleKey<*>, Any>,
    private val allowed: Set<ModuleKey<*>>,
) {
    /** 按键取得当前应用内唯一的实例。未声明的依赖或已关闭的作用域会失败。 */
    operator fun <T : Any> get(key: ModuleKey<T>): T {
        require(key in allowed) { "Undeclared dependency: ${key.id}" }
        // 注册时键与工厂返回类型共用不变的 T，禁止同名键替换不同类型。
        @Suppress("UNCHECKED_CAST")
        return checkNotNull(values[key]) { "Inactive module: ${key.id}" } as T
    }
}

/** 启动计划的一项，工厂成功后才将对应的释放动作交给应用。 */
internal class Definition(
    val dependencies: Set<ModuleKey<*>>,
    val start: suspend (Services, MutableMap<ModuleKey<*>, Any>) -> (suspend () -> Unit),
)

/** 单次装配声明。先登记全部工厂，启动前统一检查依赖，不扫描运行时类型。 */
class Modules internal constructor() {
    private val definitions = linkedMapOf<ModuleKey<*>, Definition>()
    private val ids = mutableSetOf<String>()

    /** 注册应用级实例。替换时必须沿用原键并显式设置 [replace]，未返回的资源由工厂自行释放。 */
    fun <T : Any> provide(
        key: ModuleKey<T>,
        vararg requires: ModuleKey<*>,
        replace: Boolean = false,
        close: suspend (T) -> Unit = {},
        create: suspend Services.() -> T,
    ) {
        if (replace) require(key in definitions) { "Unknown replacement: ${key.id}" }
        else require(ids.add(key.id)) { "Duplicate module: ${key.id}" }
        definitions[key] = Definition(requires.toSet()) { services, values ->
            val value = services.create()
            values[key] = value
            suspend { close(value) }
        }
    }

    internal fun plan(): Map<ModuleKey<*>, Definition> {
        val path = linkedSetOf<ModuleKey<*>>()
        val ordered = linkedMapOf<ModuleKey<*>, Definition>()
        fun visit(key: ModuleKey<*>) {
            if (key in ordered) return
            val definition = requireNotNull(definitions[key]) { "Missing dependency: ${key.id}" }
            require(path.add(key)) {
                "Dependency cycle: " + (path.toList() + key).joinToString(" -> ") { it.id }
            }
            definition.dependencies.forEach(::visit)
            path.remove(key)
            ordered[key] = definition
        }
        definitions.keys.forEach(::visit)
        return ordered
    }
}

/** 仅执行登记与依赖检查，不调用工厂。返回与实际启动顺序一致的稳定模块标识。 */
fun moduleOrder(configure: Modules.() -> Unit): List<String> =
    Modules().apply(configure).plan().keys.map { it.id }

/**
 * 按依赖顺序启动应用，每次调用使用独立作用域。返回、失败或取消时逆序清理已交付资源。
 * 首个失败作为主异常，后续清理异常作为附加异常保留。作用域不得逃逸到后台任务。
 */
suspend fun <R> withModules(configure: Modules.() -> Unit, run: suspend Services.() -> R): R =
    withModules(Modules().apply(configure), run)

/** 在已登记的模块上运行同一启动/清理流程，供资源注册表等复用而不复制生命周期实现。 */
internal suspend fun <R> withModules(modules: Modules, run: suspend Services.() -> R): R {
    val plan = modules.plan()
    val values = mutableMapOf<ModuleKey<*>, Any>()
    val releases = mutableListOf<suspend () -> Unit>()
    var failure: Throwable? = null
    try {
        for (definition in plan.values) {
            currentCoroutineContext().ensureActive()
            releases.add(definition.start(Services(values, definition.dependencies), values))
        }
        currentCoroutineContext().ensureActive()
        return Services(values, values.keys.toSet()).run()
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        withContext(NonCancellable) {
            values.clear()
            var primary = failure
            for (release in releases.asReversed()) {
                try {
                    release()
                } catch (error: Throwable) {
                    if (primary == null) primary = error else primary.addSuppressed(error)
                }
            }
            if (failure == null && primary != null) throw primary
        }
    }
}
