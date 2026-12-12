package dev.quickupi

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.content.ContentResolver
import android.content.Context
import android.graphics.Matrix
import java.io.IOException
import java.util.concurrent.Executors
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.exifinterface.media.ExifInterface
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource

class QrCamera(private val owner: LifecycleOwner, private val view: PreviewView,
               private val hint: (String) -> Unit, private val detected: (Payee) -> Unit) {
    private val main = ContextCompat.getMainExecutor(view.context)
    private val decoder = Executors.newSingleThreadExecutor()
    private val qrDecoder = LocalQrDecoder()
    private var provider: ProcessCameraProvider? = null
    @Volatile
    private var generation = 0
    private var lastAnalysisAt = 0L

    fun start() {
        stop()
        val session = generation
        hint("Scan a UPI QR code")
        val future = ProcessCameraProvider.getInstance(view.context)
        future.addListener({
            if (session == generation) {
                try {
                    val camera = future.get()
                    provider = camera
                    val preview = Preview.Builder().build()
                    preview.setSurfaceProvider(view.surfaceProvider)
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                    analysis.setAnalyzer(decoder) { analyze(it, session) }
                    camera.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                } catch (e: Exception) {
                    hint("Back camera unavailable. Tap Reset / Rescan to retry.")
                }
            }
        }, main)
    }

    private fun analyze(frame: ImageProxy, session: Int) {
        try {
            if (session != generation) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastAnalysisAt < ANALYSIS_INTERVAL_MS) return
            lastAnalysisAt = now
            val text = qrDecoder.decode(cameraSource(frame))
            if (text != null) main.execute { if (session == generation) accept(text) }
        } finally {
            frame.close()
        }
    }

    fun scanFile(uri: Uri) {
        stop()
        val session = generation
        hint("Reading QR image…")
        decoder.execute {
            var couldRead = true
            val text = try {
                qrDecoder.decode(imageSource(view.context, uri))
            } catch (e: IOException) {
                couldRead = false
                null
            } catch (e: SecurityException) {
                couldRead = false
                null
            } catch (e: IllegalArgumentException) {
                couldRead = false
                null
            }
            main.execute {
                if (session == generation) {
                    if (!couldRead) hint("Could not open this image. Pick another or rescan.")
                    else if (text == null) hint("No QR found. Pick another image or rescan.")
                    else accept(text)
                }
            }
        }
    }

    private fun cameraSource(frame: ImageProxy): PlanarYUVLuminanceSource {
        val width = frame.width
        val height = frame.height
        val plane = frame.planes.first()
        val buffer = plane.buffer.duplicate()
        val start = buffer.position()
        val pixels = ByteArray(width * height)
        if (plane.pixelStride == 1) {
            for (row in 0 until height) {
                buffer.position(start + row * plane.rowStride)
                buffer.get(pixels, row * width, width)
            }
        } else {
            for (row in 0 until height) for (column in 0 until width) {
                pixels[row * width + column] =
                    buffer.get(start + row * plane.rowStride + column * plane.pixelStride)
            }
        }
        return PlanarYUVLuminanceSource(pixels, width, height, 0, 0, width, height, false)
    }

    private fun imageSource(context: Context, uri: Uri): RGBLuminanceSource {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            ?: throw IOException("Could not open image.")
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Invalid image.")

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
        }
        val original = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException("Could not decode image.")
        val oriented = orientBitmap(resolver, uri, original)
        if (oriented !== original) original.recycle()
        return try {
            val pixels = IntArray(oriented.width * oriented.height)
            oriented.getPixels(pixels, 0, oriented.width, 0, 0, oriented.width, oriented.height)
            RGBLuminanceSource(oriented.width, oriented.height, pixels)
        } finally {
            oriented.recycle()
        }
    }

    private fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (maxOf(width, height) / sample > MAX_IMAGE_DIMENSION) sample *= 2
        return sample
    }

    private fun orientBitmap(resolver: ContentResolver, uri: Uri, bitmap: Bitmap): Bitmap {
        val orientation = resolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
        val rotation = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> return bitmap
        }
        val matrix = Matrix().apply { postRotate(rotation) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun accept(raw: String) {
        val payee = Payee.parse(raw)
        if (payee == null) hint("QR does not contain a valid UPI ID.") else detected(payee)
    }

    fun stop() {
        generation++
        provider?.unbindAll()
    }

    fun close() {
        stop()
        decoder.shutdownNow()
    }

    private companion object {
        const val ANALYSIS_INTERVAL_MS = 250L
        const val MAX_IMAGE_DIMENSION = 1600
    }
}
