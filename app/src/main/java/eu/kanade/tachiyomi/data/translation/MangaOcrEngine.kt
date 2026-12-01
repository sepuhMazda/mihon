package eu.kanade.tachiyomi.data.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslationBlock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import tachiyomi.domain.storage.service.TranslationPreferences
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

/**
 * Runs bundled Google ML Kit OCR on-device (Latin, Japanese, Chinese, Korean), clusters
 * nearby text blocks into speech bubbles, and samples bubble background/text colors.
 */
@Inject
@SingleIn(AppScope::class)
class MangaOcrEngine {

    private val latinRecognizer: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val japaneseRecognizer: TextRecognizer by lazy {
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    }
    private val chineseRecognizer: TextRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }
    private val koreanRecognizer: TextRecognizer by lazy {
        TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    }

    suspend fun extractBlocks(bitmap: Bitmap, sourceScript: String): List<RemoteTranslationBlock> =
        withContext(Dispatchers.Default) {
            if (bitmap.width <= 0 || bitmap.height <= 0) return@withContext emptyList()
            val image = InputImage.fromBitmap(bitmap, 0)

            val recognized = when (sourceScript) {
                TranslationPreferences.SCRIPT_JAPANESE -> recognize(japaneseRecognizer, image)
                TranslationPreferences.SCRIPT_CHINESE -> recognize(chineseRecognizer, image)
                TranslationPreferences.SCRIPT_KOREAN -> recognize(koreanRecognizer, image)
                TranslationPreferences.SCRIPT_LATIN -> recognize(latinRecognizer, image)
                else -> recognizeAuto(image)
            }

            val rawItems = recognized.textBlocks.mapNotNull { block ->
                val rect = block.boundingBox ?: return@mapNotNull null
                val text = block.text.trim().replace(Regex("\\s+"), " ")
                if (text.isBlank()) return@mapNotNull null
                // Filter out tiny single punctuation noise outside real dialogue
                if (text.length == 1 && !text[0].isLetterOrDigit() && !isCjkChar(text[0])) {
                    return@mapNotNull null
                }
                RawBubble(rect = Rect(rect), text = text)
            }

            if (rawItems.isEmpty()) return@withContext emptyList()

            val clustered = clusterBubbles(rawItems, bitmap.width, bitmap.height)
            val w = bitmap.width.toDouble()
            val h = bitmap.height.toDouble()

            clustered.map { bubble ->
                val clamped = Rect(
                    bubble.rect.left.coerceIn(0, bitmap.width - 1),
                    bubble.rect.top.coerceIn(0, bitmap.height - 1),
                    bubble.rect.right.coerceIn(1, bitmap.width),
                    bubble.rect.bottom.coerceIn(1, bitmap.height),
                )
                val (bgHex, fgHex) = sampleBubbleColors(bitmap, clamped)
                RemoteTranslationBlock(
                    box = listOf(
                        clamped.left / w,
                        clamped.top / h,
                        clamped.right / w,
                        clamped.bottom / h,
                    ),
                    original = bubble.text,
                    bgColor = bgHex,
                    textColor = fgHex,
                )
            }
        }

    private suspend fun recognizeAuto(image: InputImage): Text {
        // Japanese recognizer covers both Japanese (Kana/Kanji) and Latin text.
        val jp = recognize(japaneseRecognizer, image)
        if (containsJapaneseKana(jp.text)) {
            return jp
        }
        val ko = recognize(koreanRecognizer, image)
        if (containsKoreanHangul(ko.text)) {
            return ko
        }
        val zh = recognize(chineseRecognizer, image)
        if (containsCjkIdeograph(zh.text) && zh.text.length >= jp.text.length) {
            return zh
        }
        val latin = recognize(latinRecognizer, image)
        return listOf(jp, ko, zh, latin).maxByOrNull { meaningfulCharCount(it.text) } ?: jp
    }

    private suspend fun recognize(recognizer: TextRecognizer, image: InputImage): Text {
        return recognizer.process(image).awaitTask()
    }

    private fun clusterBubbles(items: List<RawBubble>, imgW: Int, imgH: Int): List<RawBubble> {
        val marginX = (imgW * 0.025f).toInt().coerceAtLeast(10)
        val marginY = (imgH * 0.025f).toInt().coerceAtLeast(10)

        val remaining = items.toMutableList()
        val merged = mutableListOf<RawBubble>()

        while (remaining.isNotEmpty()) {
            val seed = remaining.removeAt(0)
            var currentRect = Rect(seed.rect)
            val group = mutableListOf(seed)

            var changed = true
            while (changed) {
                changed = false
                val expanded = Rect(
                    currentRect.left - marginX,
                    currentRect.top - marginY,
                    currentRect.right + marginX,
                    currentRect.bottom + marginY,
                )
                val iter = remaining.iterator()
                while (iter.hasNext()) {
                    val cand = iter.next()
                    if (Rect.intersects(expanded, cand.rect)) {
                        // Avoid merging two huge distant panels together
                        val union = Rect(currentRect).apply { union(cand.rect) }
                        if (union.width() <= imgW * 0.65f && union.height() <= imgH * 0.45f) {
                            currentRect = union
                            group += cand
                            iter.remove()
                            changed = true
                        }
                    }
                }
            }

            // Vertical CJK columns read right-to-left; horizontal lines read top-to-bottom, left-to-right.
            val verticalCjk = group.count {
                it.rect.height() > it.rect.width() * 1.15f && it.text.any(::isCjkChar)
            }
            val orderedText = if (verticalCjk * 2 >= group.size) {
                group.sortedWith(
                    compareByDescending<RawBubble> { it.rect.centerX() / 24 }.thenBy { it.rect.top },
                )
            } else {
                group.sortedWith(
                    compareBy<RawBubble> { it.rect.top / 20 }.thenBy { it.rect.left },
                )
            }.joinToString(" ") { it.text }
            merged += RawBubble(rect = currentRect, text = orderedText)
        }

        // Reading order: top-to-bottom
        return merged.sortedWith(compareBy<RawBubble> { it.rect.top / 40 }.thenByDescending { it.rect.right })
    }

    private fun sampleBubbleColors(bitmap: Bitmap, rect: Rect): Pair<String, String> {
        val rValues = mutableListOf<Int>()
        val gValues = mutableListOf<Int>()
        val bValues = mutableListOf<Int>()

        val pad = 4
        val left = (rect.left - pad).coerceIn(0, bitmap.width - 1)
        val right = (rect.right + pad).coerceIn(0, bitmap.width - 1)
        val top = (rect.top - pad).coerceIn(0, bitmap.height - 1)
        val bottom = (rect.bottom + pad).coerceIn(0, bitmap.height - 1)

        val steps = 5
        for (i in 0..steps) {
            val x = left + ((right - left) * i) / steps
            val y = top + ((bottom - top) * i) / steps
            for ((px, py) in listOf(x to top, x to bottom, left to y, right to y)) {
                val pixel = bitmap.getPixel(px.coerceIn(0, bitmap.width - 1), py.coerceIn(0, bitmap.height - 1))
                rValues += Color.red(pixel)
                gValues += Color.green(pixel)
                bValues += Color.blue(pixel)
            }
        }

        val bgR = median(rValues)
        val bgG = median(gValues)
        val bgB = median(bValues)
        val bgHex = String.format("#%02X%02X%02X", bgR, bgG, bgB)
        val luminance = 0.299 * bgR + 0.587 * bgG + 0.114 * bgB
        val fgHex = if (luminance >= 140.0) "#111111" else "#FFFFFF"
        return bgHex to fgHex
    }

    private fun median(values: List<Int>): Int {
        if (values.isEmpty()) return 255
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun containsJapaneseKana(text: String): Boolean = text.any { ch ->
        ch in '\u3040'..'\u309F' || ch in '\u30A0'..'\u30FF'
    }

    private fun containsKoreanHangul(text: String): Boolean = text.any { ch ->
        ch in '\uAC00'..'\uD7AF' || ch in '\u1100'..'\u11FF'
    }

    private fun containsCjkIdeograph(text: String): Boolean = text.any { isCjkChar(it) }

    private fun isCjkChar(ch: Char): Boolean = ch in '\u4E00'..'\u9FFF' ||
        ch in '\u3040'..'\u30FF' ||
        ch in '\uAC00'..'\uD7AF'

    private fun meaningfulCharCount(text: String): Int = text.count { it.isLetterOrDigit() || isCjkChar(it) }

    private data class RawBubble(
        val rect: Rect,
        val text: String,
    )
}

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { exc ->
        if (cont.isActive) cont.resumeWithException(exc)
    }
    addOnCanceledListener {
        if (cont.isActive) cont.cancel()
    }
}
