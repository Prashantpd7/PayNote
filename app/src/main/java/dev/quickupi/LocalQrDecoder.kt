package dev.quickupi

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader

internal class LocalQrDecoder {
    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true
            )
        )
    }

    fun decodeAll(source: LuminanceSource): List<String> {
        return decodeOrientation(source).ifEmpty { decodeOrientation(source.invert()) }
    }

    private fun decodeOrientation(source: LuminanceSource): List<String> {
        val results = try {
            QRCodeMultiReader().decodeMultiple(BinaryBitmap(HybridBinarizer(source)),
                mapOf(DecodeHintType.TRY_HARDER to true)).map { it.text }.distinct()
        } catch (_: ReaderException) { emptyList() }
        return results.ifEmpty { listOfNotNull(decode(source)) }
    }

    fun decode(source: LuminanceSource): String? {
        var rotated: LuminanceSource = RotatableLuminanceSource(source.matrix, source.width, source.height)
        repeat(4) { turn ->
            val result = try {
                reader.decodeWithState(BinaryBitmap(HybridBinarizer(rotated))).text
            } catch (_: ReaderException) {
                null
            } finally {
                reader.reset()
            }
            if (result != null) return result
            if (turn < 3 && rotated.isRotateSupported) rotated = rotated.rotateCounterClockwise()
        }
        return null
    }
}

internal class RotatableLuminanceSource(
    private val luminance: ByteArray,
    width: Int,
    height: Int
) : LuminanceSource(width, height) {
    override fun getRow(y: Int, row: ByteArray?): ByteArray {
        require(y in 0 until height)
        val result = if (row == null || row.size < width) ByteArray(width) else row
        System.arraycopy(luminance, y * width, result, 0, width)
        return result
    }

    override fun getMatrix() = luminance

    override fun isRotateSupported() = true

    override fun rotateCounterClockwise(): LuminanceSource {
        val rotatedWidth = height
        val rotated = ByteArray(luminance.size)
        for (y in 0 until height) for (x in 0 until width) {
            rotated[(width - 1 - x) * rotatedWidth + y] = luminance[y * width + x]
        }
        return RotatableLuminanceSource(rotated, rotatedWidth, width)
    }
}
