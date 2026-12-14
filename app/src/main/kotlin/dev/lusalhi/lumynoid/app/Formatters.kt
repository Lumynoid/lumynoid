package dev.lusalhi.lumynoid.app

import android.content.Context
import android.text.format.DateFormat
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Single place for formatting numbers and timestamps in `:app`; times respect the system 24-hour clock setting. */
internal object Formatters {
    fun formatDateTime(context: Context, epochMillis: Long, zoneId: String?): String =
        formatDateTime(epochMillis, zoneId, DateFormat.is24HourFormat(context), Locale.getDefault())

    internal fun formatDateTime(
        epochMillis: Long,
        zoneId: String?,
        is24Hour: Boolean,
        locale: Locale,
        defaultZone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val zone = zoneId?.takeIf { it.isNotBlank() }?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: defaultZone
        val dateTime = Instant.ofEpochMilli(epochMillis).atZone(zone)
        return formatDateTime(dateTime, is24Hour, locale)
    }

    internal fun formatDateTime(dateTime: ZonedDateTime, is24Hour: Boolean, locale: Locale): String {
        val date = formatDate(dateTime.toLocalDate(), locale)
        val timePattern = if (is24Hour) "HH:mm" else "h:mm a"
        val time = dateTime.format(DateTimeFormatter.ofPattern(timePattern, locale))
        return "$date · $time"
    }

    fun formatDate(date: LocalDate, locale: Locale = Locale.getDefault()): String =
        date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))

    fun formatTime(context: Context, hour: Int, minute: Int): String =
        formatTime(hour, minute, DateFormat.is24HourFormat(context), Locale.getDefault())

    internal fun formatTime(hour: Int, minute: Int, is24Hour: Boolean, locale: Locale): String {
        val timePattern = if (is24Hour) "HH:mm" else "h:mm a"
        return LocalTime.of(hour, minute).format(DateTimeFormatter.ofPattern(timePattern, locale))
    }

    /** A whole number with the digit grouping of the reader's locale. */
    internal fun formatCount(count: Long, locale: Locale): String = NumberFormat.getIntegerInstance(locale).format(count)
}
