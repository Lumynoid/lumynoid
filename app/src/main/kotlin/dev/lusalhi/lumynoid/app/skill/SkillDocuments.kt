package dev.lusalhi.lumynoid.app.skill

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import dev.lusalhi.lumynoid.app.R
import dev.lusalhi.lumynoid.core.SkillArchiveRejected
import dev.lusalhi.lumynoid.core.SkillArchiveRejection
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
            if (read > maxBytes - output.size()) throw SkillArchiveRejected(SkillArchiveRejection.ARCHIVE_TOO_LARGE)
            if (read == 0) throw IOException("The skill document stopped returning data")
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

/** The sentence a rejected archive shows; every reason has its own (AD-21). */
internal fun skillRejectionMessage(reason: SkillArchiveRejection): Int = when (reason) {
    SkillArchiveRejection.UNSUPPORTED_FORMAT -> R.string.skill_reject_unsupported_format
    SkillArchiveRejection.CORRUPT_ARCHIVE -> R.string.skill_reject_corrupt
    SkillArchiveRejection.ARCHIVE_TOO_LARGE -> R.string.skill_reject_archive_too_large
    SkillArchiveRejection.FOLDER_TOO_LARGE -> R.string.skill_reject_folder_too_large
    SkillArchiveRejection.TOO_MANY_FILES -> R.string.skill_reject_too_many_files
    SkillArchiveRejection.FILE_TOO_LARGE -> R.string.skill_reject_file_too_large
    SkillArchiveRejection.PATH_TOO_LONG -> R.string.skill_reject_path_too_long
    SkillArchiveRejection.UNSAFE_PATH -> R.string.skill_reject_unsafe_path
    SkillArchiveRejection.DUPLICATE_PATH -> R.string.skill_reject_duplicate_path
    SkillArchiveRejection.LINK_OR_SPECIAL_ENTRY -> R.string.skill_reject_link
    SkillArchiveRejection.MISSING_SKILL_MD -> R.string.skill_reject_missing_skill_md
    SkillArchiveRejection.INVALID_SKILL_MD -> R.string.skill_reject_invalid_skill_md
    SkillArchiveRejection.INVALID_PACKAGE_JSON -> R.string.skill_reject_invalid_package_json
    SkillArchiveRejection.REPOSITORY_NOT_FOUND -> R.string.skill_reject_repository_not_found
    SkillArchiveRejection.FOLDER_NOT_FOUND -> R.string.skill_reject_folder_not_found
    SkillArchiveRejection.SKILL_NOT_FOUND -> R.string.skill_reject_skill_not_found
    SkillArchiveRejection.TREE_TRUNCATED -> R.string.skill_reject_tree_truncated
    SkillArchiveRejection.RATE_LIMITED -> R.string.skill_reject_rate_limited
    SkillArchiveRejection.DOWNLOAD_FAILED -> R.string.skill_reject_download_failed
    SkillArchiveRejection.REDIRECT_REJECTED -> R.string.skill_reject_redirect
    SkillArchiveRejection.MARKETPLACE_NOT_FOUND -> R.string.skill_reject_marketplace_not_found
    SkillArchiveRejection.MARKETPLACE_INVALID -> R.string.skill_reject_marketplace_invalid
    SkillArchiveRejection.PLUGIN_NOT_FOUND -> R.string.skill_reject_plugin_not_found
}
