package dev.lusalhi.lumynoid.scheduler

import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.TaskSchedule
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Pure local wall-clock schedule calculation across DST gaps/overlaps, zone shifts, month-end,
 * and leap years (AD-16).
 *
 * Each matching local calendar date maps to exactly one canonical instant via
 * `ZonedDateTime.of(date, localTime, zone)`:
 * - DST spring-forward gaps resolve forward once by the gap duration.
 * - DST fall-back overlaps use the earlier offset, so a schedule fires at most once per day.
 */
object ScheduleCalculator {

    fun isValidZoneId(zoneId: String): Boolean = parseZoneId(zoneId) != null

    /** Returns the next fire epoch millis strictly greater than [afterMillis], or null if invalid or non-future. */
    fun nextFireAt(schedule: TaskSchedule, afterMillis: Long): Long? = when (schedule) {
        is TaskSchedule.Once -> {
            if (parseZoneId(schedule.zoneId) == null) null
            else schedule.triggerAtMillis.takeIf { it > afterMillis }
        }
        is TaskSchedule.Daily -> {
            val zone = parseZoneId(schedule.zoneId) ?: return null
            if (!isValidTime(schedule.hour, schedule.minute)) return null
            val localTime = LocalTime.of(schedule.hour, schedule.minute)
            val baseDate = Instant.ofEpochMilli(afterMillis).atZone(zone).toLocalDate().minusDays(1)
            (0L..7L).firstNotNullOfOrNull { offset ->
                val candidate = ZonedDateTime.of(baseDate.plusDays(offset), localTime, zone).toInstant().toEpochMilli()
                candidate.takeIf { it > afterMillis }
            }
        }
        is TaskSchedule.Weekly -> {
            val zone = parseZoneId(schedule.zoneId) ?: return null
            if (schedule.days.isEmpty() || !isValidTime(schedule.hour, schedule.minute)) return null
            val targetDays = schedule.days.mapTo(HashSet(schedule.days.size)) { it.toJavaDayOfWeek() }
            val localTime = LocalTime.of(schedule.hour, schedule.minute)
            val baseDate = Instant.ofEpochMilli(afterMillis).atZone(zone).toLocalDate().minusDays(1)
            (0L..14L).firstNotNullOfOrNull { offset ->
                val date = baseDate.plusDays(offset)
                if (date.dayOfWeek !in targetDays) return@firstNotNullOfOrNull null
                val candidate = ZonedDateTime.of(date, localTime, zone).toInstant().toEpochMilli()
                candidate.takeIf { it > afterMillis }
            }
        }
    }

    /**
     * Returns the latest missed occurrence at or before [nowMillis] when [storedNextFireAtMillis]
     * is due (`<= nowMillis`), or null when the schedule has not missed a fire.
     */
    fun latestMissedSlot(
        schedule: TaskSchedule,
        storedNextFireAtMillis: Long?,
        nowMillis: Long,
    ): Long? {
        if (storedNextFireAtMillis == null || storedNextFireAtMillis > nowMillis) return null
        return when (schedule) {
            is TaskSchedule.Once -> storedNextFireAtMillis
            is TaskSchedule.Daily -> {
                val zone = parseZoneId(schedule.zoneId) ?: return storedNextFireAtMillis
                if (!isValidTime(schedule.hour, schedule.minute)) return storedNextFireAtMillis
                val localTime = LocalTime.of(schedule.hour, schedule.minute)
                val nowDate = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
                for (offset in 1L downTo -7L) {
                    val candidate = ZonedDateTime.of(nowDate.plusDays(offset), localTime, zone).toInstant().toEpochMilli()
                    if (candidate <= nowMillis) {
                        return if (candidate >= storedNextFireAtMillis) candidate else storedNextFireAtMillis
                    }
                }
                storedNextFireAtMillis
            }
            is TaskSchedule.Weekly -> {
                val zone = parseZoneId(schedule.zoneId) ?: return storedNextFireAtMillis
                if (schedule.days.isEmpty() || !isValidTime(schedule.hour, schedule.minute)) return storedNextFireAtMillis
                val targetDays = schedule.days.mapTo(HashSet(schedule.days.size)) { it.toJavaDayOfWeek() }
                val localTime = LocalTime.of(schedule.hour, schedule.minute)
                val nowDate = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
                for (offset in 1L downTo -14L) {
                    val date = nowDate.plusDays(offset)
                    if (date.dayOfWeek !in targetDays) continue
                    val candidate = ZonedDateTime.of(date, localTime, zone).toInstant().toEpochMilli()
                    if (candidate <= nowMillis) {
                        return if (candidate >= storedNextFireAtMillis) candidate else storedNextFireAtMillis
                    }
                }
                storedNextFireAtMillis
            }
        }
    }

    /** Returns a copy with [zoneId] for recurring local-time schedules; leaves [TaskSchedule.Once] unchanged. */
    fun withRecurringZone(schedule: TaskSchedule, zoneId: String): TaskSchedule = when (schedule) {
        is TaskSchedule.Once -> schedule
        is TaskSchedule.Daily -> schedule.copy(zoneId = zoneId)
        is TaskSchedule.Weekly -> schedule.copy(zoneId = zoneId)
    }

    private fun parseZoneId(zoneId: String): ZoneId? =
        if (zoneId.isBlank()) null else runCatching { ZoneId.of(zoneId) }.getOrNull()

    private fun isValidTime(hour: Int, minute: Int): Boolean =
        hour in 0..23 && minute in 0..59

    private fun ScheduleDayOfWeek.toJavaDayOfWeek(): DayOfWeek = when (this) {
        ScheduleDayOfWeek.MONDAY -> DayOfWeek.MONDAY
        ScheduleDayOfWeek.TUESDAY -> DayOfWeek.TUESDAY
        ScheduleDayOfWeek.WEDNESDAY -> DayOfWeek.WEDNESDAY
        ScheduleDayOfWeek.THURSDAY -> DayOfWeek.THURSDAY
        ScheduleDayOfWeek.FRIDAY -> DayOfWeek.FRIDAY
        ScheduleDayOfWeek.SATURDAY -> DayOfWeek.SATURDAY
        ScheduleDayOfWeek.SUNDAY -> DayOfWeek.SUNDAY
    }
}
