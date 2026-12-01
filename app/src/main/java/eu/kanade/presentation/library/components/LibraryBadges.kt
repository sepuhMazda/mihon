package eu.kanade.presentation.library.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.PreviewLightDark
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.tachiyomi.ui.library.TranslationBadgeState
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Folder
import tachiyomi.presentation.core.components.Badge

private val BadgeColorActive = Color(0xFF1565C0)
private val BadgeColorComplete = Color(0xFF2E7D32)
private val BadgeColorPartial = Color(0xFFEF6C00)

@Composable
internal fun DownloadsBadge(count: Int) {
    if (count > 0) {
        Badge(
            text = "$count",
            color = MaterialTheme.colorScheme.tertiary,
            textColor = MaterialTheme.colorScheme.onTertiary,
        )
    }
}

@Composable
internal fun TranslatedBadge(
    label: String,
    state: TranslationBadgeState,
) {
    if (state == TranslationBadgeState.NONE || label.isBlank()) return
    val bgColor = when (state) {
        TranslationBadgeState.ACTIVE -> BadgeColorActive
        TranslationBadgeState.COMPLETE -> BadgeColorComplete
        TranslationBadgeState.PARTIAL -> BadgeColorPartial
        TranslationBadgeState.NONE -> return
    }
    Badge(
        text = label,
        color = bgColor,
        textColor = Color.White,
    )
}

@Composable
internal fun UnreadBadge(count: Long) {
    if (count > 0) {
        Badge(text = "$count")
    }
}

@Composable
internal fun LanguageBadge(
    isLocal: Boolean,
    sourceLanguage: String,
) {
    if (isLocal) {
        Badge(
            imageVector = MaterialSymbols.Rounded.Folder,
            color = MaterialTheme.colorScheme.tertiary,
            iconColor = MaterialTheme.colorScheme.onTertiary,
        )
    } else if (sourceLanguage.isNotEmpty()) {
        Badge(
            text = sourceLanguage.uppercase(),
            color = MaterialTheme.colorScheme.tertiary,
            textColor = MaterialTheme.colorScheme.onTertiary,
        )
    }
}

@PreviewLightDark
@Composable
private fun BadgePreview() {
    TachiyomiPreviewTheme {
        Column {
            DownloadsBadge(count = 10)
            UnreadBadge(count = 10)
            TranslatedBadge(label = "TR ✓", state = TranslationBadgeState.COMPLETE)
            TranslatedBadge(label = "TR 8/98", state = TranslationBadgeState.PARTIAL)
            LanguageBadge(isLocal = true, sourceLanguage = "EN")
            LanguageBadge(isLocal = false, sourceLanguage = "EN")
        }
    }
}
