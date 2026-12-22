package io.kotandem.scheduler.trigger

/** Cron 表达式语法、取值范围或日期可行性无效时抛出，消息指出字段位置、原始文本和原因。 */
class CronExpressionException(message: String) : IllegalArgumentException(message)

/**
 * 解析后的 Cron 日历表达式，在固定 UTC 偏移下用纯 Kotlin 公历算法计算下一次触发时刻。
 *
 * 支持 5 段（分 时 日 月 周，秒固定为 0）或 6 段（秒 分 时 日 月 周）。每段支持 `*`、逗号列表、
 * `a-b` 范围，以及 `*`、范围或单值后的 `/n` 步长；月份可用 JAN-DEC 或英文全名，星期可用
 * SUN-SAT 或英文全名，名称大小写不敏感；星期取值 0 与 7 都表示周日。`?` 只能单独出现在日或周
 * 字段并与 `*` 等价。日与周字段都限定了取值时按 OR 合并：任一字段匹配即触发；只有其中一个受限时
 * 按该字段匹配。
 *
 * 范围不循环，起点大于终点、步长为 0 或取值越界都会在解析时报错。时间按 [utcOffsetMinutes] 的固定
 * 偏移解释，不建模夏令时、IANA 时区或系统时区变化。[nextAfter] 返回严格晚于入参的最早时刻；
 * 表达式构造时会校验至少存在一个可匹配的公历日期。
 */
