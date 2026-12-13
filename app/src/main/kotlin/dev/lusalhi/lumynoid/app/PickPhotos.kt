package dev.lusalhi.lumynoid.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.result.contract.ActivityResultContract
import dev.lusalhi.lumynoid.core.AttachmentLimits

/**
 * Picks photos with what the system itself offers (AD-17, AD-33): the platform photo picker where the system has one (Android 13),
 * and the document picker, for images only, everywhere else. It never reaches for the photo picker that Google Play services backports,
 * which `androidx.activity`'s own contract would pick on a phone that has them; so there is no manifest entry and no service for it.
 */
internal class PickPhotos : ActivityResultContract<Int, List<Uri>>() {
    override fun createIntent(context: Context, input: Int): Intent =
        if (hasPlatformPicker()) {
            Intent(MediaStore.ACTION_PICK_IMAGES)
                .setType("image/*")
                .putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, input.coerceIn(2, MediaStore.getPickImagesMaxLimit()))
        } else {
            documentPicker()
        }

    override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> {
        if (resultCode != Activity.RESULT_OK || intent == null) return emptyList()
        val clip = intent.clipData
        if (clip != null && clip.itemCount > 0) return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        return listOfNotNull(intent.data)
    }

    companion object {
        /** Photos at most as many as a message may hold (AD-33). */
        const val MAX_PHOTOS = AttachmentLimits.MAX_FILES

        fun hasPlatformPicker(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        /** The system document picker for images, which every Android 10 phone has. */
        fun documentPicker(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("image/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
    }
}
