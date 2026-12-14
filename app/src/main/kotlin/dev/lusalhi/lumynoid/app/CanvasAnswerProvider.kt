package dev.lusalhi.lumynoid.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import dev.lusalhi.lumynoid.core.CanvasSend
import kotlinx.coroutines.runBlocking

private const val AUTHORITY_SUFFIX = ".canvas"
private const val METHOD_SEND = "send"
private const val KEY_JSON = "json"
private const val KEY_RESULT = "result"

/**
 * `:preview`: hands the answer of [canvasId] to the main process and returns what became of it (AD-36). Blocks: call it off the main
 * thread. It may start the main process. No reply counts as [CanvasSend.FAILED]: a second try after an answer that did arrive is
 * refused there, so nothing is sent twice.
 */
internal fun sendCanvasAnswer(context: Context, canvasId: String, json: String): CanvasSend = try {
    val uri = Uri.Builder().scheme("content").authority(context.packageName + AUTHORITY_SUFFIX).build()
    val reply = context.contentResolver.call(uri, METHOD_SEND, canvasId, Bundle().apply { putString(KEY_JSON, json) })
    CanvasSend.entries.firstOrNull { it.name == reply?.getString(KEY_RESULT) } ?: CanvasSend.FAILED
} catch (_: RuntimeException) {
    CanvasSend.FAILED
}

/** Main process only, not exported. Takes one thing: the answer of a canvas, checked again against its stored event (AD-36). */
class CanvasAnswerProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    // On a binder thread, so waiting for the store blocks no screen.
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val json = extras?.getString(KEY_JSON)
        if (method != METHOD_SEND || arg == null || json == null) return null
        val app = context?.applicationContext as? LumynoidApp ?: return null
        val result = runBlocking { app.graph.canvasAnswers.send(arg, json) }
        return Bundle().apply { putString(KEY_RESULT, result.name) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
