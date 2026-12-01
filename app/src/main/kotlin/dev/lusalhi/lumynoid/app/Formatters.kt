package dev.lusalhi.lumynoid.app

import android.content.Context
import android.text.format.DateFormat
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Single place for formatting timestamps in `:app`, respecting the system 24-hour clock setting. */
internal object Formatters {
    fun formatDateTime(context: Context, epochMillis: Long, zoneId: String): String {
        val zone = runCatching { ZoneId.of(zoneId) }.getOrElse { ZoneId.systemDefault() }
        val dateTime = Instant.ofEpochMilli(epochMillis).atZone(zone)
        return formatDateTime(dateTime, DateFormat.is24HourFormat(context), Locale.getDefault())
    }

    internal fun formatDateTime(dateTime: ZonedDateTime, is24Hour: Boolean, locale: Locale): String {
        val date = dateTime.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
        val timePattern = if (is24Hour) "HH:mm" else "h:mm a"
        val time = dateTime.format(DateTimeFormatter.ofPattern(timePattern, locale))
        return "$date · $time"
    }

    fun formatTime(context: Context, hour: Int, minute: Int): String =
        formatTime(hour, minute, DateFormat.is24HourFormat(context), Locale.getDefault())

    internal fun formatTime(hour: Int, minute: Int, is24Hour: Boolean, locale: Locale): String {
        val timePattern = if (is24Hour) "HH:mm" else "h:mm a"
        return LocalTime.of(hour, minute).format(DateTimeFormatter.ofPattern(timePattern, locale))
    }
}
