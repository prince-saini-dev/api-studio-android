package cloud.apistudio

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.ByteArrayOutputStream

/** Draws a report on A4 pages with the system fonts, so every language the device can show works. */
internal object ReportPdf {
    private const val WIDTH = 595
    private const val HEIGHT = 842
    private const val MARGIN = 36
    private const val CHUNK_LINES = 60

    fun render(blocks: List<Block>): ByteArray {
        val document = PdfDocument()
        try {
            var number = 1
            var page = document.startPage(PdfDocument.PageInfo.Builder(WIDTH, HEIGHT, number).create())
            var y = MARGIN.toFloat()
            val footer = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { textSize = 8f; color = Color.GRAY }
            fun finishPage() {
                page.canvas.drawText("$number", WIDTH - MARGIN - footer.measureText("$number"), HEIGHT - 18f, footer)
                document.finishPage(page)
            }
            fun nextPage() {
                finishPage()
                number++
                page = document.startPage(PdfDocument.PageInfo.Builder(WIDTH, HEIGHT, number).create())
                y = MARGIN.toFloat()
            }
            for (block in blocks) {
                val paint = paint(block.kind)
                y += if (block.kind == BlockKind.HEADING) 14 else 3
                // Keep a heading with at least a few lines of what follows it.
                if (block.kind == BlockKind.HEADING && y > HEIGHT - MARGIN - 60) nextPage()
                val text = if (block.kind == BlockKind.BULLET) "•  ${block.text}" else block.text
                for (chunk in text.split('\n').chunked(CHUNK_LINES)) {
                    @Suppress("DEPRECATION") // StaticLayout.Builder needs API 23
                    val layout = StaticLayout(chunk.joinToString("\n"), paint, WIDTH - 2 * MARGIN, Layout.Alignment.ALIGN_NORMAL, 1.1f, 0f, false)
                    for (line in 0 until layout.lineCount) {
                        val height = layout.getLineBottom(line) - layout.getLineTop(line)
                        if (y + height > HEIGHT - MARGIN) nextPage()
                        val canvas = page.canvas
                        canvas.save()
                        canvas.clipRect(0f, y, WIDTH.toFloat(), y + height)
                        canvas.translate(MARGIN.toFloat(), y - layout.getLineTop(line))
                        layout.draw(canvas)
                        canvas.restore()
                        y += height
                    }
                }
            }
            finishPage()
            return ByteArrayOutputStream().also(document::writeTo).toByteArray()
        } finally {
            document.close()
        }
    }

    private fun paint(kind: BlockKind) = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(26, 29, 33)
        textSize = when (kind) {
            BlockKind.TITLE -> 20f
            BlockKind.HEADING -> 13f
            BlockKind.CODE -> 7.5f
            else -> 9.5f
        }
        typeface = when (kind) {
            BlockKind.TITLE, BlockKind.HEADING -> Typeface.DEFAULT_BOLD
            BlockKind.CODE -> Typeface.MONOSPACE
            else -> Typeface.DEFAULT
        }
    }
}
