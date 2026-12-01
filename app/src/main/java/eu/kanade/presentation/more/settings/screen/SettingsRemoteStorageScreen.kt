package eu.kanade.presentation.more.settings.screen

import android.text.format.Formatter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.data.download.remote.RemoteSyncMetaResponse
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateStatusResponse
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import mihon.core.navigation.LocalNavigator
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import java.text.DateFormat
import java.util.Date

@Serializable
data object SettingsRemoteStorageScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.pref_remote_storage

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val navigator = LocalNavigator.current
        val scope = rememberCoroutineScope()
        val preferences = remember { context.appGraph.remoteStoragePreferences }
        val client = remember { context.appGraph.remoteStorageClient }
        val remoteCache = remember { context.appGraph.remoteDownloadCache }
        val syncManager = remember { context.appGraph.remoteLibrarySyncManager }
        val translationIndexCache = remember { context.appGraph.translationIndexCache }

        val token by preferences.apiToken.collectAsState()
        val enabled by preferences.enabled.collectAsState()
        var healthSubtitle by remember { mutableStateOf<String?>(null) }
        var reindexSubtitle by remember { mutableStateOf<String?>(null) }
        var syncStatusSubtitle by remember { mutableStateOf<String?>(null) }
        var translateStatusSubtitle by remember { mutableStateOf<String?>(null) }
        var isSyncing by remember { mutableStateOf(false) }

        fun formatTranslateStatus(st: RemoteTranslateStatusResponse): String {
            return if (st.enabled) {
                val fbPart = if (st.textFallbackModels.isNotEmpty()) {
                    " (+${st.textFallbackModels.size} fallback)"
                } else {
                    ""
                }
                "Ready • ${st.textModel}$fbPart • ${st.cachedPages} cached"
            } else {
                "Tap to configure 9Router models on Jetson (${st.cachedPages} cached)"
            }
        }

        fun formatSyncMeta(meta: RemoteSyncMetaResponse): String {
            if (!meta.exists) return "No library snapshot on NAS yet"
            val sizeText = Formatter.formatFileSize(context, meta.sizeBytes)
            val timeText = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                .format(Date(meta.updatedAt * 1000L))
            val devicePart = meta.deviceName.takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()
            return "Rev #${meta.revision} ($sizeText)$devicePart • $timeText"
        }

        LaunchedEffect(enabled, token) {
            if (preferences.isConfiguredAndEnabled()) {
                syncManager.getRemoteMeta().onSuccess { meta ->
                    syncStatusSubtitle = formatSyncMeta(meta)
                }
                client.getTranslateStatus().onSuccess { st ->
                    translateStatusSubtitle = formatTranslateStatus(st)
                }
            }
        }

        return listOf(
            Preference.PreferenceItem.SwitchPreference(
                preference = preferences.enabled,
                title = stringResource(MR.strings.pref_remote_storage_enabled),
                subtitle = stringResource(MR.strings.pref_remote_storage_enabled_summary),
            ),
            Preference.PreferenceItem.SwitchPreference(
                preference = preferences.preferServerFetch,
                title = stringResource(MR.strings.pref_remote_storage_server_fetch),
                subtitle = stringResource(MR.strings.pref_remote_storage_server_fetch_summary),
            ),
            Preference.PreferenceItem.EditTextPreference(
                preference = preferences.primaryUrl,
                title = stringResource(MR.strings.pref_remote_storage_primary_url),
                subtitle = "%s",
                onValueChanged = {
                    client.invalidateEndpointCache()
                    true
                },
            ),
            Preference.PreferenceItem.EditTextPreference(
                preference = preferences.fallbackUrl,
                title = stringResource(MR.strings.pref_remote_storage_fallback_url),
                subtitle = "%s",
                onValueChanged = {
                    client.invalidateEndpointCache()
                    true
                },
            ),
            Preference.PreferenceItem.EditTextPreference(
                preference = preferences.apiToken,
                title = stringResource(MR.strings.pref_remote_storage_api_token),
                subtitle = if (token.isBlank()) {
                    stringResource(MR.strings.pref_remote_storage_token_not_set)
                } else {
                    stringResource(MR.strings.pref_remote_storage_token_set)
                },
                onValueChanged = {
                    client.invalidateEndpointCache()
                    true
                },
            ),
            Preference.PreferenceItem.TextPreference(
                title = stringResource(MR.strings.pref_remote_storage_test_connection),
                subtitle = healthSubtitle ?: stringResource(MR.strings.pref_remote_storage_test_connection_summary),
                onClick = {
                    healthSubtitle = "Testing..."
                    scope.launch {
                        client.invalidateEndpointCache()
                        client.health()
                            .onSuccess { h ->
                                remoteCache.refresh(force = true)
                                translationIndexCache.refresh()
                                syncManager.getRemoteMeta().onSuccess { meta ->
                                    syncStatusSubtitle = formatSyncMeta(meta)
                                }
                                val freeText = Formatter.formatFileSize(context, h.nasFreeBytes)
                                val totalText = Formatter.formatFileSize(context, h.nasTotalBytes)
                                val msg = if (h.storageOk) {
                                    "Connected (v${h.version}) • Free $freeText / $totalText • ${h.indexedChapters} chapters"
                                } else {
                                    "Server reachable, SMB error: ${h.storageError}"
                                }
                                healthSubtitle = msg
                                context.toast(msg)
                            }
                            .onFailure { e ->
                                val msg = "Connection failed: ${e.message}"
                                healthSubtitle = msg
                                context.toast(msg)
                            }
                    }
                },
            ),
            Preference.PreferenceItem.TextPreference(
                title = stringResource(MR.strings.pref_remote_storage_reindex),
                subtitle = reindexSubtitle ?: stringResource(MR.strings.pref_remote_storage_reindex_summary),
                onClick = {
                    reindexSubtitle = "Syncing..."
                    scope.launch {
                        client.reindex()
                            .onSuccess { stats ->
                                remoteCache.refresh(force = true)
                                val msg = "Indexed ${stats.total} chapters (+${stats.added} / -${stats.removed})"
                                reindexSubtitle = msg
                                context.toast(msg)
                            }
                            .onFailure { e ->
                                val msg = "Reindex failed: ${e.message}"
                                reindexSubtitle = msg
                                context.toast(msg)
                            }
                    }
                },
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_remote_storage_sync_group),
                preferenceItems = listOf(
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(MR.strings.pref_remote_storage_sync_merge),
                        subtitle =
                        syncStatusSubtitle ?: stringResource(MR.strings.pref_remote_storage_sync_merge_summary),
                        onClick = if (isSyncing) {
                            null
                        } else {
                            {
                                isSyncing = true
                                syncStatusSubtitle = "Merging & syncing library..."
                                scope.launch {
                                    syncManager.syncMerge()
                                        .onSuccess { meta ->
                                            val msg = "Synced • ${formatSyncMeta(meta)}"
                                            syncStatusSubtitle = formatSyncMeta(meta)
                                            context.toast(msg)
                                        }
                                        .onFailure { e ->
                                            val msg = "Sync failed: ${e.message}"
                                            syncStatusSubtitle = msg
                                            context.toast(msg)
                                        }
                                    isSyncing = false
                                }
                            }
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(MR.strings.pref_remote_storage_sync_pull),
                        subtitle = stringResource(MR.strings.pref_remote_storage_sync_pull_summary),
                        onClick = if (isSyncing) {
                            null
                        } else {
                            {
                                isSyncing = true
                                syncStatusSubtitle = "Pulling library from NAS..."
                                scope.launch {
                                    syncManager.pullFromServer()
                                        .onSuccess { meta ->
                                            val msg = "Pulled • ${formatSyncMeta(meta)}"
                                            syncStatusSubtitle = formatSyncMeta(meta)
                                            context.toast(msg)
                                        }
                                        .onFailure { e ->
                                            val msg = "Pull failed: ${e.message}"
                                            syncStatusSubtitle = msg
                                            context.toast(msg)
                                        }
                                    isSyncing = false
                                }
                            }
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(MR.strings.pref_remote_storage_sync_push),
                        subtitle = stringResource(MR.strings.pref_remote_storage_sync_push_summary),
                        onClick = if (isSyncing) {
                            null
                        } else {
                            {
                                isSyncing = true
                                syncStatusSubtitle = "Pushing library to NAS..."
                                scope.launch {
                                    syncManager.pushToServer()
                                        .onSuccess { meta ->
                                            val msg = "Pushed • ${formatSyncMeta(meta)}"
                                            syncStatusSubtitle = formatSyncMeta(meta)
                                            context.toast(msg)
                                        }
                                        .onFailure { e ->
                                            val msg = "Push failed: ${e.message}"
                                            syncStatusSubtitle = msg
                                            context.toast(msg)
                                        }
                                    isSyncing = false
                                }
                            }
                        },
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_translate_group),
                preferenceItems = listOf(
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(MR.strings.pref_category_ai_translator),
                        subtitle = translateStatusSubtitle ?: stringResource(MR.strings.pref_ai_translator_summary),
                        onClick = { navigator.push(SettingsTranslatorScreen) },
                    ),
                ),
            ),
            Preference.PreferenceItem.InfoPreference(stringResource(MR.strings.pref_remote_storage_info)),
        )
    }
}
