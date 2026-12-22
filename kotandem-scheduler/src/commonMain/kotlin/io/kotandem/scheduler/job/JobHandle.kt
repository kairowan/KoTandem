package io.kotandem.scheduler.job

/**
 * Project Name: KoTandem
 * Class Name: JobHandle
 * Description: 已注册调度的句柄，用于查询状态并取消该项的后续触发与运行中的尝试。
 */
interface JobHandle {
    /** 注册时使用的唯一 Job ID。 */
    val jobId: String

    /** 调度器为该注册项分配的序号。 */
    val scheduleId: Long

    /** 调度器或该句柄尚未取消时为 true；取消后进入收尾期间即为 false。 */
    val isActive: Boolean

    /** 取消该 Job 的触发器与运行中的尝试，不影响调度器及其他 Job；重复调用无额外效果。 */
    fun cancel()
}
