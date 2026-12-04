package com.example.qqaihelper.data

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * 有界重复规则计算器（design-notes:105 / DESIGN.md:1063-1099）。
 *
 * 仅支持以下文法，**不是**完整 iCalendar：
 *  - `FREQ=DAILY[;INTERVAL=n]`
 *  - `FREQ=WEEKLY;BYDAY=MO,TU,...[;INTERVAL=n]`
 *  - 可选 `;UNTIL=<规范化 ISO-8601 UTC>`（包含边界）
 *
 * 计算在 epoch millis 下进行，但日期推进用 [LocalDate.plusDays]/[LocalDate.plusWeeks]
 * 加 [LocalTime]，再经注入的 [ZoneId] 转回 epoch——因此跨 DST 保持本地墙钟时间，
 * 不会因 UTC 偏移变化而漂移。非法规则抛 [IllegalArgumentException]，调用方据此
 * 保留原数据（DESIGN.md 任务5约束）。
 */
object RecurrenceCalculator {

    private val DAY_MAP: Map<String, DayOfWeek> = mapOf(
        "MO" to DayOfWeek.MONDAY,
        "TU" to DayOfWeek.TUESDAY,
        "WE" to DayOfWeek.WEDNESDAY,
        "TH" to DayOfWeek.THURSDAY,
        "FR" to DayOfWeek.FRIDAY,
        "SA" to DayOfWeek.SATURDAY,
        "SU" to DayOfWeek.SUNDAY
    )

    private const val MILLIS_PER_DAY = 86_400_000L
    private const val MAX_ITERATIONS = 100_000

    private data class ParsedRule(
        val freq: String,
        val interval: Int,
        val byDay: Set<DayOfWeek>?,
        val untilEpoch: Long?
    )

    /**
     * 返回严格晚于 [after] 的下一次发生时间（epoch millis），或 null 表示序列已穷尽
     * （越过 UNTIL 或无更多发生）。[firstDue] 是序列起点（item.due，永不改写）。
     */
    fun next(after: Long, firstDue: Long, rule: String, zone: ZoneId): Long? {
        val parsed = parse(rule)
        val firstDueZoned = Instant.ofEpochMilli(firstDue).atZone(zone)
        val localTime: LocalTime = firstDueZoned.toLocalTime()
        val firstDueDate: LocalDate = firstDueZoned.toLocalDate()

        val best: Long? = when (parsed.freq) {
            "DAILY" -> nextDaily(after, firstDue, firstDueDate, localTime, parsed.interval, zone)
            else -> nextWeekly(after, firstDue, firstDueDate, localTime, parsed, zone)
        }
        if (best == null) return null
        val until = parsed.untilEpoch
        if (until != null && best > until) return null
        return best
    }

    private fun nextDaily(
        after: Long,
        firstDue: Long,
        firstDueDate: LocalDate,
        localTime: LocalTime,
        interval: Int,
        zone: ZoneId
    ): Long? {
        var n = startIndex(after, firstDue, interval.toLong() * MILLIS_PER_DAY)
        while (n < MAX_ITERATIONS) {
            val epoch = firstDueDate.plusDays(n * interval.toLong())
                .atTime(localTime).atZone(zone).toInstant().toEpochMilli()
            if (epoch >= firstDue && epoch > after) return epoch
            n++
        }
        return null
    }

    private fun nextWeekly(
        after: Long,
        firstDue: Long,
        firstDueDate: LocalDate,
        localTime: LocalTime,
        parsed: ParsedRule,
        zone: ZoneId
    ): Long? {
        val byDay = parsed.byDay ?: error("WEEKLY requires BYDAY (validated in parse)")
        val anchorMonday = firstDueDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        var k = startIndex(after, firstDue, parsed.interval.toLong() * 7 * MILLIS_PER_DAY)
        while (k < MAX_ITERATIONS) {
            val weekMonday = anchorMonday.plusWeeks(k * parsed.interval.toLong())
            val candidates = byDay.map { dow ->
                weekMonday.with(TemporalAdjusters.nextOrSame(dow))
                    .atTime(localTime).atZone(zone).toInstant().toEpochMilli()
            }.filter { it >= firstDue }.sorted()
            for (candidate in candidates) {
                if (candidate > after) return candidate
            }
            k++
        }
        return null
    }

    /** 估算迭代起点，避免从 0 逐周/逐日扫描跨越长时间跨度；保留 2 个周期的安全余量。 */
    private fun startIndex(after: Long, firstDue: Long, periodMillis: Long): Int {
        if (after <= firstDue || periodMillis <= 0) return 0
        val approx = (after - firstDue) / periodMillis
        return maxOf(0, (approx - 2).toInt())
    }

    private fun parse(rule: String): ParsedRule {
        var freq: String? = null
        var interval = 1
        var byDay: Set<DayOfWeek>? = null
        var untilEpoch: Long? = null

        for (part in rule.split(";")) {
            val eq = part.indexOf('=')
            if (eq <= 0) throw IllegalArgumentException("Malformed recurrence part: '$part'")
            val key = part.substring(0, eq)
            val value = part.substring(eq + 1)
            when (key) {
                "FREQ" -> {
                    if (value != "DAILY" && value != "WEEKLY") {
                        throw IllegalArgumentException("Unsupported FREQ: '$value'")
                    }
                    freq = value
                }
                "INTERVAL" -> {
                    val parsedInterval = value.toIntOrNull()
                        ?: throw IllegalArgumentException("Non-integer INTERVAL: '$value'")
                    if (parsedInterval < 1) throw IllegalArgumentException("INTERVAL must be >= 1: '$value'")
                    interval = parsedInterval
                }
                "BYDAY" -> byDay = parseByDay(value)
                "UNTIL" -> untilEpoch = parseUntil(value)
                else -> throw IllegalArgumentException("Unknown recurrence key: '$key'")
            }
        }

        val resolvedFreq = freq ?: throw IllegalArgumentException("Missing FREQ in rule: '$rule'")
        if (resolvedFreq == "WEEKLY" && byDay.isNullOrEmpty()) {
            throw IllegalArgumentException("WEEKLY rule requires BYDAY: '$rule'")
        }
        return ParsedRule(resolvedFreq, interval, byDay, untilEpoch)
    }

    private fun parseByDay(value: String): Set<DayOfWeek> {
        if (value.isBlank()) throw IllegalArgumentException("Empty BYDAY")
        val days = value.split(",").map { token ->
            DAY_MAP[token.trim()]
                ?: throw IllegalArgumentException("Unknown BYDAY token: '$token'")
        }.toSet()
        if (days.isEmpty()) throw IllegalArgumentException("Empty BYDAY")
        return days
    }

    private fun parseUntil(value: String): Long =
        try {
            ScheduleTime.epoch(value)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid UNTIL timestamp: '$value'", e)
        }
}
