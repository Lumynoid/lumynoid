package dev.lusalhi.lumynoid.app.skill

import dev.lusalhi.lumynoid.core.CliSkillPackage
import dev.lusalhi.lumynoid.core.SkillArtifact
import java.io.IOException
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Identical immutable proposal inputs for SAF and public HTTPS. */
internal class SkillInstallProposal(
    val artifact: SkillArtifact,
    val source: String,
    val localDocumentName: String? = null,
)

internal fun skillArchiveUrl(raw: String) = publicSkillUrl(raw)?.takeIf { it.query == null }

internal fun discoveredArchiveUrl(raw: String): String? {
    val url = skillArchiveUrl(raw) ?: return null
    val path = url.encodedPath
    return if (path.endsWith(".tgz", ignoreCase = true) || path.endsWith(".tar.gz", ignoreCase = true)) url.toString()
        else null
}

private val skillSearchName = Regex("@[A-Za-z0-9][A-Za-z0-9._-]*/[A-Za-z0-9][A-Za-z0-9._-]*|[A-Za-z0-9][A-Za-z0-9 _+-]*")

internal fun isSkillSearchName(value: String) = value.length <= 128 && skillSearchName.matches(value)

internal class UnsupportedSkillArchive(cause: IllegalArgumentException) : IOException("Unsupported skill archive", cause)

internal class SkillDownloads(private val http: OkHttpClient = skillHttpClient()) {
    suspend fun proposal(raw: String): SkillInstallProposal {
        val url = skillArchiveUrl(raw) ?: throw IOException("Not a direct public HTTPS archive URL")
        val request = Request.Builder().url(url).header("Accept", "application/octet-stream, application/gzip").build()
        val archive = skillResponse({ callback -> http.newCall(request).also { it.enqueue(callback) } }) {
            if (it.code == 200) it.boundedSkillBody(CliSkillPackage.MAX_ARCHIVE_BYTES.toLong()) else null
        } ?: throw IOException("Skill archive could not be downloaded")
        return withContext(Dispatchers.Default) {
            val artifact = try {
                SkillArtifact.fromNpmArchive(archive)
            } catch (e: IllegalArgumentException) {
                throw UnsupportedSkillArchive(e)
            }
            SkillInstallProposal(artifact, url.toString())
        }
    }
}

internal fun Response.boundedSkillBody(limit: Long): ByteArray? {
    if (body.contentLength() > limit) return null
    val source = body.source()
    return if (source.request(limit + 1)) null else source.readByteArray()
}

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