class CronExpression private constructor(
    private val seconds: IntArray,
    private val minutes: IntArray,
    private val hours: IntArray,
    private val daysOfMonth: IntArray,
    private val months: IntArray,
    private val daysOfWeek: IntArray,
    private val utcOffsetMinutes: Int,
) {
    private val dayOfMonthRestricted = daysOfMonth.size < 31
    private val dayOfWeekRestricted = daysOfWeek.size < 7

    /**
     * 返回严格晚于 [epochMillis] 的最早触发时刻（Unix epoch 毫秒），按本表达式的固定偏移解释日历字段。
     * 从入参起最多向后搜索 400 年（完整 Gregorian 周期）；仍无匹配或时刻溢出的极端输入返回 null。
     */
    fun nextAfter(epochMillis: Long): Long? {
        val offsetSeconds = utcOffsetMinutes.toLong() * SECONDS_PER_MINUTE
        val localMillis = addBounded(epochMillis, offsetSeconds * MILLIS_PER_SECOND) ?: return null
        val firstLocalSecond = floorDiv(localMillis, MILLIS_PER_SECOND) + 1L
        val localSecond = nextMatchingLocalSecond(firstLocalSecond) ?: return null
        val epochSecond = addBounded(localSecond, -offsetSeconds) ?: return null
        if (epochSecond > Long.MAX_VALUE / MILLIS_PER_SECOND ||
            epochSecond < Long.MIN_VALUE / MILLIS_PER_SECOND
        ) {
            return null
        }
        return epochSecond * MILLIS_PER_SECOND
    }

    private fun nextMatchingLocalSecond(startLocalSecond: Long): Long? {
        var day = floorDiv(startLocalSecond, SECONDS_PER_DAY)
        var secondOfDay = (startLocalSecond - day * SECONDS_PER_DAY).toInt()
        var date = civilFromEpochDay(day)
        var remainingDays = MAX_SEARCH_DAYS
        while (remainingDays >= 0) {
            if (months.contains(date.month) && matchesDate(date.day, weekday(day))) {
                val timeOfDay = nextTimeOfDay(secondOfDay)
                if (timeOfDay != null) return day * SECONDS_PER_DAY + timeOfDay
            }
            day += 1
            secondOfDay = 0
            date = date.nextDay()
            remainingDays -= 1
        }
        return null
    }

    /** 日字段与周字段均受限时按 OR 合并；只有一个受限时以它为唯一条件。 */
    private fun matchesDate(dayOfMonth: Int, dayOfWeek: Int): Boolean {
        val matchesDayOfMonth = daysOfMonth.contains(dayOfMonth)
        val matchesDayOfWeek = daysOfWeek.contains(dayOfWeek)
        return when {
            !dayOfMonthRestricted && !dayOfWeekRestricted -> true
            !dayOfMonthRestricted -> matchesDayOfWeek
            !dayOfWeekRestricted -> matchesDayOfMonth
            else -> matchesDayOfMonth || matchesDayOfWeek
        }
    }

    /** 返回不早于 [startSecondOfDay] 的最早匹配时刻（当天秒数），当天没有匹配时返回 null。 */
    private fun nextTimeOfDay(startSecondOfDay: Int): Int? {
        val startHour = startSecondOfDay / SECONDS_PER_HOUR
        val startMinute = startSecondOfDay % SECONDS_PER_HOUR / SECONDS_PER_MINUTE
        val startSecond = startSecondOfDay % SECONDS_PER_MINUTE
        var hourIndex = lowerBound(hours, startHour)
        while (hourIndex < hours.size) {
            val hour = hours[hourIndex]
            if (hour > startHour) {
                return hour * SECONDS_PER_HOUR + minutes[0] * SECONDS_PER_MINUTE + seconds[0]
            }
            var minuteIndex = lowerBound(minutes, startMinute)
            while (minuteIndex < minutes.size) {
                val minute = minutes[minuteIndex]
                if (minute > startMinute) {
                    return hour * SECONDS_PER_HOUR + minute * SECONDS_PER_MINUTE + seconds[0]
                }
                val secondIndex = lowerBound(seconds, startSecond)
                if (secondIndex < seconds.size) {
                    return hour * SECONDS_PER_HOUR + minute * SECONDS_PER_MINUTE + seconds[secondIndex]
                }
                minuteIndex += 1
            }
            hourIndex += 1
        }
        return null
    }

    companion object {
        /**
         * 解析 [expression]，校验 [utcOffsetMinutes] 在 ±18 小时内并确认存在可触发的真实日期。
         *
         * 抛出 [CronExpressionException] 说明是段数、字段取值、语法还是日期组合非法。
         */
        fun parse(expression: String, utcOffsetMinutes: Int = 0): CronExpression {
            if (utcOffsetMinutes !in -MAX_OFFSET_MINUTES..MAX_OFFSET_MINUTES) {
                throw CronExpressionException(
                    "Invalid UTC offset $utcOffsetMinutes minutes: expected -$MAX_OFFSET_MINUTES..$MAX_OFFSET_MINUTES"
                )
            }
            val trimmed = expression.trim()
            if (trimmed.isEmpty()) throw CronExpressionException("Cron expression is empty")
            val fields = trimmed.split(Regex("\\s+"))
            if (fields.size != 5 && fields.size != 6) {
                throw CronExpressionException(
                    "Cron expression must have 5 or 6 whitespace-separated fields, found ${fields.size}: '$trimmed'"
                )
            }
            val hasSeconds = fields.size == 6
            val offset = if (hasSeconds) 1 else 0
            val seconds = if (hasSeconds) {
                parseCronField(fields[0], 1, "second", 0, 59, null, false, false)
            } else {
                intArrayOf(0)
            }
            val minutes = parseCronField(fields[offset], offset + 1, "minute", 0, 59, null, false, false)
            val hours = parseCronField(fields[offset + 1], offset + 2, "hour", 0, 23, null, false, false)
            val daysOfMonth = parseCronField(fields[offset + 2], offset + 3, "day-of-month", 1, 31, null, true, false)
            val months = parseCronField(fields[offset + 3], offset + 4, "month", 1, 12, MONTH_NAMES, false, false)
            val daysOfWeek = parseCronField(fields[offset + 4], offset + 5, "day-of-week", 0, 7, WEEKDAY_NAMES, true, true)
            val parsed = CronExpression(
                seconds = seconds,
                minutes = minutes,
                hours = hours,
                daysOfMonth = daysOfMonth,
                months = months,
                daysOfWeek = daysOfWeek,
                utcOffsetMinutes = utcOffsetMinutes,
            )
            if (parsed.nextAfter(VALIDATION_EPOCH_MILLIS) == null) {
                throw CronExpressionException(
                    "Invalid cron expression '$trimmed': day-of-month and month never match a real calendar date"
                )
            }
            return parsed
        }
    }
}

