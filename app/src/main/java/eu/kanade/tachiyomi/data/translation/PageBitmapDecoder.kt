package eu.kanade.tachiyomi.data.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import ca.mpreg.imagedecoder.ImageDecoder
import java.io.ByteArrayInputStream
import java.io.IOException

/**
 * Decodes comic pages including AVIF, JXL, HEIF, WebP, PNG, and JPEG into a software ARGB_8888 [Bitmap]
 * compatible with ML Kit OCR and Canvas rendering.
 */
internal object PageBitmapDecoder {

    fun decode(rawImageBytes: ByteArray, mutable: Boolean = false): Bitmap {
        val decoded = decodeViaNativeDecoder(rawImageBytes)
            ?: decodeViaBitmapFactory(rawImageBytes, mutable)
            ?: throw IOException("Failed to decode comic page image (${rawImageBytes.size} bytes)")

        if (decoded.config == Bitmap.Config.ARGB_8888 && (!mutable || decoded.isMutable)) {
            return decoded
        }
        val converted = decoded.copy(Bitmap.Config.ARGB_8888, mutable)
            ?: run {
                decoded.recycle()
                throw IOException("Failed to convert decoded bitmap to ARGB_8888")
            }
        decoded.recycle()
        return converted
    }

    private fun decodeViaNativeDecoder(rawImageBytes: ByteArray): Bitmap? {
        return try {
            ImageDecoder.open(ByteArrayInputStream(rawImageBytes)).use { decoder ->
                decoder.decodeToBitmap(null, 1)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeViaBitmapFactory(rawImageBytes: ByteArray, mutable: Boolean): Bitmap? {
        val opts = BitmapFactory.Options().apply {
            inMutable = mutable
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return try {
            BitmapFactory.decodeByteArray(rawImageBytes, 0, rawImageBytes.size, opts)
        } catch (_: Throwable) {
            null
        }
    }
}
