package eu.kanade.presentation.more.settings.screen

import android.text.format.Formatter
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.data.download.remote.RemoteSyncMetaResponse
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateStatusResponse
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import tachiyomi.domain.storage.service.TranslationPreferences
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
        val scope = rememberCoroutineScope()
        val preferences = remember { context.appGraph.remoteStoragePreferences }
        val client = remember { context.appGraph.remoteStorageClient }
        val remoteCache = remember { context.appGraph.remoteDownloadCache }
        val syncManager = remember { context.appGraph.remoteLibrarySyncManager }
        val translationPreferences = remember { context.appGraph.translationPreferences }
        val translationRepository = remember { context.appGraph.translationRepository }
        val translationIndexCache = remember { context.appGraph.translationIndexCache }
        val translationDiagnostics = remember { context.appGraph.translationDiagnostics }

        val token by preferences.apiToken.collectAsState()
        val enabled by preferences.enabled.collectAsState()
        val diagLogs by translationDiagnostics.logsText.collectAsState()
        var showLogsDialog by remember { mutableStateOf(false) }
        var healthSubtitle by remember { mutableStateOf<String?>(null) }
        var reindexSubtitle by remember { mutableStateOf<String?>(null) }
        var syncStatusSubtitle by remember { mutableStateOf<String?>(null) }
        var translateStatusSubtitle by remember { mutableStateOf<String?>(null) }
        var isSyncing by remember { mutableStateOf(false) }

        fun formatTranslateStatus(st: RemoteTranslateStatusResponse): String {
            return if (st.enabled) {
                val visionPart = st.visionModel.takeIf { it.isNotBlank() }?.let { " / $it" }.orEmpty()
                "Ready • ${st.textModel}$visionPart • ${st.cachedPages} pages cached"
            } else {
                "Waiting for LLM_API_KEY & LLM_TEXT_MODEL on Jetson (${st.cachedPages} cached)"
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
                        title = stringResource(MR.strings.pref_translate_status),
                        subtitle = translateStatusSubtitle ?: stringResource(MR.strings.pref_translate_status_summary),
                        onClick = {
                            translateStatusSubtitle = "Checking..."
                            scope.launch {
                                client.getTranslateStatus()
                                    .onSuccess { st ->
                                        val msg = formatTranslateStatus(st)
                                        translateStatusSubtitle = msg
                                        context.toast(msg)
                                    }
                                    .onFailure { e ->
                                        val msg = "Status check failed: ${e.message}"
                                        translateStatusSubtitle = msg
                                        context.toast(msg)
                                    }
                            }
                        },
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = translationPreferences.targetLang,
                        entries = mapOf(
                            TranslationPreferences.LANG_INDONESIAN to "Indonesian (Bahasa Indonesia)",
                            TranslationPreferences.LANG_ENGLISH to "English",
                        ),
                        title = stringResource(MR.strings.pref_translate_target_lang),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = translationPreferences.sourceScript,
                        entries = mapOf(
                            TranslationPreferences.SCRIPT_AUTO to "Auto (JP / ZH / KO / Latin)",
                            TranslationPreferences.SCRIPT_JAPANESE to "Japanese",
                            TranslationPreferences.SCRIPT_CHINESE to "Chinese",
                            TranslationPreferences.SCRIPT_KOREAN to "Korean",
                            TranslationPreferences.SCRIPT_LATIN to "Latin (English / Spanish / Indonesian)",
                        ),
                        title = stringResource(MR.strings.pref_translate_source_script),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = translationPreferences.engineMode,
                        entries = mapOf(
                            TranslationPreferences.MODE_OCR_TEXT to "On-device OCR + 9Router Text (NSFW-safe)",
                            TranslationPreferences.MODE_VISION_FALLBACK to "9Router Vision + OCR Auto-Fallback",
                        ),
                        title = stringResource(MR.strings.pref_translate_engine_mode),
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(MR.strings.pref_translate_clear_render_cache),
                        subtitle = stringResource(MR.strings.pref_translate_clear_render_cache_summary),
                        onClick = {
                            scope.launch {
                                translationRepository.clearLocalRenderedCache()
                                context.toast("Cleared rendered translation cache")
                            }
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "View translator logs",
                        subtitle = diagLogs.lineSequence().lastOrNull()?.take(80)?.ifBlank { null }
                            ?: "No translation logs recorded yet",
                        onClick = { showLogsDialog = true },
                    ),
                ),
            ),
            Preference.PreferenceItem.InfoPreference(stringResource(MR.strings.pref_remote_storage_info)),
        )
            .also {
                if (showLogsDialog) {
                    AlertDialog(
                        onDismissRequest = { showLogsDialog = false },
                        title = { Text("Translator Logs") },
                        text = {
                            SelectionContainer {
                                Text(
                                    text = diagLogs.ifBlank { "No translation logs recorded yet." },
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 380.dp)
                                        .verticalScroll(rememberScrollState())
                                        .horizontalScroll(rememberScrollState()),
                                )
                            }
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    context.copyToClipboard("Translator Logs", diagLogs)
                                    context.toast("Copied logs")
                                },
                                enabled = diagLogs.isNotBlank(),
                            ) {
                                Text("Copy")
                            }
                        },
                        dismissButton = {
                            TextButton(
                                onClick = {
                                    translationDiagnostics.clear()
                                    showLogsDialog = false
                                },
                            ) {
                                Text("Clear")
                            }
                        },
                    )
                }
            }
    }
}