/** 公历日期，用于在 400 年窗口内逐日推进而无需平台日历 API。 */
private class CivilDate(val year: Long, val month: Int, val day: Int) {
    /** 返回下一天，跨月与跨年时自动进位。 */
    fun nextDay(): CivilDate {
        if (day < daysInMonth(year, month)) return CivilDate(year, month, day + 1)
        if (month < 12) return CivilDate(year, month + 1, 1)
        return CivilDate(year + 1, 1, 1)
    }
}

private const val MILLIS_PER_SECOND = 1000L
private const val SECONDS_PER_MINUTE = 60
private const val SECONDS_PER_HOUR = 3600
private const val SECONDS_PER_DAY = 86_400L
private const val MAX_OFFSET_MINUTES = 18 * 60
private const val MAX_SEARCH_DAYS = 146_097L
private const val VALIDATION_EPOCH_MILLIS = 0L

private val MONTH_NAMES: Map<String, Int> = mapOf(
    "JAN" to 1, "JANUARY" to 1,
    "FEB" to 2, "FEBRUARY" to 2,
    "MAR" to 3, "MARCH" to 3,
    "APR" to 4, "APRIL" to 4,
    "MAY" to 5,
    "JUN" to 6, "JUNE" to 6,
    "JUL" to 7, "JULY" to 7,
    "AUG" to 8, "AUGUST" to 8,
    "SEP" to 9, "SEPTEMBER" to 9,
    "OCT" to 10, "OCTOBER" to 10,
    "NOV" to 11, "NOVEMBER" to 11,
    "DEC" to 12, "DECEMBER" to 12,
)

private val WEEKDAY_NAMES: Map<String, Int> = mapOf(
    "SUN" to 0, "SUNDAY" to 0,
    "MON" to 1, "MONDAY" to 1,
    "TUE" to 2, "TUESDAY" to 2,
    "WED" to 3, "WEDNESDAY" to 3,
    "THU" to 4, "THURSDAY" to 4,
    "FRI" to 5, "FRIDAY" to 5,
    "SAT" to 6, "SATURDAY" to 6,
)

private fun cronFieldError(fieldNumber: Int, label: String, token: String, detail: String): Nothing =
    throw CronExpressionException("Invalid cron field $fieldNumber ($label) '$token': $detail")

/**
 * 解析单个 Cron 字段为升序允许值数组。`?` 仅在 [allowQuestion] 时单独接受；
 * [sundayAlias] 把 7 映射为 0，[names] 为空时只接受数字。
 */
