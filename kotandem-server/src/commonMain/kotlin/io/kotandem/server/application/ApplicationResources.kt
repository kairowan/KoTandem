package io.kotandem.server.application

import io.kotandem.core.lifecycle.DEFAULT_RESOURCE_CLOSE_TIMEOUT
import io.kotandem.core.lifecycle.ResourceRegistry
import io.kotandem.core.lifecycle.Services
import io.kotandem.core.lifecycle.withResources
import kotlin.time.Duration

/**
 * Project Name: KoTandem
 * Class Name: ApplicationResources
 * Description: 收集入口在模块完成装配后追加的资源声明，并用核心资源作用域按序启动和逆序关闭。
 *
 * 声明只在正式运行时执行，因为资源工厂可能读取模块服务；离线配置预检不调用这些工厂。
 */
internal class ApplicationResources(
    private val closeTimeout: Duration = DEFAULT_RESOURCE_CLOSE_TIMEOUT,
) {
    private val declarations = mutableListOf<ResourceRegistry.(Services) -> Unit>()

    /** 追加一个资源声明；声明在入口运行前统一应用，因此可以引用同一批模块服务。 */
    fun add(configure: ResourceRegistry.(Services) -> Unit) {
        declarations.add(configure)
    }

    /**
     * 在模块服务已经可用后应用全部声明并运行 [run]。没有资源声明时不建立额外作用域；
     * 有声明时通过 withResources 启动，返回、失败或取消都按逆序关闭并沿用默认关闭超时。
     */
    suspend fun <R> use(services: Services, run: suspend Services.() -> R): R {
        if (declarations.isEmpty()) return run(services)
        return withResources(closeTimeout, configure = { declarations.forEach { it(services) } }) { run(services) }
    }
}
