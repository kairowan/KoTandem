package io.kotandem.scheduler.trigger

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Project Name: KoTandem
 * Class Name: CronExpressionTest
 * Description: 用固定 epoch 验证 Cron 解析、范围与步长、日周 OR 语义、闰年月末和固定时区偏移。
 */
class CronExpressionTest {
    private fun epoch(text: String): Long = Instant.parse(text).toEpochMilliseconds()

    private fun assertNext(expression: String, from: String, expected: String?, offsetMinutes: Int = 0) {
        val actual = CronExpression.parse(expression, offsetMinutes).nextAfter(epoch(from))
        assertEquals(expected?.let { epoch(it) }, actual, "nextAfter($expression, $from, offset=$offsetMinutes)")
    }

    private fun assertInvalid(expression: String, fragment: String) {
        val error = assertFailsWith<CronExpressionException>("expected rejection of '$expression'") {
            CronExpression.parse(expression)
        }
        assertTrue(
            error.message.orEmpty().contains(fragment),
            "message '${error.message}' should contain '$fragment' for '$expression'",
        )
    }

    @Test
    fun sixFieldExpressionFiresAtNextWallClockSecond() {
        assertNext("0 0 3 * * *", "2024-01-01T00:00:00Z", "2024-01-01T03:00:00Z")
        assertNext("0 0 3 * * *", "2024-01-01T03:00:00Z", "2024-01-02T03:00:00Z")
        assertNext("15 30 4 * * *", "2024-01-01T04:30:14.999Z", "2024-01-01T04:30:15Z")
        assertNext("15 30 4 * * *", "2024-01-01T04:30:15Z", "2024-01-02T04:30:15Z")
        assertNext("15 30 4 * * *", "2024-01-01T04:30:15.001Z", "2024-01-02T04:30:15Z")
    }

    @Test
    fun fiveFieldExpressionFixesSecondsToZero() {
        assertNext("0 3 * * *", "2024-01-01T00:00:00Z", "2024-01-01T03:00:00Z")
        assertNext("30 3 * * *", "2024-01-01T00:00:00Z", "2024-01-01T03:30:00Z")
        assertNext("*/10 * * * *", "2024-01-01T00:00:00Z", "2024-01-01T00:10:00Z")
        assertNext("*/10 * * * *", "2024-01-01T00:10:00Z", "2024-01-01T00:20:00Z")
    }

    @Test
    fun listsRangesAndStepsExpandEachField() {
        val schedule = CronExpression.parse("0 0/15 9-10 * * MON-FRI")
        val expected = listOf(
            "2024-01-01T09:00:00Z",
            "2024-01-01T09:15:00Z",
            "2024-01-01T09:30:00Z",
            "2024-01-01T09:45:00Z",
            "2024-01-01T10:00:00Z",
            "2024-01-01T10:15:00Z",
            "2024-01-01T10:30:00Z",
            "2024-01-01T10:45:00Z",
            "2024-01-02T09:00:00Z",
        )
        var time = epoch("2024-01-01T08:59:59Z")
        for (expectedTime in expected) {
            time = assertNotNull(schedule.nextAfter(time))
            assertEquals(epoch(expectedTime), time)
        }

        val stepped = CronExpression.parse("0 5/20 * * * *")
        var steppedTime = epoch("2024-01-01T00:00:00Z")
        for (expectedTime in listOf(
            "2024-01-01T00:05:00Z",
            "2024-01-01T00:25:00Z",
            "2024-01-01T00:45:00Z",
            "2024-01-01T01:05:00Z",
        )) {
            steppedTime = assertNotNull(stepped.nextAfter(steppedTime))
            assertEquals(epoch(expectedTime), steppedTime)
        }

        val secondsList = CronExpression.parse("0,30 * * * * *")
        var secondsTime = epoch("2024-01-01T00:00:00Z")
        for (expectedTime in listOf(
            "2024-01-01T00:00:30Z",
            "2024-01-01T00:01:00Z",
            "2024-01-01T00:01:30Z",
        )) {
            secondsTime = assertNotNull(secondsList.nextAfter(secondsTime))
            assertEquals(epoch(expectedTime), secondsTime)
        }
    }

