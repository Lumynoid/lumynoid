package dev.lusalhi.lumynoid.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import dev.lusalhi.lumynoid.core.MediaTypes
import dev.lusalhi.lumynoid.userland.ExportCopy
import dev.lusalhi.lumynoid.userland.ExportRejection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/** The most a Share copies: it needs that much free cache. A limit chosen here, not by Android (AD-33). */
internal const val SHARE_LIMIT_BYTES = 100L * 1024 * 1024

/** The folder under `cache/` that the one FileProvider path of the app serves. */
internal const val EXPORT_FOLDER = "export"

/** What a file's card and previews offer besides opening it: Share and Save, only ever by the user's tap (AD-33). */
internal class ArtifactExport(val share: (ArtifactIdentity) -> Unit, val save: (ArtifactIdentity) -> Unit)

/** Null where there is nothing to export from, such as a preview of a test fixture; the buttons then do not show. */
internal val LocalArtifactExport = compositionLocalOf<ArtifactExport?> { null }

/** Streams one workspace file out. `WorkspacePreview.copyTo` is the production source; the checks live there. */
internal fun interface ExportSource {
    fun copyTo(path: String, limit: Long, out: OutputStream): ExportCopy
}

/** What went wrong with a Share or a Save, in the words the user gets. */
internal enum class ExportProblem(@StringRes val message: Int) {
    UNAVAILABLE(R.string.export_unavailable),
    TOO_BIG(R.string.export_too_big),
    FAILED(R.string.export_share_failed),
}

/** The problem a copy that did not complete shows; null for a complete one. */
internal fun exportProblemOf(copy: ExportCopy): ExportProblem? = when (copy) {
    is ExportCopy.Copied -> null
    is ExportCopy.Refused -> if (copy.reason == ExportRejection.TOO_BIG) ExportProblem.TOO_BIG else ExportProblem.UNAVAILABLE
    ExportCopy.Interrupted -> ExportProblem.UNAVAILABLE
}

/** How a Share ended: a copy for another app to read, or the problem to show. */
internal sealed interface ShareCopy {
    class Shared(val file: File) : ShareCopy
    class Problem(val problem: ExportProblem) : ShareCopy
}

/**
 * Copies one workspace file to `export/<id>/<file name>` for another app to read, and returns the copy. One folder per share, so a
 * second share never deletes a file another app is still reading. A refusal or a failure leaves no folder behind; a failure of the
 * destination (an [IOException] such as a full disk) is [ExportProblem.FAILED].
 */
internal fun copyForShare(source: ExportSource, path: String, exportRoot: File, id: String): ShareCopy {
    val folder = File(exportRoot, id)
    var done = false
    try {
        if (!folder.mkdirs()) throw IOException("The share folder could not be made")
        val copy = File(folder, path.substringAfterLast('/'))
        val result = copy.outputStream().use { source.copyTo(path, SHARE_LIMIT_BYTES, it) }
        exportProblemOf(result)?.let { return ShareCopy.Problem(it) }
        done = true
        return ShareCopy.Shared(copy)
    } catch (_: Exception) {
        return ShareCopy.Problem(ExportProblem.FAILED)
    } finally {
        if (!done) folder.deleteRecursively()
    }
}

/** How a Save ended. */
internal enum class SaveOutcome { SAVED, UNAVAILABLE, INCOMPLETE, FAILED }

/**
 * Writes one workspace file to the document the user chose. The file is checked before the document is opened, because opening it
 * empties it. A provider is another app's code, so any exception of it is a failed save, never a crash. [discard] removes the
 * document when nothing useful was written.
 */
internal fun saveToDocument(
    source: ExportSource,
    path: String,
    isAvailable: () -> Boolean,
    open: () -> OutputStream?,
    discard: () -> Unit,
): SaveOutcome {
    if (!isAvailable()) {
        discard()
        return SaveOutcome.UNAVAILABLE
    }
    val out = try {
        open()
    } catch (_: Exception) {
        null
    }
    if (out == null) {
        discard()
        return SaveOutcome.FAILED
    }
    // Held outside the `use`, so a close that fails after a refusal keeps the copy's own result.
    var copy: ExportCopy = ExportCopy.Interrupted
    val closed = try {
        out.buffered().use { copy = source.copyTo(path, Long.MAX_VALUE, it) }
        true
    } catch (_: Exception) {
        false
    }
    val outcome = when (copy) {
        is ExportCopy.Copied -> if (closed) SaveOutcome.SAVED else SaveOutcome.INCOMPLETE
        is ExportCopy.Refused -> SaveOutcome.UNAVAILABLE
        ExportCopy.Interrupted -> SaveOutcome.INCOMPLETE
    }
    if (outcome != SaveOutcome.SAVED) discard()
    return outcome
}

