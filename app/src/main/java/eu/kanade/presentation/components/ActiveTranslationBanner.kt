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

/**
 * Compact live status bar showing the currently running background translation job
 * (manga, chapter, page progress, queued count) with a one-tap Stop action.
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

    val titleLine = if (showMangaTitle && current.mangaTitle.isNotBlank()) {
        "Translating: ${current.mangaTitle}"
    } else {
        "Translating chapter..."
    }
    val detailLine = buildString {
        if (current.chapterName.isNotBlank()) {
            append(current.chapterName)
            append(" • ")
        }
        if (current.queued || current.totalPages <= 0) {
            append("Menyiapkan halaman...")
        } else {
            append("Hal ${current.completedPages}/${current.totalPages}")
        }
        if (current.failedPages > 0) {
            append(" (${current.failedPages} gagal)")
        }
        if (queuedCount > 0) {
            append(" • +$queuedCount antre")
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        tonalElevation = 2.dp,
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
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
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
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
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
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
                    trackColor = MaterialTheme.colorScheme.primaryContainer,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.primaryContainer,
                )
            }
        }
    }
}
