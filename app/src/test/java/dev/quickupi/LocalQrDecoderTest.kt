package dev.quickupi

import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.google.zxing.RGBLuminanceSource
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalQrDecoderTest {
    @Test
    fun decodesWhiteOnBlackQrWithoutChangingThePayload() {
        val expected = "upi://pay?pa=example-6.wallet%40phonepe&pn=Example&mc=0000&mode=02&sign=a%2Bb%3D"
        val matrix = MultiFormatWriter().encode(expected, BarcodeFormat.QR_CODE, 420, 420)
        val pixels = IntArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) 0xffffffff.toInt() else 0xff000000.toInt()
        }
        val source = RGBLuminanceSource(matrix.width, matrix.height, pixels)
        var rotated = RotatableLuminanceSource(source.matrix, source.width, source.height) as com.google.zxing.LuminanceSource
        repeat(4) {
            assertEquals(listOf(expected), LocalQrDecoder().decodeAll(rotated))
            rotated = rotated.rotateCounterClockwise()
        }
    }

    @Test
    fun decodesQrCodesLocallyIncludingRotatedImages() {
        val expected = "upi://pay?pa=shop%40icici&pn=A%20%26%20B&mc=5912&tr=ORDER%2f123&mode=02&orgid=123456&sign=a%2Bb%2Fc%3D"
        val matrix = MultiFormatWriter().encode(expected, BarcodeFormat.QR_CODE, 240, 240)
        val pixels = IntArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) 0xff000000.toInt() else 0xffffffff.toInt()
        }
        val source = RGBLuminanceSource(matrix.width, matrix.height, pixels)
        val rotated = RotatableLuminanceSource(source.matrix, source.width, source.height).rotateCounterClockwise()

        assertEquals(expected, LocalQrDecoder().decode(rotated))
    }
}