/** Opens [uri] emptied. Plain `w` may keep the end of a longer file, so it is only the fallback for a document that [isNew]. */
private fun openEmptied(resolver: ContentResolver, uri: Uri, isNew: Boolean): OutputStream? = try {
    resolver.openOutputStream(uri, "wt")
} catch (e: Exception) {
    if (!isNew) throw e
    resolver.openOutputStream(uri, "w")
}

/** True only when the provider says the document is empty: the user may also choose a file that was already there, which is never deleted. */
private fun isNewDocument(resolver: ContentResolver, uri: Uri): Boolean = try {
    resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
        ?.use { it.moveToFirst() && !it.isNull(0) && it.getLong(0) == 0L } == true
} catch (_: Exception) {
    false
}

/** The share sheet for one copy, with the type of its file name. */
internal fun shareIntent(context: Context, copy: File): Intent {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", copy)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = MediaTypes.forName(copy.name)
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(copy.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return Intent.createChooser(send, null).apply { addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
}

/** The system "save to" screen for one name and type: the chosen document is empty until the app writes the file. */
internal class CreateDocumentOfType : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.second)
            .putExtra(Intent.EXTRA_TITLE, input.first)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data.takeIf { resultCode == Activity.RESULT_OK }
}

internal suspend fun toast(context: Context, @StringRes message: Int, vararg args: Any) = withContext(Dispatchers.Main) {
    Toast.makeText(context, context.getString(message, *args), Toast.LENGTH_LONG).show()
}

private fun ExportProblem.args(): Array<Any> = if (this == ExportProblem.TOO_BIG) arrayOf((SHARE_LIMIT_BYTES / (1024 * 1024)).toInt()) else emptyArray()

/** Finds the file again from its stored event, exactly as the preview does; null when the event or the workspace is gone. */
private suspend fun published(graph: AppGraph, artifact: ArtifactIdentity, index: Int?): PublishedArtifact? {
    if (index == null) return null
    return graph.previewArtifact(artifact.conversationId, artifact.resultEventId, index)?.takeIf { it.artifact == artifact }
}

private suspend fun share(context: Context, graph: AppGraph, artifact: ArtifactIdentity, index: Int?) {
    val file = published(graph, artifact, index)
    if (file == null) return toast(context, R.string.export_unavailable)
    shareCopy(context, graph, artifact.path) { path, limit, out -> file.workspace.copyTo(path, limit, out) }
}

/** Copies what [source] gives for [path] and opens the share sheet for the copy; tells the user when that is not possible. */
internal suspend fun shareCopy(context: Context, graph: AppGraph, path: String, source: ExportSource) {
    val shared = withContext(graph.io) {
        copyForShare(source, path, File(context.cacheDir, EXPORT_FOLDER), UUID.randomUUID().toString())
    }
    val copy = when (shared) {
        is ShareCopy.Shared -> shared.file
        is ShareCopy.Problem -> return toast(context, shared.problem.message, *shared.problem.args())
    }
    try {
        context.startActivity(shareIntent(context, copy))
    } catch (_: ActivityNotFoundException) {
        withContext(NonCancellable + graph.io) { copy.parentFile?.deleteRecursively() }
        toast(context, R.string.export_share_failed)
    }
}

/** What a Save needs again after the activity was recreated: which file, and its place in the stored result. */
private class PendingSave(val artifact: ArtifactIdentity, val index: Int) {
    fun toSaved() = arrayListOf(artifact.conversationId, artifact.resultEventId, artifact.path, artifact.mediaType, index.toString())

