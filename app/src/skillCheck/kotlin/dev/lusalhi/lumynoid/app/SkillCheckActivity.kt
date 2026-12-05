package dev.lusalhi.lumynoid.app

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class SkillCheckActivity : ComponentActivity() {
    private val model: SkillCheckViewModel by viewModels()
    private val exportFixture = registerForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val exported = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(SkillRuntimeFixture.archive()) } != null
                } catch (_: java.io.IOException) {
                    false
                }
            }
            Toast.makeText(this@SkillCheckActivity,
                if (exported) R.string.skill_check_exported else R.string.skill_check_export_failed, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val report by model.report.collectAsStateWithLifecycle()
            val view = LocalView.current
            DisposableEffect(view, report.running) {
                view.keepScreenOn = report.running
                onDispose { view.keepScreenOn = false }
            }
            LumynoidTheme {
                Surface(Modifier.fillMaxSize()) {
                    SkillCheckScreen(
                        report,
                        run = { model.runTests(intent.getStringExtra("skillArchiveUrl")) },
                        copy = { copyReport(report) },
                        export = { exportFixture.launch("lumynoid-skill-fixture.tar.gz") },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    private fun copyReport(report: SkillCheckReport) {
        val heading = getString(R.string.skill_check_report_heading, Build.MODEL, Build.VERSION.RELEASE,
            Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
        val text = buildString {
            appendLine(heading)
            appendLine(getString(R.string.skill_check_total, report.passed, SKILL_CHECKS.size))
            for ((index, result) in report.results.withIndex()) {
                appendLine("${getString(result.status)} · ${getString(SKILL_CHECKS[index].title)}")
                appendLine(result.detail)
            }
        }.trimEnd()
        val label = getString(R.string.skill_check_name)
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.skill_check_copied, Toast.LENGTH_SHORT).show()
    }
}

private data class CheckCase(
    @param:StringRes val title: Int,
    val requiresArchiveUrl: Boolean = false,
    val run: suspend (Context, ByteArray, String?) -> String,
)

private val SKILL_CHECKS = listOf(
    CheckCase(R.string.skill_check_approval, requiresArchiveUrl = true, run = ::checkSkillApproval),
    CheckCase(R.string.skill_check_isolation) { context, fixture, _ -> checkSkillIsolation(context, fixture) },
    CheckCase(R.string.skill_check_network) { context, fixture, _ -> checkSkillEgress(context, fixture) },
)

internal data class SkillCheckResult(val passed: Boolean?, val detail: String) {
    val status: Int get() = when (passed) {
        true -> R.string.skill_check_pass
        false -> R.string.skill_check_fail
        null -> R.string.skill_check_incomplete
    }
}

internal data class SkillCheckReport(val running: Boolean = false, val results: List<SkillCheckResult> = emptyList()) {
    val passed: Int get() = results.count { it.passed == true }
    val complete: Boolean get() = !running && results.size == SKILL_CHECKS.size
}

class SkillCheckViewModel(application: Application) : AndroidViewModel(application) {
    private val state = MutableStateFlow(SkillCheckReport())
    internal val report = state.asStateFlow()

    internal fun runTests(archiveUrl: String?) {
        if (state.value.running) return
        state.value = SkillCheckReport(running = true)
        viewModelScope.launch {
            val app = getApplication<Application>()
            try {
                val fixture = withContext(Dispatchers.IO) { SkillRuntimeFixture.archive() }
                for (check in SKILL_CHECKS) {
                    val result = withContext(Dispatchers.IO) { verifyCheck(app, fixture, check, archiveUrl) }
                    state.value = state.value.copy(results = state.value.results + result)
                }
            } finally {
                state.value = state.value.copy(running = false)
            }
        }
    }

    private suspend fun verifyCheck(app: Application, fixture: ByteArray, check: CheckCase, archiveUrl: String?): SkillCheckResult = try {
        val detail = withTimeoutOrNull(150_000) { check.run(app, fixture, archiveUrl) }
        when {
            detail == null -> SkillCheckResult(false, app.getString(R.string.skill_check_timeout))
            check.requiresArchiveUrl && archiveUrl == null -> SkillCheckResult(null, detail)
            else -> SkillCheckResult(true, detail)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SkillCheckResult(false, e.toString().take(700))
    } catch (e: AssertionError) {
        SkillCheckResult(false, e.toString().take(700))
    }
}

@Composable
private fun SkillCheckScreen(report: SkillCheckReport, run: () -> Unit, copy: () -> Unit, export: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.skill_check_story), style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.skill_check_name), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.skill_check_intro), style = MaterialTheme.typography.bodyMedium)
        Button(onClick = run, enabled = !report.running, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (report.complete) R.string.skill_check_run_again else R.string.skill_check_run))
        }
        TextButton(onClick = export, enabled = !report.running) { Text(stringResource(R.string.skill_check_export)) }
        if (report.running) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        if (report.complete) {
            Text(stringResource(R.string.skill_check_total, report.passed, SKILL_CHECKS.size),
                style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = copy) { Text(stringResource(R.string.skill_check_copy)) }
        }
        LazyColumn(modifier = Modifier.weight(1f)) {
            items(SKILL_CHECKS.size) { index ->
                val result = report.results.getOrNull(index)
                val status = result?.status ?: if (report.running && index == report.results.size) {
                    R.string.skill_check_running
                } else R.string.skill_check_waiting
                HorizontalDivider()
                Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(stringResource(SKILL_CHECKS[index].title), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(status), style = MaterialTheme.typography.labelLarge, color = when (result?.passed) {
                        true -> MaterialTheme.colorScheme.primary
                        false -> MaterialTheme.colorScheme.error
                        null -> MaterialTheme.colorScheme.onSurfaceVariant
                    })
                    if (result != null) Text(result.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
