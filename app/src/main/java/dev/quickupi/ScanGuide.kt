package dev.quickupi

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

class ScanGuide(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val side = min(width * .7f, height * .46f)
        val left = (width - side) / 2
        val top = (height - side) / 2
        val right = left + side
        val bottom = top + side
        paint.color = 0x77000000
        canvas.drawRect(0f, 0f, width.toFloat(), top, paint)
        canvas.drawRect(0f, bottom, width.toFloat(), height.toFloat(), paint)
        canvas.drawRect(0f, top, left, bottom, paint)
        canvas.drawRect(right, top, width.toFloat(), bottom, paint)
        paint.color = android.graphics.Color.WHITE
        paint.strokeWidth = 3 * resources.displayMetrics.density
        for (x in listOf(left, right)) for (y in listOf(top, bottom)) {
            canvas.drawLine(x, y, x + (if (x == left) side else -side) * .12f, y, paint)
            canvas.drawLine(x, y, x, y + (if (y == top) side else -side) * .12f, paint)
        }
    }
}
