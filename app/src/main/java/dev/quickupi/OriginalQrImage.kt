package dev.quickupi

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** Re-encode the retained payload, never an amount-modified payment intent. */
internal fun originalQrImage(payee: Payee): Bitmap {
    val payload = requireNotNull(payee.originalQr) { "Scan the original QR again." }
    require(Payee.parse(payload)?.id == payee.id) { "Scan the original QR again." }
    val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 1024, 1024,
        mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 4))
    return Bitmap.createBitmap(IntArray(matrix.width * matrix.height) { index ->
        if (matrix[index % matrix.width, index / matrix.width]) Color.BLACK else Color.WHITE
    }, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}
