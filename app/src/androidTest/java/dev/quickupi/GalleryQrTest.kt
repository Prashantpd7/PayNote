package dev.quickupi

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.mlkit.vision.common.InputImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class GalleryQrTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val signed = "upi://pay?pa=store%40bank&pn=Shop&mc=5912&tr=ORDER%2F3&am=10.50&sign=abc%2Bdef=="

    @Test fun suppliedScreenshotMatchesDecodedPayloadAndHandoff() {
        // Optional private fixture injected by the local verification Gradle script.
        // Never commit a user's payment QR to the repository.
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        org.junit.Assume.assumeTrue(assets.list("")!!.contains("validation-qr.jpeg"))
        val expected = assets.open("validation-qr.txt").bufferedReader().use { it.readText().trim() }
        val bitmap = assets.open("validation-qr.jpeg").use { android.graphics.BitmapFactory.decodeStream(it) }!!
        checkImage(bitmap, jpeg = true) {
            val payee = it as Payee
            assertEquals(expected, payee.originalQr)
            assertEquals(expected + "&am=1.00&tn=Testing&cu=INR", payee.paymentUri(100, "Testing").toString())
        }
    }

    private fun Bitmap.drawQr(text: String, x: Int, y: Int, size: Int) {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        setPixels(IntArray(size * size) { if (matrix[it % size, it / size]) Color.BLACK else Color.WHITE },
            0, size, x, y, size, size)
    }

    private fun checkImage(bitmap: Bitmap, jpeg: Boolean = false, check: (Any) -> Unit) {
        val resolver = context.contentResolver
        val file = java.io.File.createTempFile("qr-test", ".png", context.cacheDir)
        val uri = if (android.os.Build.VERSION.SDK_INT >= 29) requireNotNull(
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, if (jpeg) "qr-test.jpg" else "qr-test.png")
                put(MediaStore.Images.Media.MIME_TYPE, if (jpeg) "image/jpeg" else "image/png")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            })) else Uri.fromFile(file)
        try {
            requireNotNull(resolver.openOutputStream(uri)).use {
                assertTrue(bitmap.compress(if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, 92, it))
            }
            bitmap.recycle()
            val events = LinkedBlockingQueue<Any>()
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            lateinit var reader: QrCamera
            try {
                scenario.onActivity { activity ->
                    reader = QrCamera(activity, activity.findViewById<PreviewView>(R.id.preview),
                        { if (!it.startsWith("Reading")) events.offer(it) }, { events.offer(it) })
                    reader.scanFile(uri)
                }
                check(requireNotNull(events.poll(12, TimeUnit.SECONDS)))
            } finally {
                scenario.onActivity { reader.close() }
                scenario.close()
            }
        } finally {
            if (uri.scheme == "content") resolver.delete(uri, null, null)
            file.delete()
        }
    }

    @Test fun smallPaymentQrInRotatedCameraFrames() {
        val width = 1280
        val height = 720
        val size = 164
        val code = QRCodeWriter().encode(signed, BarcodeFormat.QR_CODE, size, size)
        val nv21 = ByteArray(width * height * 3 / 2) { if (it < width * height) 235.toByte() else 128.toByte() }
        for (y in 0 until size) for (x in 0 until size) {
            if (code[x,y]) nv21[(280 + y) * width + 560 + x] = 16
        }
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var reader: QrCamera
        try {
            scenario.onActivity { activity ->
                reader = QrCamera(activity, activity.findViewById(R.id.preview), {}, {})
            }
            for (rotation in listOf(0, 90, 180, 270)) {
                val frame = InputImage.fromByteArray(nv21, width, height, rotation, InputImage.IMAGE_FORMAT_NV21)
                assertEquals("Rotation $rotation", listOf(signed), reader.scan(frame))
            }
        } finally {
            scenario.onActivity { reader.close() }
            scenario.close()
        }
    }

    @Test fun tinyOffCenterPaymentInTallScreenshotPreservesSignedRequest() {
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        bitmap.drawQr(signed, 710, 1620, 164)
        checkImage(bitmap) {
            assertTrue(it.toString(), it is Payee)
            assertEquals(signed, (it as Payee).paymentUri(1050, "Local").toString())
        }
    }

    @Test fun jpegAndPrintedNameWithSpaces() {
        val bitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.LTGRAY)
        bitmap.drawQr("upi://pay?pa=shop@bank&pn=Test Shop&merchantId=X1&", 560, 280, 160)
        checkImage(bitmap, true) {
            assertEquals("Test Shop", (it as Payee).name)
            assertEquals("X1", it.paymentUri(100, "Test").getQueryParameter("merchantId"))
        }
    }

    @Test fun twoRecipientsNeverSelectOneArbitrarily() {
        val bitmap = Bitmap.createBitmap(1000, 600, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        bitmap.drawQr("upi://pay?pa=a@bank", 40, 80, 360)
        bitmap.drawQr("upi://pay?pa=b@bank", 540, 80, 360)
        checkImage(bitmap) { assertTrue(it.toString(), it.toString().contains("Multiple")) }
    }

    @Test fun unrelatedQrIsRejected() {
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        bitmap.drawQr("https://example.org/?pa=shop@bank", 0, 0, 400)
        checkImage(bitmap) { assertTrue(it.toString(), it.toString().contains("Unsupported")) }
    }
}
