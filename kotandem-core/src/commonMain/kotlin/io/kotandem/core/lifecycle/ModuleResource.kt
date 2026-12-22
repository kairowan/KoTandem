package io.kotandem.core.lifecycle

import kotlin.time.Duration

/**
 * 向 [Modules] 注册资源工厂。工厂返回后调用 [Resource.start]，随后资源按依赖顺序交付；
 * 退出、失败或取消时逆序调用 [Resource.close]，单次关闭超过 [closeTimeout] 记超时后继续释放剩余资源。
 * [closeTimeout] 为 null 时不限时，非 null 时必须为正的有限时长。
 */
fun <T : Resource> Modules.resource(
    key: ModuleKey<T>,
    vararg requires: ModuleKey<*>,
    replace: Boolean = false,
    closeTimeout: Duration? = DEFAULT_RESOURCE_CLOSE_TIMEOUT,
    create: suspend Services.() -> T,
) {
    requireValidCloseTimeout(closeTimeout)
    provide(
        key,
        *requires,
        replace = replace,
        close = { value -> closeWithTimeout(key.id, closeTimeout) { value.close() } },
    ) {
        create().also { it.start() }
    }
}

/**
 * 向 [Modules] 注册 [AutoCloseable] 工厂，启动无操作，关闭转为挂起关闭并应用 [closeTimeout]。
 * 释放由 `withModules` 只执行一次；底层 close 自身仍需遵守幂等约定。
 */
fun <T : AutoCloseable> Modules.closeableResource(
    key: ModuleKey<T>,
    vararg requires: ModuleKey<*>,
    replace: Boolean = false,
    closeTimeout: Duration? = DEFAULT_RESOURCE_CLOSE_TIMEOUT,
    create: suspend Services.() -> T,
) {
    requireValidCloseTimeout(closeTimeout)
    provide(
        key,
        *requires,
        replace = replace,
        close = { value -> closeWithTimeout(key.id, closeTimeout) { value.close() } },
    ) {
        create()
    }
}
