package dev.quickupi

import android.content.ContentValues
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

object Statement {
    fun save(context: Context, rows: List<Payment>, period: String, sender: String): String {
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val name = "PayNote-${stamp}-${UUID.randomUUID().toString().take(8)}.pdf"
        val doc = PdfDocument()
        try {
            render(doc, rows, period, sender)
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Cannot create download")
                try {
                    resolver.openOutputStream(uri)?.use { doc.writeTo(it) }
                        ?: throw IOException("Cannot open download")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    if (resolver.update(uri, values, null, null) != 1) throw IOException("Cannot publish PDF")
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
            } else {
                @Suppress("DEPRECATION")
                val folder = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot open Downloads")
                val tmp = File.createTempFile(".quickupi-", ".tmp", folder)
                try {
                    tmp.outputStream().use { doc.writeTo(it) }
                    if (!tmp.renameTo(File(folder, name))) throw IOException("Cannot finish PDF")
                } finally {
                    tmp.delete()
                }
            }
        } finally {
            doc.close()
        }
        return name
    }

    private fun render(doc: PdfDocument, rows: List<Payment>, period: String, sender: String) {
        val widths = intArrayOf(78, 142, 74, 69, 176)
        val titles = listOf("Date & Time", "Receiver", "Amount (₹)", "App", "Message / Note")
        val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10f }
        val ink = Paint(Paint.ANTI_ALIAS_FLAG)
        val total = rows.fold(BigDecimal.ZERO.setScale(2)) { sum, p -> sum + BigDecimal.valueOf(p.amount, 2) }
        val generated = dateTime(System.currentTimeMillis())
        var pageNumber = 0
        var y = 0
        fun page(): PdfDocument.Page {
            val p = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, ++pageNumber).create())
            val c = p.canvas
            ink.color = Color.rgb(11, 66, 55)
            c.drawRect(0f, 0f, 595f, 94f, ink)
            ink.color = Color.WHITE
            ink.typeface = Typeface.DEFAULT_BOLD
            ink.textSize = 11f
            c.drawText("PayNote", 28f, 25f, ink)
            ink.textSize = 23f
            c.drawText("UPI Expense Statement", 28f, 55f, ink)
            ink.typeface = Typeface.DEFAULT
            ink.textSize = 11f
            c.drawText(period, 28f, 77f, ink)
            ink.color = Color.rgb(19, 49, 43)
            c.drawText("Total paid: ₹${total.toPlainString()}", 28f, 116f, ink)
            c.drawText("Transactions: ${rows.size}", 366f, 116f, ink)
            val senderText = "Sender (entered at export): " + sender.ifBlank { "Not provided" }
            val senderLayout = StaticLayout.Builder.obtain(senderText, 0, senderText.length, text, 539).build()
            drawCell(c, senderLayout, 28f, 126f)
            val top = 138 + senderLayout.height
            ink.textSize = 9f
            c.drawText("Generated $generated", 28f, 820f, ink)
            c.drawText("Page $pageNumber", 525f, 820f, ink)
            ink.color = Color.rgb(225, 238, 231)
            c.drawRect(28f, top.toFloat(), 567f, top + 24f, ink)
            ink.color = Color.rgb(16, 66, 54)
            ink.typeface = Typeface.DEFAULT_BOLD
            var x = 32f
            for (i in titles.indices) {
                c.drawText(titles[i], x, top + 16f, ink)
                x += widths[i]
            }
            y = top + 24
            return p
        }
        var current = page()
        try {
            for (row in rows) {
                val cells = listOf(dateTime(row.time), if (row.payee.isMobile) row.payee.id else "${row.payee.name}\n${row.payee.id}", decimal(row.amount),
                    row.upiApp.ifEmpty { "—" }, row.note.ifEmpty { "—" })
                val layouts = cells.mapIndexed { i, value ->
                    StaticLayout.Builder.obtain(value, 0, value.length, text, widths[i] - 8)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()
                }
                val height = layouts.maxOf { it.height } + 14
                if (y > 200 && y + height > 792) {
                    doc.finishPage(current)
                    current = page()
                }
                // Unusually tall notes can span multiple pages without losing any text.
                val linesDrawn = IntArray(layouts.size)
                while (layouts.indices.any { linesDrawn[it] < layouts[it].lineCount }) {
                    var drawnHeight = 0
                    var x = 32f
                    layouts.forEachIndexed { i, layout ->
                        val first = linesDrawn[i]
                        if (first < layout.lineCount) {
                            val startY = layout.getLineTop(first)
                            var end = first
                            while (end < layout.lineCount && layout.getLineBottom(end) - startY <= 778 - y) end++
                            if (end > first) {
                                val used = layout.getLineBottom(end - 1) - startY
                                val canvas = current.canvas
                                canvas.save()
                                canvas.clipRect(x, y + 7f, x + layout.width, y + 7f + used)
                                drawCell(canvas, layout, x, y + 7f - startY)
                                canvas.restore()
                                drawnHeight = maxOf(drawnHeight, used)
                                linesDrawn[i] = end
                            }
                        }
                        x += widths[i]
                    }
                    y += drawnHeight + 14
                    if (layouts.indices.any { linesDrawn[it] < layouts[it].lineCount }) {
                        doc.finishPage(current)
                        current = page()
                    }
                }
                ink.color = Color.LTGRAY
                current.canvas.drawLine(28f, y.toFloat(), 567f, y.toFloat(), ink)
            }
            if (rows.isEmpty()) {
                ink.color = Color.DKGRAY
                current.canvas.drawText("No payments recorded.", 32f, y + 24f, ink)
            }
        } finally {
            doc.finishPage(current)
        }
    }

    private fun drawCell(canvas: Canvas, layout: StaticLayout, x: Float, y: Float) {
        canvas.save()
        canvas.translate(x, y)
        layout.draw(canvas)
        canvas.restore()
    }
}
