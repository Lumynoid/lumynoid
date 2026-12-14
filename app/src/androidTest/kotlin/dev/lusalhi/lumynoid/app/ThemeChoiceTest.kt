package dev.lusalhi.lumynoid.app

import android.app.Activity
import android.app.UiModeManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.lusalhi.lumynoid.core.ProviderDraft
import dev.lusalhi.lumynoid.core.ProviderSaveResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ThemeChoiceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as LumynoidApp
    private val automation = instrumentation.uiAutomation
    private val opened = mutableListOf<Activity>()
    /** The phone's night setting before a test forced it ("yes", "no", "auto"...); null when untouched. */
    private var phoneNight: String? = null

    @Before
    fun startOnSystem() = resetToSystem()

    @After
    fun backToSystem() {
        instrumentation.runOnMainSync {
            resumed().forEach(Activity::finish)
            opened.forEach(Activity::finish)
        }
        resetToSystem()
        phoneNight?.let { shell("cmd uimode night $it") }
        instrumentation.waitForIdleSync()
    }

    @Test
    fun settingsAppearanceSheetAppliesDarkAndTheRowShowsIt() {
        runBlocking {
            if (Build.VERSION.SDK_INT >= 33) {
                automation.grantRuntimePermission(app.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
            }
            if (app.graph.providerAdmin.overview().active == null) {
                assertEquals(ProviderSaveResult.SAVED, app.graph.providerAdmin.save(ProviderDraft(
                    id = null, presetId = null, name = "Theme fixture", baseUrl = "https://fixture.invalid/v1",
                    apiKey = "local-fixture", model = "theme-fixture", makeActive = true,
                )))
            }
            // A light phone, so picking Dark must relaunch the activity into night mode.
            phoneNight = shell("cmd uimode night").substringAfter("Night mode:").trim().ifEmpty { "auto" }
            shell("cmd uimode night no")
            val activity = instrumentation.startActivitySync(
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as MainActivity
            opened += activity
            awaitResumedNight(false)
            lateinit var model: ChatViewModel
            instrumentation.runOnMainSync { model = ViewModelProvider(activity)[ChatViewModel::class.java] }
            withTimeout(12_000) { model.state.first { it.screen == Screen.CHAT } }
            instrumentation.runOnMainSync { model.openSettings() }
            await(app.getString(R.string.settings_appearance_detail))

            tap(app.getString(R.string.settings_appearance))
            val dark = app.getString(R.string.theme_mode_dark)
            val darkRow = option(await(dark))
            assertFalse(darkRow.isChecked)
            assertTrue(option(await(app.getString(R.string.theme_mode_system))).isChecked)
            assertTrue(darkRow.performAction(AccessibilityNodeInfo.ACTION_CLICK))

            // API 31+ the system relaunches the activity; before that the app recreates it.
            instrumentation.waitForIdleSync()
            awaitResumedNight(true)
            assertEquals(ThemeMode.DARK, ThemeModeStore(app).read())
            assertEquals(ThemeMode.DARK, app.graph.themeMode.mode.value)
            // The sheet is closed after the recreate, so the only "Dark" left is the row's detail line.
            await(dark)
            assertEquals(1, count(app.getString(R.string.settings_appearance)))
            assertEquals(0, count(app.getString(R.string.settings_appearance_detail)))
        }
    }

    @Test
    fun lookStepOffersTheThreeModesAsOneGroupWithSystemSelected() {
        mount {
            // A local value: tapping a card here must not change the app's real setting.
            var mode by remember { mutableStateOf(app.graph.themeMode.mode.value) }
            ThemeStepScreen(mode, { mode = it }, onBack = {}, onContinue = {})
        }
        await(app.getString(R.string.onboarding_theme_title))
        await(app.getString(R.string.onboarding_step, 1, 6))
        await(app.getString(R.string.onboarding_theme_system_detail))
        val labels = ThemeMode.entries.map { app.getString(it.labelRes()) }
        val cards = labels.map { option(await(it)) }
        for ((index, card) in cards.withIndex()) {
            assertEquals(labels[index], index == 0, card.isChecked)
            assertTrue(labels[index], card.hasChild("android.widget.RadioButton"))
        }
        // One group of three, so TalkBack reads each card as an option of it.
        val group = checkNotNull(cards[0].parent)
        assertEquals(1, cards.map { it.parent }.toSet().size)
        val info = checkNotNull(group.collectionInfo) { "The cards are not one selectable group" }
        assertEquals(3, maxOf(info.rowCount, info.columnCount))
        await(app.getString(R.string.onboarding_continue))

        assertTrue(cards[2].performAction(AccessibilityNodeInfo.ACTION_CLICK))
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (!option(await(labels[2])).isChecked && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        assertTrue(option(await(labels[2])).isChecked)
        assertFalse(option(await(labels[0])).isChecked)
        assertEquals(ThemeMode.SYSTEM, ThemeModeStore(app).read())
    }

    @Test
    fun welcomeNoLongerOffersTheTheme() {
        mount { WelcomeScreen(onStart = {}) }
        // Wait for the screen itself first, so the absence below is not just an empty first frame.
        await(app.getString(R.string.onboarding_welcome_action))
        for (mode in ThemeMode.entries) assertEquals(0, count(app.getString(mode.labelRes())))
    }

    private fun mount(content: @Composable () -> Unit) {
        val host = instrumentation.startActivitySync(
            Intent(app, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ComponentActivity
        opened += host
        instrumentation.runOnMainSync { host.setContent { LumynoidTheme { content() } } }
    }

    private fun resetToSystem() {
        instrumentation.runOnMainSync { app.graph.themeMode.choose(ThemeMode.SYSTEM) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            app.getSystemService(UiModeManager::class.java).setApplicationNightMode(UiModeManager.MODE_NIGHT_AUTO)
        }
        assertEquals(ThemeMode.SYSTEM, ThemeModeStore(app).read())
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use {
            it.readBytes().decodeToString()
        }

    private fun resumed(): Collection<Activity> =
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).toList()

    private fun awaitResumedNight(night: Boolean) {
        val deadline = SystemClock.uptimeMillis() + 12_000
        var seen: Boolean? = null
        do {
            instrumentation.runOnMainSync {
                seen = resumed().filterIsInstance<MainActivity>().firstOrNull()?.let {
                    (it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                }
            }
            if (seen == night) return
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("The resumed MainActivity never became night=$night (last: $seen)")
    }

    /** The selectable node around an option's label. A selected radio option exposes no click action. */
    private fun option(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var current: AccessibilityNodeInfo? = node
        while (current != null && !current.isCheckable) current = current.parent
        return checkNotNull(current) { "Nothing selectable around ${node.text}" }
    }

    private fun AccessibilityNodeInfo.hasChild(className: String): Boolean =
        (0 until childCount).any { getChild(it)?.className?.toString() == className }

    private fun clickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var current: AccessibilityNodeInfo? = node
        while (current != null && !current.isClickable) current = current.parent
        return checkNotNull(current) { "Nothing clickable around ${node.text}" }
    }

    private fun tap(label: String) {
        assertTrue("Could not tap $label", clickable(await(label)).performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun count(label: String): Int {
        fun walk(node: AccessibilityNodeInfo): Int {
            val own = if (node.isVisibleToUser && listOfNotNull(node.text, node.contentDescription).any { it.toString() == label }) 1 else 0
            return own + (0 until node.childCount).sumOf { index -> node.getChild(index)?.let(::walk) ?: 0 }
        }
        return automation.rootInActiveWindow?.let(::walk) ?: 0
    }

    private fun await(label: String): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 12_000
        val visible = mutableListOf<String>()
        fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isVisibleToUser) {
                for (text in listOfNotNull(node.text, node.contentDescription).map(CharSequence::toString)) {
                    visible += text
                    if (label == text) return node
                }
            }
            for (index in 0 until node.childCount) node.getChild(index)?.let(::find)?.let { return it }
            return null
        }
        do {
            visible.clear()
            automation.rootInActiveWindow?.let(::find)?.let { return it }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Not visible: $label. Visible labels: $visible")
    }
}
