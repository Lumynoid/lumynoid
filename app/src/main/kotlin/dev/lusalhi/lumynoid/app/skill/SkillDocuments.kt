package dev.lusalhi.lumynoid.app.skill

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import dev.lusalhi.lumynoid.core.SkillArtifact
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

/** SAF URIs are opened by the app, never recorded or granted to the worker. */
internal suspend fun <T> ContentResolver.withSkillDocument(
    uri: Uri,
    maxBytes: Int,
    decode: (ByteArray, String?) -> T,
): T = withContext(Dispatchers.IO) {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val data = openInputStream(uri)?.use { input ->
        val buffer = ByteArray(8 * 1024)
        val output = ByteArrayOutputStream()
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0 || read > maxBytes - output.size()) throw IOException("Skill document exceeds its size limit")
            output.write(buffer, 0, read)
        }
        output.toByteArray()
    } ?: throw IOException("The skill document is unavailable")
    val name = query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
    decode(data, name)
}

/** The immutable inputs of one install proposal, read from a document the user picked. */
internal class SkillInstallProposal(
    val artifact: SkillArtifact,
    val source: String,
    val localDocumentName: String? = null,
)

/** A single cancelable response. Transport errors are never exposed to the caller. */
internal suspend fun <T : Any> skillResponse(
    dispatch: (Callback) -> Call?,
    decode: (Response) -> T?,
): T? = suspendCancellableCoroutine { result ->
    if (!result.isActive) return@suspendCancellableCoroutine
    val call = dispatch(object : Callback {
        override fun onFailure(call: Call, e: IOException) { result.resume(null) }

        override fun onResponse(call: Call, response: Response) {
            val value = try {
                response.use { if (result.isActive) decode(it) else null }
            } catch (_: IOException) {
                null
            }
            result.resume(value)
        }
    })
    if (call == null) result.resume(null) else result.invokeOnCancellation { call.cancel() }
}
