package dev.lusalhi.lumynoid.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import dev.lusalhi.lumynoid.core.ImageLimits
import dev.lusalhi.lumynoid.core.StagedImage
import java.io.File
import java.io.IOException

/** Makes the small copy of a picture that models get (AD-33). The only code that decodes pictures. */
internal fun interface PictureCopier {
    /**
     * Writes the copy of [source] to [target] and describes it, or returns null when [source] cannot be decoded or has more than
     * [ImageLimits.MAX_PIXELS] pixels. A null leaves no file at [target]: the picture is attached as a file only, without a message.
     */
    fun copy(source: File, target: File): StagedImage?
}

/**
 * Orientation applied, the long side at most [ImageLimits.MAX_SIDE] px and never enlarged, drawn on white, and encoded again as JPEG,
 * which carries no metadata: no GPS position, no camera, no time (AD-33). The original in the workspace is not touched.
 */
internal object ImageCopy : PictureCopier {
    /** Quality of the copy; a copy over [MAX_COPY_BYTES] is encoded again, lower. */
    private val QUALITIES = intArrayOf(85, 70, 55, 40)
    private const val MAX_COPY_BYTES = 3L * 1024 * 1024

    /** Media types of pictures a copy is made of. SVG is no picture to a decoder and stays a plain file. */
    private val PICTURES = setOf(
        "image/jpeg", "image/png", "image/webp", "image/gif", "image/bmp", "image/heic", "image/heif", "image/avif",
    )

    fun isPicture(mediaType: String): Boolean = mediaType.substringBefore(';').trim().lowercase() in PICTURES

    /** The size of the copy of a [width] by [height] picture: the long side at most [ImageLimits.MAX_SIDE], never larger than the original. */
    fun targetSize(width: Int, height: Int): Pair<Int, Int> {
        val longSide = maxOf(width, height)
        if (longSide <= ImageLimits.MAX_SIDE) return width to height
        val scale = ImageLimits.MAX_SIDE.toDouble() / longSide
        return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
    }

    override fun copy(source: File, target: File): StagedImage? {
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        var canvasBitmap: Bitmap? = null
        try {
            decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
                val width = info.size.width
                val height = info.size.height
                // Refused before anything is allocated for the pixels.
                if (width <= 0 || height <= 0 || width.toLong() * height > ImageLimits.MAX_PIXELS) throw IOException("Not a picture to copy")
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (w, h) = targetSize(width, height)
                if (w != width || h != height) decoder.setTargetSize(w, h)
            }
            // The decoder is asked for the target size; a decoder that reports sizes another way still ends up within it.
            val (w, h) = targetSize(decoded.width, decoded.height)
            scaled = if (w != decoded.width || h != decoded.height) Bitmap.createScaledBitmap(decoded, w, h, true) else decoded
            canvasBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Canvas(canvasBitmap).apply {
                drawColor(Color.WHITE)
                drawBitmap(scaled, 0f, 0f, null)
            }
            for ((index, quality) in QUALITIES.withIndex()) {
                target.outputStream().use { out ->
                    if (!canvasBitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) throw IOException("Encoding failed")
                }
                if (target.length() <= MAX_COPY_BYTES || index == QUALITIES.lastIndex) break
            }
            return StagedImage(target.absolutePath, target.length(), w, h)
        } catch (_: Exception) {
            target.delete()
            return null
        } catch (_: OutOfMemoryError) {
            target.delete()
            return null
        } finally {
            if (scaled !== decoded) scaled?.recycle()
            decoded?.recycle()
            canvasBitmap?.recycle()
        }
    }
}