    companion object {
        fun from(saved: List<String>): PendingSave? {
            if (saved.size != 5) return null
            val index = saved[4].toIntOrNull() ?: return null
            return PendingSave(ArtifactIdentity(saved[0], saved[1], saved[2], saved[3]), index)
        }
    }
}

private suspend fun save(context: Context, graph: AppGraph, pending: PendingSave, uri: Uri) {
    val file = published(graph, pending.artifact, pending.index)
    saveCopy(context, graph, pending.artifact.path, uri, isAvailable = { file?.workspace?.size(pending.artifact.path) != null }) { path, limit, out ->
        file?.workspace?.copyTo(path, limit, out) ?: ExportCopy.Refused(ExportRejection.UNAVAILABLE)
    }
}

/** Writes what [source] gives for [path] to the document [uri] the user chose, and tells the user how it ended. */
internal suspend fun saveCopy(context: Context, graph: AppGraph, path: String, uri: Uri, isAvailable: () -> Boolean, source: ExportSource) {
    val resolver = context.contentResolver
    val outcome = withContext(graph.io) {
        val isNew = isNewDocument(resolver, uri)
        saveToDocument(
            source = source,
            path = path,
            isAvailable = isAvailable,
            open = { openEmptied(resolver, uri, isNew) },
            discard = { if (isNew) runCatching { DocumentsContract.deleteDocument(resolver, uri) } },
        )
    }
    when (outcome) {
        SaveOutcome.SAVED -> toast(context, R.string.export_saved)
        SaveOutcome.UNAVAILABLE -> toast(context, R.string.export_unavailable)
        SaveOutcome.INCOMPLETE -> toast(context, R.string.export_save_incomplete)
        SaveOutcome.FAILED -> toast(context, R.string.export_save_failed)
    }
}

/**
 * The Share and Save of one screen. [indexOf] gives a file's place in its stored result (null when the event is not there any
 * more). The file is found through that event, as the preview does, never through a path the screen holds. A Save's target
 * survives the activity being recreated, and its copy runs in the app's own scope.
 */
@Composable
internal fun rememberArtifactExport(indexOf: (ArtifactIdentity) -> Int?): ArtifactExport {
    val context = LocalContext.current
    val graph = remember(context) { (context.applicationContext as LumynoidApp).graph }
    val scope = rememberCoroutineScope()
    val currentIndexOf by rememberUpdatedState(indexOf)
    // Only the picker's target is saved: it is empty exactly when no picker is open. A lookup dies with the screen, so it is not.
    var pending by rememberSaveable { mutableStateOf(ArrayList<String>()) }
    var lookingUp by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(CreateDocumentOfType()) { uri ->
        val target = PendingSave.from(pending)
        pending = ArrayList()
        if (uri != null && target != null) {
            graph.exportScope.launch { save(context.applicationContext, graph, target, uri) }
        }
    }
    return remember(graph, scope, picker) {
        ArtifactExport(
            share = { artifact ->
                val index = currentIndexOf(artifact)
                scope.launch { share(context, graph, artifact, index) }
            },
            save = { artifact ->
                // A second tap while a file is looked up or the picker is open would share its one target.
                if (!lookingUp && pending.isEmpty()) {
                    lookingUp = true
                    val index = currentIndexOf(artifact)
                    scope.launch {
                        try {
                            // Nothing is asked of the user for a file that is already gone, so no empty document is left behind.
                            val size = published(graph, artifact, index)?.let { withContext(graph.io) { it.workspace.size(artifact.path) } }
                            if (size == null || index == null) {
                                toast(context, R.string.export_unavailable)
                            } else {
                                pending = PendingSave(artifact, index).toSaved()
                                try {
                                    picker.launch(artifact.path.substringAfterLast('/') to MediaTypes.forName(artifact.path))
                                } catch (_: ActivityNotFoundException) {
                                    pending = ArrayList()
                                    toast(context, R.string.export_save_failed)
                                }
                            }
                        } finally {
                            lookingUp = false
                        }
                    }
                }
            },
        )
    }
}

/** Deletes what earlier runs left in `cache/export/`: a share folder or a crash report copy, but never what this run made. */
internal fun sweepExports(exportDir: File, runStartedAtMillis: Long) {
    exportDir.listFiles()?.forEach { if (it.lastModified() < runStartedAtMillis) it.deleteRecursively() }
}
