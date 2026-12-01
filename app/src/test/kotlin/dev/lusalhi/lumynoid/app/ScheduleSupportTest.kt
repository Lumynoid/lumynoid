package dev.lusalhi.lumynoid.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class ScheduleSupportTest {

    @Test
    fun resultPreviewCollapsesWhitespaceAndTruncatesWithEllipsis() {
        assertEquals("Hello world", resultPreview("  Hello\n   world  "))
        val longText = "a".repeat(250)
        val preview = resultPreview(longText, maxChars = 20)
        assertEquals("a".repeat(20) + "…", preview)
    }

    @Test
    fun formatDateTimeRespectsSystem24HourPreference() {
        val dt = ZonedDateTime.of(2026, 12, 1, 15, 7, 0, 0, ZoneId.of("UTC"))
        val twentyFour = Formatters.formatDateTime(dt, is24Hour = true, locale = Locale.US)
        val twelve = Formatters.formatDateTime(dt, is24Hour = false, locale = Locale.US)

        assertTrue("Expected 15:07 in $twentyFour", twentyFour.endsWith("15:07"))
        assertTrue("Expected 3:07 PM in $twelve", twelve.endsWith("3:07 PM"))
    }

    @Test
    fun defaultOnceTriggerMillisIsAlwaysInTheFutureOnMinuteBoundary() {
        val zone = ZoneId.of("UTC")
        val now = ZonedDateTime.of(2026, 12, 1, 12, 0, 45, 0, zone).toInstant().toEpochMilli()
        val trigger = defaultOnceTriggerMillis(now, zone)
        assertTrue(trigger > now)
        assertEquals(0L, trigger % 60_000L)
    }

    @Test
    fun manifestDeclaresPrivateScheduleReceiverAndResultLinkActivity() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml"))
        val receivers = (0 until doc.getElementsByTagName("receiver").length)
            .map { doc.getElementsByTagName("receiver").item(it) as Element }
        val scheduleReceiver = receivers.single { it.getAttribute("android:name") == ".ScheduleAlarmReceiver" }
        assertEquals("false", scheduleReceiver.getAttribute("android:exported"))

        val activities = (0 until doc.getElementsByTagName("activity").length)
            .map { doc.getElementsByTagName("activity").item(it) as Element }
        val resultLink = activities.single { it.getAttribute("android:name") == ".ResultLinkActivity" }
        assertEquals("false", resultLink.getAttribute("android:exported"))
    }
}
