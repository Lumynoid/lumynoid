package dev.lusalhi.lumynoid.userland.checks

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import dev.lusalhi.lumynoid.userland.UserlandChecks
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ChecksActivity : Activity() {
    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var removeFixture: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_checks)
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            findViewById<View>(R.id.screen).setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }

        val engine = application as ChecksApplication
        val run = findViewById<Button>(R.id.run_checks)
        val summary = findViewById<TextView>(R.id.summary)
        val details = findViewById<TextView>(R.id.details)
        val device = findViewById<TextView>(R.id.device)
        val environment = environmentDescription()
        device.text = environment
        Log.i(TAG, environment)
        // Hashing the installed APK takes a moment; the digest identifies exactly which build produced the results.
        ui.launch {
            val digest = withContext(Dispatchers.IO) { apkDigest() }
            device.text = getString(R.string.device_apk, environment, digest)
            Log.i(TAG, "APK sha256 $digest")
        }
        val runAll = findViewById<Button>(R.id.run_all)
        val copy = findViewById<Button>(R.id.copy_report)
        run.setOnClickListener { engine.runChecks(GLIBC_CASES) }
        runAll.setOnClickListener { engine.runChecks(CASES) }
        copy.setOnClickListener {
            val text = "${device.text}\n\n${summary.text}\n\n${details.text}"
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Lumynoid Test", text))
            Toast.makeText(this, R.string.report_copied, Toast.LENGTH_SHORT).show()
        }
        removeFixture = findViewById(R.id.remove_fixture)
        removeFixture.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_DELETE, Uri.fromParts("package", OLD_FIXTURE, null)))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, R.string.no_uninstaller, Toast.LENGTH_LONG).show()
            }
        }
        ui.launch {
            engine.report.collect { report ->
                run.isEnabled = !report.running
                runAll.isEnabled = !report.running
                copy.visibility = if (report.results.isEmpty()) View.GONE else View.VISIBLE
                run.keepScreenOn = report.running
                val passed = report.results.count { it.failure == null }
                summary.text = when {
                    report.running -> getString(R.string.running, report.results.size, report.total)
                    report.results.isEmpty() -> getString(R.string.ready, GLIBC_CASES.size)
                    else -> getString(R.string.finished, passed, report.total)
                }
                details.text = report.results.joinToString("\n\n") { result ->
                    val label = getString(result.label)
                    when {
                        result.failure != null -> getString(R.string.failed, label, result.failure)
                        result.notes != null -> getString(R.string.passed_notes, label, result.notes)
                        else -> getString(R.string.passed, label)
                    }
                }
                details.visibility = if (report.results.isEmpty()) View.GONE else View.VISIBLE
            }
        }
    }

    private fun environmentDescription(): String {
        val pageKiB = Os.sysconf(OsConstants._SC_PAGESIZE) / 1024
        return getString(
            R.string.device, Build.MODEL, Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
        ) + "\n" + getString(
            R.string.device_system, Build.VERSION.RELEASE, Build.VERSION.SECURITY_PATCH, System.getProperty("os.version").orEmpty(),
            pageKiB, Build.DISPLAY,
        )
    }

    private fun apkDigest(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        File(applicationInfo.sourceDir).inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    override fun onResume() {
        super.onResume()
        val installed = try {
            packageManager.getApplicationInfo(OLD_FIXTURE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
        removeFixture.isEnabled = installed
        removeFixture.setText(if (installed) R.string.remove_fixture else R.string.no_fixture)
    }

    override fun onDestroy() {
        ui.cancel()
        super.onDestroy()
    }
}

class ChecksApplication : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = MutableStateFlow(CheckReport())
    internal val report = state.asStateFlow()

    // Logcat cuts entries at about 4 KB.
    private fun logChunks(text: String) = text.chunked(3500).forEach { Log.i(TAG, it) }

    internal fun runChecks(cases: List<Pair<Int, suspend (UserlandChecks) -> Any?>>) {
        if (state.value.running) return
        state.value = CheckReport(running = true, total = cases.size)
        scope.launch {
            try {
                val checks = UserlandChecks(this@ChecksApplication, assets)
                for ((label, check) in cases) {
                    var notes: String? = null
                    val failure = try {
                        notes = check(checks) as? String
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e
                    } catch (e: AssertionError) {
                        e
                    }
                    val result = CheckResult(label, failure?.diagnostic(), notes)
                    // Logcat keeps the full text readable over adb, including multi-line failures.
                    logChunks("${getString(label)}: ${result.failure?.let { "FAILED $it" } ?: "passed ${result.notes.orEmpty()}"}")
                    state.update { it.copy(results = it.results + result) }
                }
            } finally {
                state.update { it.copy(running = false) }
            }
        }
    }
}

internal data class CheckReport(val running: Boolean = false, val results: List<CheckResult> = emptyList(), val total: Int = 0)
internal data class CheckResult(val label: Int, val failure: String?, val notes: String? = null)

private fun Throwable.diagnostic(): String = listOfNotNull(
    toString(), stackTrace.firstOrNull { it.className.startsWith("dev.lusalhi.lumynoid.") }?.toString(),
).joinToString("\n")

private const val TAG = "LumynoidChecks"
private const val OLD_FIXTURE = "dev.lusalhi.lumynoid.userland.test"
// A check may return findings (String) that the report shows beside its result.
private val CASES: List<Pair<Int, suspend (UserlandChecks) -> Any?>> = listOf(
    R.string.check_install to UserlandChecks::approvalDenialThenInstallAndWorkspaceListing,
    R.string.check_corruption to UserlandChecks::alteredArchiveAndCancelledTransferLeaveNoInstallAndCanRetry,
    R.string.check_exit to UserlandChecks::normalExitFailureAndDeadlineReapDescendantsBeforeNextTask,
    R.string.check_cancel to UserlandChecks::cancellationAndApprovalReleaseAnActiveTreeBeforeNextTask,
    R.string.check_cleanup to UserlandChecks::releaseStopsOtherProcessesWhenOneCleanupFails,
    R.string.check_workspace to UserlandChecks::codingFilesStayInTheActiveWorkspace,
    R.string.check_replace to UserlandChecks::codingReplaceRequiresCurrentApproval,
    R.string.check_skill_copy to UserlandChecks::skillWorkingCopyIsReadableAtSkillsAndWritesNeverReachTheApprovedFolder,
    R.string.check_glibc_exec to UserlandChecks::glibcRootfsAfterApprovalRunsADynamicExecutable,
    R.string.check_glibc_denied to UserlandChecks::glibcDeniedPackageInstallOpensNoConnectionAndChangesNothing,
    R.string.check_glibc_install to UserlandChecks::glibcApprovedPackageInstallsAndDynamicExecutableRuns,
    R.string.check_glibc_tampered to UserlandChecks::glibcTamperedPackageFailsCleanAndRetrySucceeds,
    R.string.check_glibc_stop to UserlandChecks::glibcStopAndTimeoutReapDescendantsAndLeaveNoPartialInstall,
    R.string.check_shared_packages to UserlandChecks::sharedPackageInstalledInOneProjectRunsInAnotherUntilRemoved,
    R.string.check_language_packages to UserlandChecks::languagePackagesStayInTheirWorkspaceOrAreSharedUntilRemoved,
    R.string.check_node_one_worker to UserlandChecks::nodeRunsWithOneLibuvWorker,
    R.string.check_npm_install_time to UserlandChecks::npmInstallTimeWithOneLibuvWorker,
)

// The spike 9.1 checks only: one tap on a phone, without the Epic 2 runtime and file-tool checks.
private val GLIBC_LABELS = setOf(
    R.string.check_glibc_exec, R.string.check_glibc_denied, R.string.check_glibc_install,
    R.string.check_glibc_tampered, R.string.check_glibc_stop, R.string.check_shared_packages,
)
private val GLIBC_CASES = CASES.filter { (label, _) -> label in GLIBC_LABELS }