    @Test
    fun monthAndWeekdayNamesAndSundayAliasAreAccepted() {
        assertNext("0 0 0 1 JAN,APR *", "2024-02-01T00:00:00Z", "2024-04-01T00:00:00Z")
        assertNext("0 0 0 1 january,december *", "2024-06-01T00:00:00Z", "2024-12-01T00:00:00Z")
        assertNext("0 0 0 * * MON", "2024-01-01T00:00:01Z", "2024-01-08T00:00:00Z")
        assertNext("0 0 0 * * mon-fri", "2024-01-06T00:00:00Z", "2024-01-08T00:00:00Z")
        assertNext("0 0 0 * * MONDAY-FRIDAY", "2024-01-06T00:00:00Z", "2024-01-08T00:00:00Z")
        assertNext("0 0 0 * * 0", "2024-01-01T00:00:00Z", "2024-01-07T00:00:00Z")
        assertNext("0 0 0 * * 7", "2024-01-01T00:00:00Z", "2024-01-07T00:00:00Z")
        assertNext("0 0 0 * * 5-7", "2024-01-04T00:00:00Z", "2024-01-05T00:00:00Z")
    }

    @Test
    fun dayOfMonthAndDayOfWeekCombineWithOrSemantics() {
        val schedule = CronExpression.parse("0 0 0 13 * FRI")
        val expected = listOf(
            "2024-01-05T00:00:00Z",
            "2024-01-12T00:00:00Z",
            "2024-01-13T00:00:00Z",
            "2024-01-19T00:00:00Z",
            "2024-01-26T00:00:00Z",
            "2024-02-02T00:00:00Z",
            "2024-02-09T00:00:00Z",
            "2024-02-13T00:00:00Z",
        )
        var time = epoch("2024-01-01T00:00:00Z")
        for (expectedTime in expected) {
            time = assertNotNull(schedule.nextAfter(time))
            assertEquals(epoch(expectedTime), time)
        }

        // 只限定其中一个日期字段时，它单独决定匹配。
        assertNext("0 0 0 13 * *", "2024-01-01T00:00:00Z", "2024-01-13T00:00:00Z")
        assertNext("0 0 0 * * FRI", "2024-01-01T00:00:00Z", "2024-01-05T00:00:00Z")

        // 覆盖整个取值域的字段视为未限定；0-6 与 * 一样不参与 OR 合并。
        assertNext("0 0 0 13 * 0-6", "2024-01-01T00:00:00Z", "2024-01-13T00:00:00Z")
        assertNext("0 0 0 1-31 * FRI", "2024-01-01T00:00:00Z", "2024-01-05T00:00:00Z")
    }

    @Test
    fun questionMarkDelegatesToTheOtherDayField() {
        assertNext("0 0 0 15 * ?", "2024-01-01T00:00:00Z", "2024-01-15T00:00:00Z")
        assertNext("0 0 0 ? * MON", "2024-01-01T00:00:00Z", "2024-01-08T00:00:00Z")
        assertNext("0 0 0 ? * ?", "2024-01-01T12:00:00Z", "2024-01-02T00:00:00Z")
        assertNext("0 0 0 13 * ?", "2024-01-01T00:00:00Z", "2024-01-13T00:00:00Z")
    }

    @Test
    fun leapDayAndMonthEndsUseGregorianCalendar() {
        assertNext("0 0 0 29 2 *", "2024-03-01T00:00:00Z", "2028-02-29T00:00:00Z")
        assertNext("0 0 0 29 2 *", "2096-03-01T00:00:00Z", "2104-02-29T00:00:00Z")
        assertNext("0 0 0 29 2 *", "2000-01-01T00:00:00Z", "2000-02-29T00:00:00Z")
        assertNext("0 0 0 31 * *", "2024-04-01T00:00:00Z", "2024-05-31T00:00:00Z")
        assertNext("0 0 0 31 * *", "2024-01-31T00:00:00Z", "2024-03-31T00:00:00Z")
        assertNext("0 0 0 1 3 *", "2024-02-29T23:59:59Z", "2024-03-01T00:00:00Z")
    }

    @Test
    fun fixedUtcOffsetShiftsWallClockAndDateBoundaries() {
        assertNext("0 0 3 * * *", "2024-01-01T00:00:00Z", "2024-01-01T19:00:00Z", 480)
        assertNext("0 0 3 * * *", "2024-01-01T19:00:00Z", "2024-01-02T19:00:00Z", 480)
        assertNext("0 0 3 * * *", "2024-01-01T00:00:00Z", "2024-01-01T21:15:00Z", 345)
        assertNext("0 0 3 * * *", "2024-01-01T00:00:00Z", "2024-01-01T08:00:00Z", -300)
        assertNext("0 0 0 1 * *", "2024-01-31T20:00:00Z", "2024-02-29T16:00:00Z", 480)
        assertNext("0 0 0 * * *", "2024-01-01T02:00:00Z", "2024-01-01T05:00:00Z", -300)
    }

