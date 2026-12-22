package io.kotandem.scheduler.job

import io.kotandem.scheduler.trigger.JobTrigger
import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: JobDefinition
 * Description: 可持久化的 Job 定义，只含唯一 ID、触发器与失败策略，不包含执行函数或运行状态。
 */
@Serializable
data class JobDefinition(
    /** 非空、不含空白或控制字符且不超过 128 个字符的唯一标识。 */
    val id: String,
    val trigger: JobTrigger,
    val policy: JobPolicy = JobPolicy(),
) {
    init {
        requireValidJobId(id)
    }

    /** 绑定执行函数 [job]，得到可交给 [JobScheduler.schedule] 的完整任务定义。 */
    fun toScheduledJob(job: Job): ScheduledJob = ScheduledJob(id, job, trigger, policy)
}
