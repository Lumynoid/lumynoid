package dev.lusalhi.lumynoid.app.skill

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** SAF URIs are opened by the app, never recorded or granted to the worker. */
internal suspend fun <T> ContentResolver.withSkillDocument(
    uri: Uri,
    maxBytes: Int,
    resolveName: Boolean = false,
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
    val name = if (resolveName) query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    } else null
    decode(data, name)
}
