package io.kotandem.scheduler.trigger

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: JobTrigger
 * Description: 声明 Job 的触发节奏，支持单进程内的固定延迟、固定间隔和按固定 UTC 偏移的 Cron 日历时刻。
 */
@Serializable
sealed interface JobTrigger {
    /**
     * Project Name: KoTandem
     * Class Name: FixedDelay
     * Description: 上一次运行（含重试与退避）结束后等待固定延迟再触发下一次，天然串行且不会重叠。
     */
    @Serializable
    @SerialName("fixed_delay")
    data class FixedDelay(
        /** 首次运行前的等待时间，0 表示注册后立即触发。 */
        val initialDelayMillis: Long = 0,
        /** 每次运行结束到下一次触发之间的等待时间。 */
        val delayMillis: Long,
    ) : JobTrigger {
        init {
            require(initialDelayMillis >= 0) { "Invalid initialDelayMillis" }
            require(delayMillis > 0) { "Invalid delayMillis" }
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: FixedInterval
     * Description: 以固定间隔触发，触发节奏不被运行时长改变；达到该 Job 并发上限的触发点会被跳过。
     */
    @Serializable
    @SerialName("fixed_interval")
    data class FixedInterval(
        /** 首次触发前的等待时间，0 表示注册后立即触发。 */
        val initialDelayMillis: Long = 0,
        /** 相邻触发点之间的间隔，独立于本次运行是否完成。 */
        val intervalMillis: Long,
    ) : JobTrigger {
        init {
            require(initialDelayMillis >= 0) { "Invalid initialDelayMillis" }
            require(intervalMillis > 0) { "Invalid intervalMillis" }
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: Cron
     * Description: 在固定 UTC 偏移下按 Cron 日历表达式触发；`0 0 3 * * *` 表示每天本地时间 03:00:00。
     *
     * [expression] 为 6 段（秒 分 时 日 月 周）或 5 段（分 时 日 月 周，秒固定为 0）；支持 `*`、列表、
     * 范围、步长和英文月份／星期名称，`?` 只能单独用于日或周字段。日与周字段都限定时按 OR 合并：
     * 任一字段匹配即触发；只限定其中一个时按该字段匹配。详细语法见 [CronExpression]。
     *
     * [utcOffsetMinutes] 是固定偏移（UTC+8 为 480，范围 ±18 小时），不建模夏令时与 IANA 时区。
     * 表达式及永远无法匹配真实日期的组合在构造时抛出 [CronExpressionException]。
     */
    @Serializable
    @SerialName("cron")
    data class Cron(
        /** 5 或 6 段 Cron 表达式，构造时严格校验。 */
        val expression: String,
        /** 固定 UTC 偏移分钟数，可为负；不随日期变化。 */
        val utcOffsetMinutes: Int = 0,
    ) : JobTrigger {
        init {
            CronExpression.parse(expression, utcOffsetMinutes)
        }
    }
}
