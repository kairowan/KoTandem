package io.kotandem.scheduler.job

import io.kotandem.scheduler.trigger.JobTrigger

/**
 * Project Name: KoTandem
 * Class Name: ScheduledJob
 * Description: 注册所需的完整定义：唯一 ID、任务本体、触发节奏和失败策略。
 */
data class ScheduledJob(
    /** 非空、不含空白或控制字符且不超过 128 个字符的唯一标识。 */
    val id: String,
    val job: Job,
    val trigger: JobTrigger,
    val policy: JobPolicy = JobPolicy(),
) {
    init {
        requireValidJobId(id)
    }

    /** 去掉执行函数后的可持久化定义，可用于 [JobStore]。 */
    val definition: JobDefinition get() = JobDefinition(id, trigger, policy)
}

/** 校验 Job ID 的长度与字符限制，供运行时任务与可持久化定义共用。 */
internal fun requireValidJobId(id: String) {
    require(id.length in 1..128 && id.none { it.isWhitespace() || it.isISOControl() }) { "Invalid job ID" }
}
