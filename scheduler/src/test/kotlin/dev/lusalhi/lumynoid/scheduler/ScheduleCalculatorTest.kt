package dev.lusalhi.lumynoid.scheduler

import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.TaskSchedule
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScheduleCalculatorTest {

    private fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int, zone: String, second: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hour, minute, second, 0, ZoneId.of(zone)).toInstant().toEpochMilli()

    @Test
    fun dailyNextFirePicksTodayWhenFutureAndTomorrowAtOrAfterTargetTime() {
        val schedule = TaskSchedule.Daily(hour = 9, minute = 30, zoneId = "Asia/Jakarta")

        val before = millis(2026, 12, 1, 9, 29, "Asia/Jakarta")
        assertEquals(millis(2026, 12, 1, 9, 30, "Asia/Jakarta"), ScheduleCalculator.nextFireAt(schedule, before))

        val exact = millis(2026, 12, 1, 9, 30, "Asia/Jakarta")
        assertEquals(millis(2026, 12, 2, 9, 30, "Asia/Jakarta"), ScheduleCalculator.nextFireAt(schedule, exact))

        val after = millis(2026, 12, 1, 14, 0, "Asia/Jakarta")
        assertEquals(millis(2026, 12, 2, 9, 30, "Asia/Jakarta"), ScheduleCalculator.nextFireAt(schedule, after))
    }

    @Test
    fun weeklyNextFirePicksNearestMatchingDayAndWrapsAcrossWeek() {
        // 2026-12-01 is Tuesday.
        val schedule = TaskSchedule.Weekly(
            days = setOf(ScheduleDayOfWeek.MONDAY, ScheduleDayOfWeek.THURSDAY),
            hour = 8,
            minute = 0,
            zoneId = "UTC",
        )

        // Tuesday 10:00 -> Thursday 2026-12-03 08:00.
        assertEquals(
            millis(2026, 12, 3, 8, 0, "UTC"),
            ScheduleCalculator.nextFireAt(schedule, millis(2026, 12, 1, 10, 0, "UTC")),
        )
        // Thursday 08:00 exact -> Monday 2026-12-07 08:00.
        assertEquals(
            millis(2026, 12, 7, 8, 0, "UTC"),
            ScheduleCalculator.nextFireAt(schedule, millis(2026, 12, 3, 8, 0, "UTC")),
        )
    }

    @Test
    fun dstSpringForwardGapResolvesForwardOnceThenReturnsToLocalTime() {
        // America/New_York springs forward on Sunday 2026-03-08: 02:00 EST -> 03:00 EDT.
        val zone = "America/New_York"
        val schedule = TaskSchedule.Daily(hour = 2, minute = 30, zoneId = zone)

        val beforeGap = millis(2026, 3, 8, 1, 59, zone)
        val gapFire = ScheduleCalculator.nextFireAt(schedule, beforeGap)!!
        val expectedGap = ZonedDateTime.of(2026, 3, 8, 3, 30, 0, 0, ZoneOffset.ofHours(-4)).toInstant().toEpochMilli()
        assertEquals(expectedGap, gapFire)

        // Next fire after the resolved gap instant returns to 02:30 EDT on 2026-03-09.
        val dayAfter = ScheduleCalculator.nextFireAt(schedule, gapFire)!!
        val expectedDayAfter = ZonedDateTime.of(2026, 3, 9, 2, 30, 0, 0, ZoneOffset.ofHours(-4)).toInstant().toEpochMilli()
        assertEquals(expectedDayAfter, dayAfter)
    }

    @Test
    fun dstFallBackOverlapFiresOncePerDayAtEarlierOffset() {
        // America/New_York falls back on Sunday 2026-11-01: 02:00 EDT -> 01:00 EST.
        val zone = "America/New_York"
        val schedule = TaskSchedule.Daily(hour = 1, minute = 30, zoneId = zone)

        val beforeOverlap = ZonedDateTime.of(2026, 11, 1, 0, 45, 0, 0, ZoneOffset.ofHours(-4)).toInstant().toEpochMilli()
        val firstOccurrence = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, ZoneOffset.ofHours(-4)).toInstant().toEpochMilli()
        val secondHourEarly = ZonedDateTime.of(2026, 11, 1, 1, 15, 0, 0, ZoneOffset.ofHours(-5)).toInstant().toEpochMilli()
        val nextDay = ZonedDateTime.of(2026, 11, 2, 1, 30, 0, 0, ZoneOffset.ofHours(-5)).toInstant().toEpochMilli()

        assertEquals(firstOccurrence, ScheduleCalculator.nextFireAt(schedule, beforeOverlap))
        // Immediately after first 01:30 EDT -> advances to Nov 2, not the second 01:30 EST.
        assertEquals(nextDay, ScheduleCalculator.nextFireAt(schedule, firstOccurrence))
        // Even inside the repeated 01:00 EST hour -> still advances to Nov 2 (never fires twice in one day).
        assertEquals(nextDay, ScheduleCalculator.nextFireAt(schedule, secondHourEarly))
    }

    @Test
    fun monthEndYearEndAndLeapYearRolloversAreExact() {
        val schedule = TaskSchedule.Daily(hour = 7, minute = 0, zoneId = "UTC")

        // Month-end Jan 31 -> Feb 1.
        assertEquals(
            millis(2026, 2, 1, 7, 0, "UTC"),
            ScheduleCalculator.nextFireAt(schedule, millis(2026, 1, 31, 7, 0, "UTC")),
        )
        // Leap year 2024: Feb 28 -> Feb 29 -> Mar 1.
        assertEquals(
            millis(2024, 2, 29, 7, 0, "UTC"),
            ScheduleCalculator.nextFireAt(schedule, millis(2024, 2, 28, 7, 0, "UTC")),
        )
        assertEquals(
            millis(2024, 3, 1, 7, 0, "UTC"),
            ScheduleCalculator.nextFireAt(schedule, millis(2024, 2, 29, 7, 0, "UTC")),
        )
        // Non-leap year 2025: Feb 28 -> Mar 1.
        assertEquals(
            millis(2025, 3, 1, 7, 0, "UTC"),
            ScheduleCalculator.nextFireAt(schedule, millis(2025, 2, 28, 7, 0, "UTC")),
        )
        // Year-end Dec 31 -> Jan 1.
        assertEquals(
            millis(2027, 1, 1, 7, 0, "UTC"),
            ScheduleCalculator.nextFireAt(schedule, millis(2026, 12, 31, 7, 0, "UTC")),
        )
    }

    @Test
    fun zoneShiftUpdatesRecurringWallClockTimeAndKeepsOnceUnchanged() {
        val now = millis(2026, 12, 1, 10, 0, "Asia/Jakarta") // 03:00Z = 12:00 Asia/Tokyo
        val daily = TaskSchedule.Daily(hour = 9, minute = 0, zoneId = "Asia/Jakarta")
        val shifted = ScheduleCalculator.withRecurringZone(daily, "Asia/Tokyo")
        assertEquals(TaskSchedule.Daily(9, 0, "Asia/Tokyo"), shifted)
        assertEquals(
            millis(2026, 12, 2, 9, 0, "Asia/Tokyo"),
            ScheduleCalculator.nextFireAt(shifted, now),
        )

        val once = TaskSchedule.Once(now + 60_000L, "Asia/Jakarta")
        assertEquals(once, ScheduleCalculator.withRecurringZone(once, "Asia/Tokyo"))
    }

    @Test
    fun invalidScheduleInputsReturnNull() {
        val now = millis(2026, 12, 1, 10, 0, "UTC")
        assertNull(ScheduleCalculator.nextFireAt(TaskSchedule.Daily(-1, 0, "UTC"), now))
        assertNull(ScheduleCalculator.nextFireAt(TaskSchedule.Daily(24, 0, "UTC"), now))
        assertNull(ScheduleCalculator.nextFireAt(TaskSchedule.Daily(9, -1, "UTC"), now))
        assertNull(ScheduleCalculator.nextFireAt(TaskSchedule.Daily(9, 60, "UTC"), now))
        assertNull(ScheduleCalculator.nextFireAt(TaskSchedule.Daily(9, 0, "Not/A_Zone"), now))
        assertNull(ScheduleCalculator.nextFireAt(TaskSchedule.Daily(9, 0, ""), now))
        assertNull(ScheduleCalculator.nextFireAt(TaskSchedule.Weekly(emptySet(), 9, 0, "UTC"), now))
        assertNull(ScheduleCalculator.nextFireAt(TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.MONDAY), 25, 0, "UTC"), now))
        assertNull(ScheduleCalculator.nextFireAt(TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.MONDAY), 9, 0, "Bad/Zone"), now))
        assertNull(ScheduleCalculator.nextFireAt(TaskSchedule.Once(now, "UTC"), now))
        assertNull(ScheduleCalculator.nextFireAt(TaskSchedule.Once(now + 1_000L, "Bad/Zone"), now))
    }

    @Test
    fun latestMissedSlotReturnsNullWhenFutureAndLatestOccurrenceWhenMultipleMissed() {
        val daily = TaskSchedule.Daily(hour = 9, minute = 0, zoneId = "UTC")
        val dec1 = millis(2026, 12, 1, 9, 0, "UTC")
        val dec3 = millis(2026, 12, 3, 9, 0, "UTC")

        // Future nextFire -> not missed.
        assertNull(ScheduleCalculator.latestMissedSlot(daily, dec1, millis(2026, 12, 1, 8, 59, "UTC")))
        assertNull(ScheduleCalculator.latestMissedSlot(daily, null, millis(2026, 12, 3, 10, 0, "UTC")))

        // Missed Dec 1, Dec 2, Dec 3 -> latest missed is Dec 3 09:00.
        assertEquals(dec3, ScheduleCalculator.latestMissedSlot(daily, dec1, millis(2026, 12, 3, 14, 0, "UTC")))
        // Exact boundary now == storedNext -> returns storedNext.
        assertEquals(dec1, ScheduleCalculator.latestMissedSlot(daily, dec1, dec1))

        // Weekly Mon + Wed missed across Dec 2 (Wed) and Dec 7 (Mon), boots Tue Dec 8 10:00 -> Dec 7 (Mon).
        val weekly = TaskSchedule.Weekly(
            days = setOf(ScheduleDayOfWeek.MONDAY, ScheduleDayOfWeek.WEDNESDAY),
            hour = 9,
            minute = 0,
            zoneId = "UTC",
        )
        val dec2 = millis(2026, 12, 2, 9, 0, "UTC")
        val dec7 = millis(2026, 12, 7, 9, 0, "UTC")
        assertEquals(dec7, ScheduleCalculator.latestMissedSlot(weekly, dec2, millis(2026, 12, 8, 10, 0, "UTC")))

        // Once missed -> returns stored triggerAt.
        val once = TaskSchedule.Once(dec1, "UTC")
        assertEquals(dec1, ScheduleCalculator.latestMissedSlot(once, dec1, millis(2026, 12, 5, 0, 0, "UTC")))
    }
}