    @Test
    fun nonExistentDateCombinationsAreRejected() {
        assertInvalid("0 0 0 30 2 *", "never match")
        assertInvalid("0 0 0 31 4 *", "never match")
        assertInvalid("0 0 0 31 2 *", "never match")
        val orSchedule = CronExpression.parse("0 0 0 31 2 MON")
        assertEquals(
            epoch("2024-02-05T00:00:00Z"),
            orSchedule.nextAfter(epoch("2024-02-01T00:00:00Z")),
        )
    }

    @Test
    fun invalidExpressionsReportFieldAndReason() {
        assertInvalid("", "empty")
        assertInvalid("   ", "empty")
        assertInvalid("0 0 3 *", "5 or 6")
        assertInvalid("0 0 3 * * * *", "5 or 6")
        assertInvalid("60 * * * * *", "second")
        assertInvalid("0 60 * * * *", "minute")
        assertInvalid("0 0 24 * * *", "hour")
        assertInvalid("0 0 0 0 * *", "day-of-month")
        assertInvalid("0 0 0 32 * *", "day-of-month")
        assertInvalid("0 0 0 * 0 *", "month")
        assertInvalid("0 0 0 * 13 *", "month")
        assertInvalid("0 0 0 * * 8", "day-of-week")
        assertInvalid("*/0 * * * * *", "at least 1")
        assertInvalid("0 0 0 * * MON/", "step")
        assertInvalid("0 0 0 * * SAT-MON", "starts after it ends")
        assertInvalid("0 0 0 5-1 * *", "starts after it ends")
        assertInvalid("0 0 0 1,,2 * *", "empty item")
        assertInvalid("0 0 0 1-2-3 * *", "exactly one '-'")
        assertInvalid("0 0 0 */2/2 * *", "more than one '/'")
        assertInvalid("0 0 0 * * FUNDAY", "unknown name")
        assertInvalid("0 ? 0 * * *", "only allowed")
        assertInvalid("0 0 0 ?/2 * *", "only allowed alone")
        assertInvalid("0 0 0 * * 1#2", "unknown name")
        assertInvalid("0 0 0 1 JAN * MON", "5 or 6")
        assertInvalid("60 3 * * *", "minute")
        assertInvalid("1-2 3-4 5-6", "5 or 6")
    }

    @Test
    fun utcOffsetIsStrictlyBounded() {
        val error = assertFailsWith<CronExpressionException> {
            CronExpression.parse("0 * * * * *", utcOffsetMinutes = 1081)
        }
        assertTrue(error.message.orEmpty().contains("UTC offset"))
        assertFailsWith<CronExpressionException> {
            CronExpression.parse("0 * * * * *", utcOffsetMinutes = -1081)
        }
        assertNotNull(CronExpression.parse("0 * * * * *", 1080).nextAfter(epoch("2024-01-01T00:00:00Z")))
        assertNotNull(CronExpression.parse("0 * * * * *", -1080).nextAfter(epoch("2024-01-01T00:00:00Z")))
    }

    @Test
    fun cronTriggerValidatesExpressionAndOffset() {
        val trigger = JobTrigger.Cron("0 0 3 * * *", utcOffsetMinutes = 480)
        assertEquals("0 0 3 * * *", trigger.expression)
        assertEquals(480, trigger.utcOffsetMinutes)
        val error = assertFailsWith<CronExpressionException> { JobTrigger.Cron("bad") }
        assertTrue(error.message.orEmpty().contains("5 or 6"))
        assertFailsWith<CronExpressionException> { JobTrigger.Cron("0 0 3 * * *", utcOffsetMinutes = 5000) }
    }

    @Test
    fun nextAfterDoesNotOverflowAtExtremeEpoch() {
        val schedule = CronExpression.parse("0 0 3 * * *")
        assertNull(schedule.nextAfter(Long.MAX_VALUE))
        val earliest = schedule.nextAfter(Long.MIN_VALUE)
        assertTrue(earliest == null || earliest > Long.MIN_VALUE)
    }
}
