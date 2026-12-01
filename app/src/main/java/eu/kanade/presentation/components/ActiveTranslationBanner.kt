package eu.kanade.presentation.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.translation.ChapterTranslationProgress
import eu.kanade.tachiyomi.data.translation.TranslationPhase

/**
 * Compact live status bar showing the currently running local OCR or Jetson server-side
 * translation job (manga, chapter, page progress, queued count) with a one-tap Stop action.
 */
@Composable
fun ActiveTranslationBanner(
    activeChapters: Collection<ChapterTranslationProgress>,
    showMangaTitle: Boolean = true,
    onClick: ((Long) -> Unit)? = null,
    onCancelAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (activeChapters.isEmpty()) return

    val current = activeChapters.firstOrNull { !it.queued } ?: activeChapters.first()
    val queuedCount = (activeChapters.size - 1).coerceAtLeast(0)
    val isServerSide = current.phase == TranslationPhase.SERVER_RUNNING ||
        current.phase == TranslationPhase.SERVER_QUEUED

    val prefix = when (current.phase) {
        TranslationPhase.LOCAL_OCR -> "Menyiapkan OCR"
        TranslationPhase.SERVER_RUNNING, TranslationPhase.SERVER_QUEUED -> "Server Jetson"
        TranslationPhase.LOCAL_TRANSLATING -> "Translating"
    }
    val titleLine = if (showMangaTitle && current.mangaTitle.isNotBlank()) {
        "$prefix: ${current.mangaTitle}"
    } else {
        when (current.phase) {
            TranslationPhase.LOCAL_OCR -> "Menyiapkan OCR (tunggu kirim ke Jetson)..."
            TranslationPhase.SERVER_RUNNING, TranslationPhase.SERVER_QUEUED ->
                "Diterjemahkan di Jetson (aman tutup app)"
            TranslationPhase.LOCAL_TRANSLATING -> "Translating chapter..."
        }
    }
    val detailLine = buildString {
        if (current.chapterName.isNotBlank()) {
            append(current.chapterName)
            append(" • ")
        }
        when {
            current.phase == TranslationPhase.LOCAL_OCR && current.totalPages > 0 -> {
                append("OCR ${current.completedPages}/${current.totalPages}")
            }
            current.queued || current.totalPages <= 0 -> {
                append(if (isServerSide) "Antre di Jetson..." else "Menyiapkan halaman...")
            }
            else -> {
                append("Hal ${current.completedPages}/${current.totalPages}")
            }
        }
        if (current.failedPages > 0) {
            append(" (${current.failedPages} gagal)")
        }
        if (queuedCount > 0) {
            append(" • +$queuedCount antre")
        }
        if (isServerSide && showMangaTitle) {
            append(" • Aman tutup app")
        }
    }

    val containerColor = if (isServerSide) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    val contentColor = if (isServerSide) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }

    Surface(
        color = containerColor,
        contentColor = contentColor,
        tonalElevation = 2.dp,
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick != null && current.mangaId != 0L) {
                    Modifier.clickable { onClick(current.mangaId) }
                } else {
                    Modifier
                },
            ),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = contentColor,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = titleLine,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = detailLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(onClick = onCancelAll) {
                    Text(
                        text = "Stop",
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            if (!current.queued && current.totalPages > 0) {
                LinearProgressIndicator(
                    progress = { (current.completedPages.toFloat() / current.totalPages.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = containerColor,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = containerColor,
                )
            }
        }
    }
}
