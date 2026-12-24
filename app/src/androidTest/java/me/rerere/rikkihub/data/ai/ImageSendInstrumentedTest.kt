package me.rerere.rikkihub.data.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.devin.buildDevinMessages
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ImageCompression
import me.rerere.ai.util.ImageSend
import me.rerere.ai.util.ImageSendFormat
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.shrinksCrowdedImages
import me.rerere.rikkihub.data.datastore.ImageOverLimit
import me.rerere.rikkihub.data.datastore.ImagePlan
import me.rerere.rikkihub.data.datastore.ImageSendSetting
import me.rerere.rikkihub.data.datastore.withImageSend
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import kotlin.random.Random

/** 用系统真实的解码器和编码器检查每种图片实际发出的内容。 */
@RunWith(AndroidJUnit4::class)
class ImageSendInstrumentedTest {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "image-send-test").apply { mkdirs() }
    private val original = ImageSend()
    private val balanced = ImageSend(ImageCompression())

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private class Sent(val mimeType: String, val bytes: ByteArray) {
        val bitmap: Bitmap by lazy { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
        val size get() = bitmap.width to bitmap.height
    }

    private fun part(file: File, send: ImageSend?) = UIMessagePart.Image(file.toUri().toString(), send = send)

    private fun File.sent(send: ImageSend?): Sent =
        part(this, send).encodeBase64(withPrefix = false).getOrThrow().let { Sent(it.mimeType, Base64.getDecoder().decode(it.base64)) }

    /** 左上角红色、其余蓝色，便于看出方向。 */
    private fun picture(width: Int, height: Int, background: Int = Color.BLUE): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(background)
            val corner = Bitmap.createBitmap(width / 4, height / 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            Canvas(this).drawBitmap(corner, 0f, 0f, null)
        }

    private fun Bitmap.save(name: String, format: Bitmap.CompressFormat, quality: Int = 95): File =
        File(dir, name).also { file -> file.outputStream().use { compress(format, quality, it) } }

    private fun noise(width: Int, height: Int): Bitmap {
        val random = Random(7)
        return Bitmap.createBitmap(IntArray(width * height) { random.nextInt() or (0xFF shl 24) }, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun assertRed(color: Int) = assertTrue("#%08x".format(color), Color.red(color) > 200 && Color.blue(color) < 60)
    private fun assertBlue(color: Int) = assertTrue("#%08x".format(color), Color.blue(color) > 200 && Color.red(color) < 60)

    private fun File.tagLocation(orientation: Int = ExifInterface.ORIENTATION_NORMAL) = apply {
        ExifInterface(absolutePath).run {
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "31/1,12/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "121/1,30/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "E")
            setAttribute(ExifInterface.TAG_MODEL, "SecretPhone")
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            saveAttributes()
        }
    }

    private fun Sent.exif(): ExifInterface = ExifInterface(bytes.inputStream())

    @Test
    fun originalPhotoLosesLocationButNoPixel() {
        val photo = picture(1200, 900).save("photo.jpg", Bitmap.CompressFormat.JPEG).tagLocation()
        assertEquals("SecretPhone", ExifInterface(photo.absolutePath).getAttribute(ExifInterface.TAG_MODEL))

        val sent = photo.sent(original)
        assertEquals("image/jpeg", sent.mimeType)
        assertNull(sent.exif().getAttribute(ExifInterface.TAG_MODEL))
        assertFalse(sent.exif().getLatLong(FloatArray(2)))
        assertTrue(sent.bitmap.sameAs(BitmapFactory.decodeFile(photo.absolutePath)))

        assertArrayEquals(photo.readBytes(), photo.sent(original.copy(stripMetadata = false)).bytes)
    }

    @Test
    fun sidewaysPhotoIsTurnedUprightAtFullSize() {
        val photo = picture(1200, 900).save("sideways.jpg", Bitmap.CompressFormat.JPEG).tagLocation(ExifInterface.ORIENTATION_ROTATE_90)
        listOf(original, balanced, null).forEach { send ->
            val sent = photo.sent(send)
            assertEquals("$send", 900 to 1200, sent.size)
            assertRed(sent.bitmap.getPixel(880, 20))
            assertBlue(sent.bitmap.getPixel(20, 1180))
            assertNull(sent.exif().getAttribute(ExifInterface.TAG_MODEL))
        }
    }

    @Test
    fun transparencySurvivesEveryPath() {
        val png = picture(3000, 2000, Color.TRANSPARENT).save("clear.png", Bitmap.CompressFormat.PNG)
        val webp = picture(800, 600, Color.TRANSPARENT).save("clear.webp", Bitmap.CompressFormat.WEBP_LOSSLESS)
        listOf(png.sent(original), png.sent(balanced), png.sent(null), webp.sent(original), webp.sent(balanced)).forEach { sent ->
            assertEquals("image/png", sent.mimeType)
            assertEquals(0, Color.alpha(sent.bitmap.getPixel(sent.bitmap.width - 1, sent.bitmap.height - 1)))
            assertRed(sent.bitmap.getPixel(5, 5))
        }
        assertEquals(3000 to 2000, png.sent(original).size)
        assertEquals(2560 to 1706, png.sent(balanced).size)

        val flat = png.sent(ImageSend(ImageCompression(format = ImageSendFormat.JPEG)))
        assertEquals("image/jpeg", flat.mimeType)
        val background = flat.bitmap.getPixel(flat.bitmap.width - 5, flat.bitmap.height - 5)
        assertTrue("#%08x".format(background), Color.red(background) > 240 && Color.green(background) > 240)
    }

    @Test
    fun opaqueImagesBecomeJpegOnlyWhenRecoded() {
        val screenshot = noise(3000, 2000).save("screenshot.png", Bitmap.CompressFormat.PNG)
        assertEquals("image/png", screenshot.sent(original).mimeType)
        assertTrue(screenshot.sent(original).bitmap.sameAs(BitmapFactory.decodeFile(screenshot.absolutePath)))
        assertEquals("image/jpeg", screenshot.sent(balanced).mimeType)

        val webp = picture(800, 600).save("photo.webp", Bitmap.CompressFormat.WEBP_LOSSY)
        val sent = webp.sent(original)
        assertEquals("image/jpeg", sent.mimeType)
        assertEquals(800 to 600, sent.size)
    }

    @Test
    fun heicPhotoIsConvertedAndUpright() {
        val sent = heic().sent(original)
        assertEquals("image/jpeg", sent.mimeType)
        assertEquals(512 to 512, sent.size)
        assertTrue("top right is bright", Color.green(sent.bitmap.getPixel(480, 30)) > 180)
        assertTrue("top left is dark", Color.green(sent.bitmap.getPixel(30, 30)) < 80)
    }

    /** 左上角亮、其余暗，再标记顺时针转 90 度，摆正后亮块在右上角。 */
    private fun heic(): File {
        val file = File(dir, "photo.heic")
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        codec.configure(
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 512, 512).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 2_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 1)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0)
            },
            null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
        )
        codec.start()
        val input = codec.dequeueInputBuffer(5_000_000)
        checkNotNull(codec.getInputImage(input)).planes.forEachIndexed { index, plane ->
            val size = if (index == 0) 512 else 256
            for (y in 0 until size) for (x in 0 until size) {
                val value = if (index > 0) 128 else if (x < 128 && y < 128) 230 else 40
                plane.buffer.put(y * plane.rowStride + x * plane.pixelStride, value.toByte())
            }
        }
        codec.queueInputBuffer(input, 0, 512 * 512 * 3 / 2, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_HEIF)
        muxer.setOrientationHint(90)
        val info = MediaCodec.BufferInfo()
        var written = false
        while (!written) {
            when (val index = codec.dequeueOutputBuffer(info, 5_000_000)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    muxer.addTrack(codec.outputFormat.apply { setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_IMAGE_ANDROID_HEIC) })
                    muxer.start()
                }
                MediaCodec.INFO_TRY_AGAIN_LATER -> error("HEVC encoder timed out")
                else -> {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        muxer.writeSampleData(0, checkNotNull(codec.getOutputBuffer(index)), info)
                        written = true
                    }
                    codec.releaseOutputBuffer(index, false)
                }
            }
        }
        muxer.stop()
        muxer.release()
        codec.release()
        return file
    }

    @Test
    fun compressionPlansKeepTheirPromises() {
        val photo = noise(4000, 3000).save("noise.jpg", Bitmap.CompressFormat.JPEG, 90)
        val saver = photo.sent(ImageSend(ImagePlan.SAVER.compression))
        assertTrue("${saver.bytes.size}", saver.bytes.size <= 1024 * 1024)
        assertTrue(maxOf(saver.bitmap.width, saver.bitmap.height) <= 1568)
        assertEquals(4000 to 3000, photo.sent(ImageSend(ImagePlan.SHARP.compression)).size)
        assertEquals("image/png", photo.sent(ImageSend(ImagePlan.TEXT.compression)).mimeType)
        val webp = photo.sent(ImageSend(ImageCompression(format = ImageSendFormat.WEBP)))
        assertEquals("image/webp", webp.mimeType)
        assertEquals("RIFF", webp.bytes.decodeToString(0, 4))

        val longScreenshot = picture(1080, 6000).save("long.png", Bitmap.CompressFormat.PNG)
        assertEquals(1080 to 6000, longScreenshot.sent(balanced).size)

        // 已经很小的图不会越压越大
        val small = picture(400, 300).save("small.png", Bitmap.CompressFormat.PNG)
        assertTrue(small.sent(balanced).bytes.size <= small.length())
    }

    @Test
    fun oldMessagesKeepTheOldLimitWithoutHalving() {
        val long = picture(1080, 10_100).save("old.jpg", Bitmap.CompressFormat.JPEG)
        assertEquals(1069 to 10_000, long.sent(null).size)
    }

    @Test
    fun hugePhotoAsksAndStillConverts() {
        val photo = Bitmap.createBitmap(9000, 6000, Bitmap.Config.RGB_565).save("huge.jpg", Bitmap.CompressFormat.JPEG)
        val setting = ImageSendSetting()
        assertNotNull(setting.overLimit(photo))
        assertEquals(setting.compressed, part(photo, null).withImageSend(setting).send)
        assertEquals(setting.original, part(photo, null).withImageSend(setting.copy(overLimit = ImageOverLimit.ORIGINAL)).send)
        assertEquals(original, part(photo, original).withImageSend(setting).send)
        assertEquals(2560 to 1706, photo.sent(balanced).size)
        photo.tagLocation(ExifInterface.ORIENTATION_ROTATE_90)
        val upright = photo.sent(original).size
        assertTrue("$upright", upright.second > upright.first && upright.first * upright.second > 31_000_000)

        val small = picture(800, 600).save("fine.jpg", Bitmap.CompressFormat.JPEG)
        assertNull(setting.overLimit(small))
        assertEquals(original, part(small, null).withImageSend(setting).send)
    }

    @Test
    fun devinReceivesLocalImages() {
        val photo = picture(800, 600).save("devin.jpg", Bitmap.CompressFormat.JPEG)
        val message = UIMessage.user("看图").let { it.copy(parts = it.parts + part(photo, original)) }
        val images = buildDevinMessages(listOf(message), emptyList()).prompts.single().images
        assertEquals("image/jpeg", images.single().mimeType)
        assertArrayEquals(photo.sent(original).bytes, Base64.getDecoder().decode(images.single().base64Data))
    }

    @Test
    fun manyLargeImagesAreReportedAsShrunk() {
        val photo = noise(3000, 2500).save("heavy.jpg", Bitmap.CompressFormat.JPEG, 95)
        val message = UIMessage.user("").copy(parts = List((15 * 1024 * 1024 / photo.length()).toInt() + 1) { part(photo, original) })
        assertTrue(listOf(message).shrinksCrowdedImages(ProviderSetting.Google()))
        assertFalse(listOf(message.copy(parts = message.parts.take(1))).shrinksCrowdedImages(ProviderSetting.Google()))

        val wide = picture(3200, 400).save("wide.jpg", Bitmap.CompressFormat.JPEG)
        val album = UIMessage.user("").copy(parts = List(21) { part(wide, original) })
        assertTrue(listOf(album).shrinksCrowdedImages(ProviderSetting.Claude()))
        assertFalse(listOf(album.copy(parts = album.parts.take(20))).shrinksCrowdedImages(ProviderSetting.Claude()))
    }
}
