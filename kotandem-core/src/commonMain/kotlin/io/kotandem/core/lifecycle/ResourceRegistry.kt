package io.kotandem.core.lifecycle

import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** 未显式指定时 [ResourceRegistry] 与资源注册扩展使用的单次关闭超时。 */
val DEFAULT_RESOURCE_CLOSE_TIMEOUT: Duration = 10.seconds

/** 单个资源关闭超过配置时限时抛出；同一作用域内其余资源仍会继续逆序关闭。 */
class ResourceCloseTimeoutException(val resource: String, val timeout: Duration) :
    RuntimeException("Resource close timed out after $timeout: $resource")

/**
 * 资源声明与作用域入口。内部复用 [Modules] 做依赖拓扑和顺序校验，并通过 `withModules` 启动与释放，
 * 不再维护另一套生命周期。没有依赖的资源按登记顺序启动并按逆序释放。
 * 同一个注册表可以多次 [use]；每次创建全新实例，每次只释放一次。
 */
class ResourceRegistry(private val closeTimeout: Duration = DEFAULT_RESOURCE_CLOSE_TIMEOUT) {
    private val modules = Modules()

    init {
        requireValidCloseTimeout(closeTimeout)
    }

    /** 注册资源工厂，默认使用注册表级关闭超时；显式传入 null 可关闭单次关闭超时。 */
    fun <T : Resource> register(
        key: ModuleKey<T>,
        vararg requires: ModuleKey<*>,
        replace: Boolean = false,
        closeTimeout: Duration? = this.closeTimeout,
        create: suspend Services.() -> T,
    ) {
        modules.resource(key, *requires, replace = replace, closeTimeout = closeTimeout, create = create)
    }

    /** 注册 [AutoCloseable] 工厂，按与 [register] 相同的顺序和关闭超时管理。 */
    fun <T : AutoCloseable> registerCloseable(
        key: ModuleKey<T>,
        vararg requires: ModuleKey<*>,
        replace: Boolean = false,
        closeTimeout: Duration? = this.closeTimeout,
        create: suspend Services.() -> T,
    ) {
        modules.closeableResource(key, *requires, replace = replace, closeTimeout = closeTimeout, create = create)
    }

    /** 只校验依赖图并返回与启动一致的稳定标识顺序，不调用工厂。 */
    fun order(): List<String> = modules.plan().keys.map { it.id }

    /**
     * 启动全部资源并执行 [run]。返回、工厂失败或协程取消时逆序关闭已启动的资源；
     * 主异常保留为抛出异常，其余启动/关闭失败和关闭超时作为 suppressed 附加，且不会阻止剩余资源关闭。
     */
    suspend fun <R> use(run: suspend Services.() -> R): R = withModules(modules, run)
}

/**
 * 创建并配置资源注册表，之后通过 [ResourceRegistry.use] 启动和关闭，
 * 也可用 [withResources] 在一个调用中完成声明与运行。
 */
fun resources(
    closeTimeout: Duration = DEFAULT_RESOURCE_CLOSE_TIMEOUT,
    configure: ResourceRegistry.() -> Unit,
): ResourceRegistry = ResourceRegistry(closeTimeout).apply(configure)

/** 声明并运行资源作用域，等价于 `resources(closeTimeout, configure).use(run)`。 */
suspend fun <R> withResources(
    closeTimeout: Duration = DEFAULT_RESOURCE_CLOSE_TIMEOUT,
    configure: ResourceRegistry.() -> Unit,
    run: suspend Services.() -> R,
): R = resources(closeTimeout, configure).use(run)

internal fun requireValidCloseTimeout(timeout: Duration?) {
    require(timeout == null || (timeout.isPositive() && timeout.isFinite())) { "Invalid resource close timeout" }
}

internal suspend fun closeWithTimeout(resource: String, timeout: Duration?, close: suspend () -> Unit) {
    if (timeout == null) {
        close()
        return
    }
    val finished = withTimeoutOrNull(timeout) {
        close()
        true
    }
    if (finished == null) throw ResourceCloseTimeoutException(resource, timeout)
}
