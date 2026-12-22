package io.kotandem.scheduler.job

/** 稳定的执行结果类别，不编码异常类型、异常消息或任务载荷。 */
enum class JobOutcome {
    /** 本次尝试正常返回。 */
    SUCCEEDED,

    /** 本次尝试抛出非取消异常。 */
    FAILED,

    /** 本次尝试超过 [JobPolicy.timeoutMillis] 被取消。 */
    TIMED_OUT,

    /** 本次尝试因外层取消或 Job 自身取消而终止。 */
    CANCELLED,

    /** 触发点到达时该 Job 已达到并发上限或未取得协调租约，本次触发未运行，attempt 为 0。 */
    SKIPPED,
}

/** 一次尝试的结果报告，只含稳定标识、类别和是否重试，不包含异常正文或业务载荷。 */
data class JobReport(
    val jobId: String,
    val scheduleId: Long,
    val runId: Long,
    /** 从 1 开始计数的尝试序号；[JobOutcome.SKIPPED] 使用 0。 */
    val attempt: Int,
    val outcome: JobOutcome,
    /** 仅在 [JobOutcome.FAILED] 或 [JobOutcome.TIMED_OUT] 之后仍会重试时为 true。 */
    val willRetry: Boolean = false,
)

/** 应用注入的结果与错误接收器；在调度协程内同步调用，抛出的异常被隔离而不影响调度。 */
fun interface JobReporter {
    fun report(report: JobReport)
}
