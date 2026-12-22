package io.kotandem.scheduler.job

/** 一次可重试的调度任务；失败用抛出异常表达，调度器只记录稳定类别，不读取异常正文。 */
fun interface Job {
    /** 执行一次尝试。取消必须继续传播；超时由调度器协作取消本次尝试。 */
    suspend fun execute(context: JobContext)
}

/** 单次尝试可读的调度标识，不携带凭证、业务数据或异常文本。 */
data class JobContext(
    /** 注册时使用的唯一 Job ID。 */
    val jobId: String,
    /** 调度器分配的注册序号，从 1 开始，仅在当前调度器进程内唯一。 */
    val scheduleId: Long,
    /** 同一注册内单调递增的触发序号，从 1 开始，重试共享同一个值。 */
    val runId: Long,
    /** 从 1 开始计数的本次尝试序号，每次重试加一。 */
    val attempt: Int,
)
