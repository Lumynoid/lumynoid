package dev.lusalhi.lumynoid.app.skill

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import dev.lusalhi.lumynoid.core.SkillArtifact
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** SAF URIs are opened by the app and never recorded. */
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
