package io.kotandem.scheduler.job

/**
 * Project Name: KoTandem
 * Class Name: JobStore
 * Description: 保存可持久化任务定义的端口，不保存执行函数、运行状态或租约。
 *
 * 调度器尚未接入恢复循环：应用需读取定义、绑定执行函数后自行调用 [JobScheduler.schedule]，
 * 并自行处理错过时刻与重启期间的调度策略。实现应按稳定的 [JobDefinition.id] 去重与覆盖。
 */
interface JobStore {
    /** 返回指定 ID 的定义；不存在时返回 null。 */
    suspend fun get(id: String): JobDefinition?

    /** 返回当前保存的全部定义，顺序由实现决定。 */
    suspend fun list(): List<JobDefinition>

    /** 写入定义；相同 ID 已存在时覆盖，不影响其他 ID。 */
    suspend fun put(definition: JobDefinition)

    /** 删除指定 ID 的定义并返回是否原本存在。 */
    suspend fun remove(id: String): Boolean
}
