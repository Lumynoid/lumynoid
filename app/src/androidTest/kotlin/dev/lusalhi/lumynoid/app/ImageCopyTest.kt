package dev.lusalhi.lumynoid.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

/** The copy a model gets of a picture, made by the real decoder: size, orientation, no metadata, white behind transparency (AD-33). */
class ImageCopyTest {
    private lateinit var dir: File

    @Before
    fun makeFolder() {
        dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "image-copy-test-${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun removeFolder() {
        dir.deleteRecursively()
    }

    private fun file(name: String) = File(dir, name)

    private fun jpeg(name: String, width: Int, height: Int, orientation: Int? = null, gps: Boolean = false): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLUE)
        // A red block in the top left corner tells which way the picture was turned.
        canvas.drawRect(0f, 0f, width / 4f, height / 4f, Paint().apply { color = Color.RED })
        val out = file(name)
        out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        bitmap.recycle()
        if (orientation != null || gps) {
            ExifInterface(out.absolutePath).apply {
                if (orientation != null) setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                if (gps) {
                    setAttribute(ExifInterface.TAG_MAKE, "Test Camera Co")
                    setAttribute(ExifInterface.TAG_GPS_LATITUDE, "52/1,31/1,12/1")
                    setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
                    setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "13/1,24/1,36/1")
                    setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "E")
                    setAttribute(ExifInterface.TAG_DATETIME, "2026:01:02 03:04:05")
                }
                saveAttributes()
            }
        }
        return out
    }

    @Test
    fun aLargePhotoTurnedByItsOrientationBecomesTheUprightCopyWithTheLongSideAt1568() {
        // 4000 by 3000 stored sideways with "rotate 90": shown, it is 3000 wide and 4000 high.
        val original = jpeg("big.jpg", 4_000, 3_000, orientation = ExifInterface.ORIENTATION_ROTATE_90)
        val copy = file("copy.jpg")

        val image = ImageCopy.copy(original, copy)!!

        assertEquals(1_176, image.width)
        assertEquals(1_568, image.height)
        assertEquals(copy.length(), image.size)
        val decoded = BitmapFactory.decodeFile(copy.absolutePath)
        assertEquals(1_176, decoded.width)
        assertEquals(1_568, decoded.height)
        // The red block was top left of the stored picture; turned 90 degrees clockwise it is top right.
        val topRight = decoded.getPixel(decoded.width - 20, 20)
        assertTrue("top right should be red: ${Integer.toHexString(topRight)}", Color.red(topRight) > 180 && Color.blue(topRight) < 100)
        val topLeft = decoded.getPixel(20, 20)
        assertTrue("top left should be blue: ${Integer.toHexString(topLeft)}", Color.blue(topLeft) > 150 && Color.red(topLeft) < 100)
        decoded.recycle()
    }

    @Test
    fun theCopyCarriesNoMetadataAndTheOriginalKeepsItsOwn() {
        val original = jpeg("gps.jpg", 800, 600, orientation = ExifInterface.ORIENTATION_NORMAL, gps = true)
        assertNotNull(ExifInterface(original.absolutePath).getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        val copy = file("copy.jpg")

        assertNotNull(ImageCopy.copy(original, copy))

        val exif = ExifInterface(copy.absolutePath)
        assertNull(exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        assertNull(exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE))
        assertNull(exif.getAttribute(ExifInterface.TAG_MAKE))
        assertNull(exif.getAttribute(ExifInterface.TAG_DATETIME))
        // Not even the bytes of the camera's name are in the file.
        assertFalse(String(copy.readBytes(), Charsets.ISO_8859_1).contains("Test Camera Co"))
        // The original in the workspace is untouched.
        assertEquals("Test Camera Co", ExifInterface(original.absolutePath).getAttribute(ExifInterface.TAG_MAKE))
    }

    @Test
    fun aSmallTransparentPictureKeepsItsSizeAndIsDrawnOnWhite() {
        val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.TRANSPARENT)
        val original = file("alpha.png")
        original.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val copy = file("copy.jpg")

        val image = ImageCopy.copy(original, copy)!!

        assertEquals(200, image.width)
        assertEquals(100, image.height)
        val decoded = BitmapFactory.decodeFile(copy.absolutePath)
        assertEquals("image/jpeg", BitmapFactory.Options().also { it.inJustDecodeBounds = true; BitmapFactory.decodeFile(copy.absolutePath, it) }.outMimeType)
        for ((x, y) in listOf(0 to 0, 100 to 50, 199 to 99)) {
            val pixel = decoded.getPixel(x, y)
            assertTrue("white at $x,$y: ${Integer.toHexString(pixel)}", Color.red(pixel) > 245 && Color.green(pixel) > 245 && Color.blue(pixel) > 245)
        }
        decoded.recycle()
    }

    @Test
    fun aPictureThatIsAlreadySmallIsNeverEnlarged() {
        val image = ImageCopy.copy(jpeg("small.jpg", 640, 480), file("copy.jpg"))!!
        assertEquals(640, image.width)
        assertEquals(480, image.height)
    }

    @Test
    fun aLandscapePhotoIsReducedKeepingItsShape() {
        val image = ImageCopy.copy(jpeg("wide.jpg", 3_200, 1_600), file("copy.jpg"))!!
        assertEquals(1_568, image.width)
        assertEquals(784, image.height)
    }

    @Test
    fun aBrokenFileGivesNullAndLeavesNoCopy() {
        val copy = file("copy.jpg")
        val garbage = file("broken.jpg").apply { writeBytes(ByteArray(500) { (it * 7).toByte() }) }
        assertNull(ImageCopy.copy(garbage, copy))
        assertFalse(copy.exists())

        val cut = jpeg("cut.jpg", 400, 300).let { full -> file("cut2.jpg").apply { writeBytes(full.readBytes().copyOf(60)) } }
        assertNull(ImageCopy.copy(cut, copy))
        assertFalse(copy.exists())

        assertNull(ImageCopy.copy(file("missing.jpg"), copy))
        assertFalse(copy.exists())
    }

    @Test
    fun aVectorPictureIsNoPictureToCopy() {
        assertFalse(ImageCopy.isPicture("image/svg+xml"))
        val svg = file("logo.svg").apply { writeText("""<svg xmlns="http://www.w3.org/2000/svg" width="10" height="10"/>""") }
        assertNull(ImageCopy.copy(svg, file("copy.jpg")))
    }

    @Test
    fun aPictureOfMoreThanAHundredMillionPixelsIsRefusedBeforeItsPixelsAreAllocated() {
        // A valid 1-bit grey PNG of 10100 by 10000 (101 million pixels) whose rows are all zero: about 12 KB deflated, and a decoder
        // that was not stopped by the pixel guard would decode it, so this test fails without the guard.
        fun chunk(out: DataOutputStream, type: String, data: ByteArray) {
            out.writeInt(data.size)
            val body = type.toByteArray(Charsets.US_ASCII) + data
            out.write(body)
            out.writeInt(CRC32().apply { update(body) }.value.toInt())
        }
        val width = 10_100
        val height = 10_000
        val row = ByteArray(1 + (width + 7) / 8)
        val deflated = ByteArrayOutputStream()
        DeflaterOutputStream(deflated).use { out -> repeat(height) { out.write(row) } }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))
            val header = ByteArrayOutputStream()
            DataOutputStream(header).apply { writeInt(width); writeInt(height); write(byteArrayOf(1, 0, 0, 0, 0)) }
            chunk(out, "IHDR", header.toByteArray())
            chunk(out, "IDAT", deflated.toByteArray())
            chunk(out, "IEND", ByteArray(0))
        }
        val huge = file("huge.png").apply { writeBytes(bytes.toByteArray()) }
        assertTrue("the file is small", huge.length() < 100_000)
        val bounds = BitmapFactory.Options().also { it.inJustDecodeBounds = true; BitmapFactory.decodeFile(huge.absolutePath, it) }
        assertEquals(width, bounds.outWidth)
        assertEquals(height, bounds.outHeight)
        val copy = file("copy.jpg")

        assertNull(ImageCopy.copy(huge, copy))
        assertFalse(copy.exists())
    }
}
