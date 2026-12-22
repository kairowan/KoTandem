package io.kotandem.scheduler.job

/**
 * 从 [JobStore] 读取定义并用 [resolve] 绑定执行函数后重新调度，返回已恢复的句柄。
 * [resolve] 返回 null 的定义会被跳过；恢复失败时已注册的任务仍由调度器拥有，调用方可按需关闭。
 */
suspend fun JobScheduler.restore(store: JobStore, resolve: (JobDefinition) -> Job?): List<JobHandle> {
    val handles = mutableListOf<JobHandle>()
    for (definition in store.list().sortedBy { it.id }) {
        val job = resolve(definition) ?: continue
        handles += schedule(definition.toScheduledJob(job))
    }
    return handles
}
