package dev.quickupi

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.ZoomSuggestionOptions
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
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
    private var activeCamera: Camera? = null
    private val scanner = lazy { BarcodeScanning.getClient(BarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .setZoomSuggestionOptions(ZoomSuggestionOptions.Builder { ratio ->
            val camera = activeCamera ?: return@Builder false
            val max = camera.cameraInfo.zoomState.value?.maxZoomRatio ?: return@Builder false
            if (max <= 1f) return@Builder false
            camera.cameraControl.setZoomRatio(ratio.coerceIn(1f, minOf(max, 3f)))
            true
        }.setMaxSupportedZoomRatio(3f).build())
        .build()) }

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
                    val resolution = ResolutionStrategy(Size(1280, 720),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    val analysis = ImageAnalysis.Builder()
                        .setResolutionSelector(ResolutionSelector.Builder()
                            .setResolutionStrategy(resolution).build())
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                    analysis.setAnalyzer(decoder) { analyze(it, session) }
                    activeCamera = camera.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                } catch (e: Exception) {
                    hint("Back camera unavailable. Tap Reset / Rescan to retry.")
                }
            }
        }, main)
    }

    // CameraX keeps only the latest frame while this worker owns the current image.
    @androidx.camera.core.ExperimentalGetImage
    private fun analyze(frame: ImageProxy, session: Int) {
        try {
            if (session != generation) return
            val codes = try {
                val image = requireNotNull(frame.image)
                scan(InputImage.fromMediaImage(image, frame.imageInfo.rotationDegrees))
            } catch (_: Exception) {
                qrDecoder.decodeAll(cameraSource(frame))
            }
            if (codes.isNotEmpty()) main.execute { if (session == generation) accept(codes) }
        } finally {
            frame.close()
        }
    }

    internal fun scan(image: InputImage): List<String> =
        Tasks.await(scanner.value.process(image)).map { it.rawValue.orEmpty() }.distinct()

    fun scanFile(uri: Uri) {
        stop()
        val session = generation
        hint("Reading QR image…")
        decoder.execute {
            if (session != generation) return@execute
            val codes = try {
                decodeFile(view.context, uri)
            } catch (_: Exception) {
                null
            }
            main.execute {
                if (session == generation) {
                    if (codes == null) hint("Could not open this image. Pick another or rescan.")
                    else if (codes.isEmpty()) hint("No QR found. Try cropping the image around the payment QR.")
                    else accept(codes)
                }
            }
        }
    }

    internal fun decodeFile(context: Context, uri: Uri): List<String> {
        val bitmap = imageBitmap(context, uri)
        try {
            val codes = try {
                scan(InputImage.fromBitmap(bitmap, 0))
            } catch (_: Exception) { emptyList() }
            if (codes.isNotEmpty()) return codes
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
            return qrDecoder.decodeAll(source).ifEmpty { qrDecoder.decodeAll(source.invert()) }
        } finally {
            bitmap.recycle()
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

    private fun imageBitmap(context: Context, uri: Uri): Bitmap {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // Bounds-only decoding returns null even for a valid image.
        val stream = resolver.openInputStream(uri) ?: throw IOException("Could not open image.")
        stream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Invalid image.")

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
        }
        val original = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException("Could not decode image.")
        val oriented = try { orientBitmap(resolver, uri, original) } catch (_: IOException) { original }
        if (oriented !== original) original.recycle()
        return oriented
    }

    private fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (maxOf(width, height) / sample > 4096 ||
            (width.toLong() / sample) * (height / sample) > 4_000_000L) sample *= 2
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

    private fun accept(codes: List<String>) {
        if (codes.size != 1) {
            hint("Multiple QR codes found. Show just one payment QR.")
            return
        }
        val payee = Payee.parse(codes.single())
        if (payee == null) hint("Unsupported QR. Use a UPI payment QR or scan in your UPI app.")
        else detected(payee)
    }

    fun stop() {
        generation++
        activeCamera = null
        provider?.unbindAll()
    }

    fun close() {
        stop()
        decoder.execute { if (scanner.isInitialized()) scanner.value.close() }
        decoder.shutdown()
    }
}