private fun parseCronField(
    token: String,
    fieldNumber: Int,
    label: String,
    minimum: Int,
    maximum: Int,
    names: Map<String, Int>?,
    allowQuestion: Boolean,
    sundayAlias: Boolean,
): IntArray {
    fun fail(detail: String): Nothing = cronFieldError(fieldNumber, label, token, detail)

    fun parseValue(raw: String): Int {
        if (raw.isEmpty()) fail("missing value")
        val value = raw.toIntOrNull() ?: names?.get(raw.uppercase())
            ?: fail(if (names == null) "'$raw' is not a number" else "unknown name '$raw'")
        if (value < minimum || value > maximum) fail("value $value is outside $minimum..$maximum")
        return value
    }

    if (token.isEmpty()) fail("field is empty")
    if ('?' in token && (!allowQuestion || token != "?")) {
        fail("'?' is only allowed alone in day-of-month or day-of-week")
    }
    val allowed = BooleanArray(maximum - minimum + 1)
    if (token == "?") {
        allowed.fill(true)
    } else {
        for (item in token.split(',')) {
            if (item.isEmpty()) fail("list contains an empty item")
            val slashParts = item.split('/')
            if (slashParts.size > 2) fail("item '$item' has more than one '/'")
            val base = slashParts[0]
            if (base.isEmpty()) fail("item '$item' is missing a value before '/'")
            val step = if (slashParts.size == 2) {
                val rawStep = slashParts[1]
                if (rawStep.isEmpty() || rawStep.any { !it.isDigit() }) {
                    fail("step '$rawStep' must be a positive integer")
                }
                val parsedStep = rawStep.toIntOrNull() ?: fail("step '$rawStep' is too large")
                if (parsedStep <= 0) fail("step '$rawStep' must be at least 1")
                parsedStep
            } else {
                1
            }
            val start: Int
            val end: Int
            when {
                base == "*" -> {
                    start = minimum
                    end = maximum
                }
                '-' in base -> {
                    val bounds = base.split('-')
                    if (bounds.size != 2) fail("range '$base' must have exactly one '-'")
                    start = parseValue(bounds[0])
                    end = parseValue(bounds[1])
                    if (start > end) fail("range '$base' starts after it ends")
                }
                else -> {
                    start = parseValue(base)
                    end = if (slashParts.size == 2) maximum else start
                }
            }
            var value = start
            while (value <= end) {
                allowed[value - minimum] = true
                value += step
            }
        }
    }
    val values = mutableListOf<Int>()
    if (sundayAlias) {
        for (day in 0..6) {
            if (allowed[day] || (day == 0 && allowed[7])) values += day
        }
    } else {
        for (value in minimum..maximum) {
            if (allowed[value - minimum]) values += value
        }
    }
    if (values.isEmpty()) fail("field selects no values")
    return values.toIntArray()
}

private fun lowerBound(values: IntArray, target: Int): Int {
    var low = 0
    var high = values.size
    while (low < high) {
        val middle = (low + high) ushr 1
        if (values[middle] < target) low = middle + 1 else high = middle
    }
    return low
}

private fun addBounded(first: Long, second: Long): Long? = when {
    second > 0 && first > Long.MAX_VALUE - second -> null
    second < 0 && first < Long.MIN_VALUE - second -> null
    else -> first + second
}

private fun floorDiv(value: Long, divisor: Long): Long {
    val quotient = value / divisor
    return if (value % divisor != 0L && (value xor divisor) < 0L) quotient - 1L else quotient
}

private fun floorMod(value: Long, divisor: Long): Long = value - floorDiv(value, divisor) * divisor

private fun weekday(epochDay: Long): Int = floorMod(epochDay + 4L, 7L).toInt()

private fun daysInMonth(year: Long, month: Int): Int = when (month) {
    2 -> if (isLeapYear(year)) 29 else 28
    4, 6, 9, 11 -> 30
    else -> 31
}

private fun isLeapYear(year: Long): Boolean = year % 4L == 0L && (year % 100L != 0L || year % 400L == 0L)

private fun civilFromEpochDay(epochDay: Long): CivilDate {
    val z = epochDay + 719468L
    val era = floorDiv(z, 146_097L)
    val dayOfEra = z - era * 146_097L
    val yearOfEra = (dayOfEra - dayOfEra / 1460L + dayOfEra / 36_524L - dayOfEra / 146_096L) / 365L
    val year = yearOfEra + era * 400L
    val dayOfYear = dayOfEra - (365L * yearOfEra + yearOfEra / 4L - yearOfEra / 100L)
    val monthPrime = (5L * dayOfYear + 2L) / 153L
    val day = (dayOfYear - (153L * monthPrime + 2L) / 5L + 1L).toInt()
    val month = (monthPrime + if (monthPrime < 10L) 3L else -9L).toInt()
    return CivilDate(year + if (month <= 2) 1L else 0L, month, day)
}
