package tachiyomi.domain.storage.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

@Inject
@SingleIn(AppScope::class)
class TranslationPreferences(
    preferenceStore: PreferenceStore,
) {

    val enabled: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_enabled", false)

    val targetLang: Preference<String> = preferenceStore.getString("pref_translate_target_lang", LANG_INDONESIAN)

    val sourceScript: Preference<String> = preferenceStore.getString("pref_translate_source_script", SCRIPT_AUTO)

    val engineMode: Preference<String> = preferenceStore.getString("pref_translate_engine_mode", MODE_OCR_TEXT)

    companion object {
        const val LANG_INDONESIAN = "id"
        const val LANG_ENGLISH = "en"

        const val SCRIPT_AUTO = "auto"
        const val SCRIPT_JAPANESE = "japanese"
        const val SCRIPT_CHINESE = "chinese"
        const val SCRIPT_KOREAN = "korean"
        const val SCRIPT_LATIN = "latin"

        const val MODE_OCR_TEXT = "ocr_text"
        const val MODE_VISION_FALLBACK = "vision_fallback"
    }
}
