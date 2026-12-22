package io.kotandem.cache.policy

import io.kotandem.cache.store.CacheUnavailable

/** 由调用方按自己的事务边界实现的提交后回调登记端口；缓存模块不依赖 data。 */
fun interface AfterCommit {
    /**
     * 登记一个动作，只在确认提交成功后执行一次；回滚、提交失败和取消时不得执行。
     * 实现通常把动作保存在当前事务上下文，并在提交后交给受管协程执行。
     */
    fun register(action: suspend () -> Unit)
}

/**
 * 显式的按 key 失效入口，只暴露失效能力，不暴露缓存值或加载器。
 * 在事务提交成功后调用 [invalidate]，或用 [afterCommit] 向注入的 [AfterCommit] 登记动作，
 * 由调用方的事务适配器保证只在确认提交后执行；回滚、提交失败或取消时丢弃登记。
 * 认证、权限和会话撤销不得默认套用这套缓存，撤销应直读权威源或显式同步失效。
 */
fun interface CacheInvalidator {
    /** 删除本地与 L2 中的键；L2 失败时抛出 [CacheUnavailable]。 */
    suspend fun invalidate(key: String)
}

/** 把指定键的失效登记到事务提交后回调；调用方必须保证 [afterCommit] 只在提交成功后触发一次。 */
fun CacheInvalidator.afterCommit(key: String, afterCommit: AfterCommit) {
    afterCommit.register { invalidate(key) }
}
