package com.example.qqaihelper.data

import java.time.ZoneId
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pure-JVM tests for the bounded recurrence grammar (design-notes:105):
 * `FREQ=DAILY;INTERVAL=n`, `FREQ=WEEKLY;BYDAY=MO,...;INTERVAL=n`, optional
 * `UNTIL=<normalized ISO-8601 UTC>`. Not full iCalendar. [RecurrenceCalculator.next]
 * works in epoch millis with an injected [java.util.TimeZone] so DST is testable.
 */
class RecurrenceCalculatorTest {

    private val utc: ZoneId = ZoneId.of("UTC")

    // 2026-11-09T08:00:00.000Z is a Monday.
    private val monday8am = isoToEpoch("2026-11-09T08:00:00.000Z")

    @Test
    fun dailyAdvancesOneDayAtATime() {
        val after = monday8am + TimeUnit.HOURS.toMillis(1) // just past first occurrence
        val next = RecurrenceCalculator.next(after, monday8am, "FREQ=DAILY", utc)
        assertEquals(monday8am + TimeUnit.DAYS.toMillis(1), next)
    }

    @Test
    fun dailyWithIntervalTwo() {
        val after = monday8am + TimeUnit.HOURS.toMillis(1)
        val next = RecurrenceCalculator.next(after, monday8am, "FREQ=DAILY;INTERVAL=2", utc)
        assertEquals(monday8am + TimeUnit.DAYS.toMillis(2), next)
    }

    @Test
    fun dailySkipsMultipleElapsedPeriodsToFirstFuture() {
        // after is 3.5 days past firstDue → next daily occurrence is day 4.
        val after = monday8am + TimeUnit.DAYS.toMillis(3) + TimeUnit.HOURS.toMillis(12)
        val next = RecurrenceCalculator.next(after, monday8am, "FREQ=DAILY", utc)
        assertEquals(monday8am + TimeUnit.DAYS.toMillis(4), next)
    }

    @Test
    fun weeklyBydayPicksNextListedWeekday() {
        // First due Monday; rule weekly on WE,FR. After Monday evening → Wednesday.
        val after = monday8am + TimeUnit.HOURS.toMillis(2)
        val next = RecurrenceCalculator.next(after, monday8am, "FREQ=WEEKLY;BYDAY=WE,FR", utc)
        // Wednesday 2026-11-11T08:00Z
        assertEquals(isoToEpoch("2026-11-11T08:00:00.000Z"), next)
    }

    @Test
    fun weeklyBydayWrapsToFollowingWeek() {
        // After Friday evening → next is the following Monday? No: BYDAY=MO only.
        // firstDue Monday; after = Saturday → next Monday (+7 days).
        val saturday = monday8am + TimeUnit.DAYS.toMillis(5)
        val next = RecurrenceCalculator.next(saturday, monday8am, "FREQ=WEEKLY;BYDAY=MO", utc)
        assertEquals(monday8am + TimeUnit.DAYS.toMillis(7), next)
    }

    @Test
    fun weeklyIntervalTwoSkipsAWeek() {
        // BYDAY=MO, INTERVAL=2 → occurrences every other Monday.
        val after = monday8am + TimeUnit.HOURS.toMillis(1)
        val next = RecurrenceCalculator.next(after, monday8am, "FREQ=WEEKLY;BYDAY=MO;INTERVAL=2", utc)
        assertEquals(monday8am + TimeUnit.DAYS.toMillis(14), next)
    }

    @Test
    fun untilBoundaryInclusiveThenStops() {
        // UNTIL exactly at the next occurrence → that occurrence is returned (inclusive).
        val nextDay = monday8am + TimeUnit.DAYS.toMillis(1)
        val untilIso = ScheduleTime.iso(nextDay)
        val inclusive = RecurrenceCalculator.next(
            monday8am + 1000, monday8am, "FREQ=DAILY;UNTIL=$untilIso", utc
        )
        assertEquals(nextDay, inclusive)

        // UNTIL before the next occurrence → null (series exhausted).
        val earlyUntil = ScheduleTime.iso(monday8am + TimeUnit.HOURS.toMillis(12))
        val exhausted = RecurrenceCalculator.next(
            monday8am + 1000, monday8am, "FREQ=DAILY;UNTIL=$earlyUntil", utc
        )
        assertNull(exhausted)
    }

    @Test
    fun dstTransitionKeepsLocalWallClockTime() {
        // America/New_York: DST ends 2026-11-01 02:00 local (clocks fall back to 01:00).
        val ny = ZoneId.of("America/New_York")
        // First due 2026-10-30T08:00 local (EDT, UTC-4).
        val firstDue = zonedEpoch("2026-10-30T08:00:00", ny)
        // Advance past the 10-31 occurrence; next daily occurrence is 11-01 08:00 local.
        val after = zonedEpoch("2026-10-31T09:00:00", ny)
        val next = RecurrenceCalculator.next(after, firstDue, "FREQ=DAILY", ny)

        // The contract: local wall-clock time is preserved across the DST boundary,
        // even though the UTC offset shifts from EDT (-4) to EST (-5).
        val nextLocal = java.time.Instant.ofEpochMilli(next!!).atZone(ny).toLocalDateTime()
        assertEquals(java.time.LocalDateTime.parse("2026-11-01T08:00:00"), nextLocal)
        // 10-31 08:00 local is EDT (12:00Z); 11-01 08:00 local is EST (13:00Z) → 25h apart.
        assertEquals(
            TimeUnit.HOURS.toMillis(25),
            zonedEpoch("2026-11-01T08:00:00", ny) - zonedEpoch("2026-10-31T08:00:00", ny)
        )
    }

    @Test
    fun alreadyFutureFirstDueWithPastAfterReturnsFirstDue() {
        // If firstDue is already after `after`, the next occurrence is firstDue itself.
        val after = monday8am - TimeUnit.DAYS.toMillis(1)
        val next = RecurrenceCalculator.next(after, monday8am, "FREQ=DAILY", utc)
        assertEquals(monday8am, next)
    }

    @Test
    fun invalidRulesThrowAndPreserveNothing() {
        for (bad in listOf(
            "", "FREQ=HOURLY", "FREQ=", "INTERVAL=0", "FREQ=DAILY;INTERVAL=x",
            "FREQ=WEEKLY;BYDAY=XX", "FREQ=WEEKLY", "FREQ=DAILY;UNTIL=not-a-date", "garbage"
        )) {
            try {
                RecurrenceCalculator.next(monday8am + 1000, monday8am, bad, utc)
                fail("Expected IllegalArgumentException for rule: '$bad'")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    private fun isoToEpoch(iso: String): Long = ScheduleTime.epoch(iso)

    private fun zonedEpoch(localNoZone: String, zone: ZoneId): Long =
        java.time.LocalDateTime.parse(localNoZone).atZone(zone).toInstant().toEpochMilli()
}
