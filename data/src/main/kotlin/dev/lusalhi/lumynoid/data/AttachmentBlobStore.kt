package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.AttachmentBlobPort
import dev.lusalhi.lumynoid.core.AttachmentImage
import dev.lusalhi.lumynoid.core.ImageLimits
import dev.lusalhi.lumynoid.core.StagedImage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * The copies of attached pictures that models get (AD-33), kept as binary blobs in the folder of their conversation. They are written
 * as durably as an event blob and deleted with the conversation (AD-19).
 */
internal class AttachmentBlobStore(
    private val blobs: EventBlobStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AttachmentBlobPort {

    override suspend fun put(conversationId: String, image: StagedImage): AttachmentImage = withContext(io) {
        val file = File(image.location)
        if (!file.isFile || file.length() > ImageLimits.MAX_BYTES || file.length() != image.size) throw IOException("The picture copy cannot be stored")
        val bytes = file.readBytes()
        // A copy that was cut off after it was described would otherwise get a fresh hash and read back as healthy.
        if (bytes.size.toLong() != image.size) throw IOException("The picture copy cannot be stored")
        val ref = blobs.write(conversationId, bytes)
        AttachmentImage(ref.id, ref.sha256, ref.size.toLong(), image.width, image.height)
    }

    override suspend fun read(conversationId: String, image: AttachmentImage): ByteArray? = withContext(io) {
        if (image.size !in 1..Int.MAX_VALUE) return@withContext null
        blobs.readBytesOrNull(conversationId, EventBlobRef(image.blobId, image.size.toInt(), image.sha256))
    }

    override suspend fun discard(conversationId: String, image: AttachmentImage) {
        withContext(io) {
            if (image.size in 0..Int.MAX_VALUE) blobs.discard(conversationId, EventBlobRef(image.blobId, image.size.toInt(), image.sha256))
        }
    }
}
