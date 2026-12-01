package eu.kanade.tachiyomi.ui.library

import tachiyomi.domain.library.model.LibraryManga

enum class TranslationBadgeState {
    NONE,
    ACTIVE,
    COMPLETE,
    PARTIAL,
}

data class LibraryItem(
    val libraryManga: LibraryManga,
    val downloadCount: Int,
    val unreadCount: Long,
    val isLocal: Boolean,
    val sourceName: String,
    val sourceLanguage: String,
    val badges: Badges,
) {
    val id: Long = libraryManga.id

    data class Badges(
        val downloadCount: Int,
        val unreadCount: Long,
        val isLocal: Boolean,
        val sourceLanguage: String,
        val translatedCount: Int = 0,
        val translationBadgeLabel: String = "",
        val translationState: TranslationBadgeState = TranslationBadgeState.NONE,
    )
}
