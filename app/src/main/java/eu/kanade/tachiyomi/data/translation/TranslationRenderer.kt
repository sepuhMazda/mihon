package eu.kanade.tachiyomi.data.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslationBlock
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Renders translated text bubbles non-destructively onto a mutable copy of a comic page bitmap.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationRenderer {

    fun renderToFile(rawImageBytes: ByteArray, blocks: List<RemoteTranslationBlock>, outFile: File) {
        if (blocks.isEmpty()) {
            writeAtomically(outFile) { it.writeBytes(rawImageBytes) }
            return
        }

        val bitmap = PageBitmapDecoder.decode(rawImageBytes, mutable = true)

        try {
            val canvas = Canvas(bitmap)
            val w = bitmap.width.toFloat()
            val h = bitmap.height.toFloat()

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }
            val strokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
            }

            for (block in blocks) {
                val text = block.translated.trim()
                if (text.isEmpty() || block.box.size < 4) continue

                val padX = max(4f, w * 0.008f)
                val padY = max(4f, h * 0.006f)
                var left = (block.box[0].toFloat() * w - padX).coerceIn(0f, w)
                val top = (block.box[1].toFloat() * h - padY).coerceIn(0f, h)
                var right = (block.box[2].toFloat() * w + padX).coerceIn(left + 8f, w)
                val bottom = (block.box[3].toFloat() * h + padY).coerceIn(top + 8f, h)

                // Narrow vertical CJK bubbles need wider horizontal breathing room for Latin words.
                val boxW = right - left
                val boxH = bottom - top
                if (boxH > boxW * 1.4f && boxW < w * 0.16f) {
                    val targetW = min(max(boxW * 1.55f, min(w * 0.14f, boxH * 0.65f)), w * 0.24f)
                    val extra = (targetW - boxW) / 2f
                    left = (left - extra).coerceIn(0f, w - 8f)
                    right = (right + extra).coerceIn(left + 8f, w)
                }

                val rect = RectF(left, top, right, bottom)
                val bgColor = parseColorOrDefault(block.bgColor, Color.WHITE)
                val fgColor = parseColorOrDefault(block.textColor, Color.parseColor("#111111"))

                bgPaint.color = bgColor
                val corner = min(rect.width(), rect.height()) * 0.22f
                canvas.drawRoundRect(rect, corner, corner, bgPaint)

                val innerW = max(12, (rect.width() - padX * 1.4f).toInt())
                val innerH = max(12, (rect.height() - padY * 1.2f).toInt())

                val fittedSize = findOptimalTextSize(text, textPaint, innerW, innerH)
                textPaint.textSize = fittedSize
                textPaint.color = fgColor

                val layout = buildStaticLayout(text, textPaint, innerW)
                val drawX = rect.left + (rect.width() - innerW) / 2f
                val drawY = rect.top + max(0f, (rect.height() - layout.height) / 2f)

                canvas.save()
                canvas.clipRect(rect)
                canvas.translate(drawX, drawY)

                // Subtle contrasting outline improves readability on colored/textured backgrounds.
                if (bgColor != Color.WHITE && bgColor != Color.BLACK) {
                    strokePaint.textSize = fittedSize
                    strokePaint.strokeWidth = max(2f, fittedSize * 0.12f)
                    strokePaint.color = if (fgColor == Color.WHITE) Color.BLACK else Color.WHITE
                    buildStaticLayout(text, strokePaint, innerW).draw(canvas)
                }

                layout.draw(canvas)
                canvas.restore()
            }

            writeAtomically(outFile) { tmp ->
                tmp.outputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun findOptimalTextSize(text: String, paint: TextPaint, maxW: Int, maxH: Int): Float {
        var low = 7f
        var high = min(64f, maxH * 0.8f).coerceAtLeast(10f)
        var best = low
        repeat(10) {
            val mid = (low + high) / 2f
            paint.textSize = mid
            val layout = buildStaticLayout(text, paint, maxW)
            var maxLineW = 0f
            for (i in 0 until layout.lineCount) {
                maxLineW = max(maxLineW, layout.getLineWidth(i))
            }
            if (layout.height <= maxH && maxLineW <= maxW + 1f) {
                best = mid
                low = mid
            } else {
                high = mid
            }
        }
        return best
    }

    private fun buildStaticLayout(text: String, paint: TextPaint, width: Int): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, max(1, width))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.05f)
            .build()
    }

    private fun parseColorOrDefault(hex: String, fallback: Int): Int {
        return try {
            Color.parseColor(hex)
        } catch (_: Throwable) {
            fallback
        }
    }

    private fun writeAtomically(target: File, writer: (File) -> Unit) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
        try {
            writer(tmp)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }
}
