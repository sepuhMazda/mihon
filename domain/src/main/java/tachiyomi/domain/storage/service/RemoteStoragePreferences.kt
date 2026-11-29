package tachiyomi.domain.storage.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

@Inject
@SingleIn(AppScope::class)
class RemoteStoragePreferences(
    preferenceStore: PreferenceStore,
) {

    val enabled: Preference<Boolean> = preferenceStore.getBoolean("pref_remote_storage_enabled", false)

    val primaryUrl: Preference<String> = preferenceStore.getString("pref_remote_storage_primary_url", "")

    val fallbackUrl: Preference<String> = preferenceStore.getString("pref_remote_storage_fallback_url", "")

    val apiToken: Preference<String> = preferenceStore.getString("pref_remote_storage_api_token", "")

    val preferServerFetch: Preference<Boolean> = preferenceStore.getBoolean("pref_remote_storage_server_fetch", true)

    fun isConfiguredAndEnabled(): Boolean {
        if (!enabled.get()) return false
        val hasUrl = primaryUrl.get().isNotBlank() || fallbackUrl.get().isNotBlank()
        return hasUrl && apiToken.get().isNotBlank()
    }
}
