package eu.kanade.presentation.more.settings.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateConfigResponse
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateConfigUpdateRequest
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateModelInfo
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateStatusResponse
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateTestResponse
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Add
import mihon.icons.materialsymbols.rounded.ArrowDownward
import mihon.icons.materialsymbols.rounded.ArrowUpward
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.Refresh
import tachiyomi.domain.storage.service.TranslationPreferences
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Serializable
data object SettingsTranslatorScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.pref_category_ai_translator

    private enum class ModelPickerTarget {
        PRIMARY_TEXT,
        PRIMARY_VISION,
        ADD_TEXT_FALLBACK,
        ADD_VISION_FALLBACK,
    }

    private enum class FallbackListTarget {
        TEXT,
        VISION,
    }

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val remotePreferences = remember { context.appGraph.remoteStoragePreferences }
        val client = remember { context.appGraph.remoteStorageClient }
        val translationPreferences = remember { context.appGraph.translationPreferences }
        val translationRepository = remember { context.appGraph.translationRepository }
        val translationDiagnostics = remember { context.appGraph.translationDiagnostics }
        val chapterTranslationManager = remember { context.appGraph.chapterTranslationManager }

        val diagLogs by translationDiagnostics.logsText.collectAsState()
        val activeJobs by chapterTranslationManager.activeChapters.collectAsState()
        var serverConfig by remember { mutableStateOf<RemoteTranslateConfigResponse?>(null) }
        var serverStatus by remember { mutableStateOf<RemoteTranslateStatusResponse?>(null) }
        var statusSubtitle by remember { mutableStateOf<String?>(null) }
        var availableModels by remember { mutableStateOf<List<RemoteTranslateModelInfo>>(emptyList()) }
        var modelsLoading by remember { mutableStateOf(false) }
        var modelsError by remember { mutableStateOf<String?>(null) }
        var isSaving by remember { mutableStateOf(false) }
        var isTesting by remember { mutableStateOf(false) }

        var activeModelPicker by remember { mutableStateOf<ModelPickerTarget?>(null) }
        var activeFallbackTarget by remember { mutableStateOf<FallbackListTarget?>(null) }
        var showBaseUrlDialog by remember { mutableStateOf(false) }
        var showApiKeyDialog by remember { mutableStateOf(false) }
        var showTimeoutDialog by remember { mutableStateOf(false) }
        var showResetDialog by remember { mutableStateOf(false) }
        var showLogsDialog by remember { mutableStateOf(false) }
        var testResult by remember { mutableStateOf<RemoteTranslateTestResponse?>(null) }

        fun formatStatus(st: RemoteTranslateStatusResponse): String {
            if (!st.enabled) {
                return "Not configured on Jetson (${st.cachedPages} pages cached)"
            }
            val fbCount = st.textFallbackModels.size
            val fbPart = if (fbCount > 0) " (+$fbCount fallback)" else ""
            val cooldownPart = if (st.cooldowns.isNotEmpty()) {
                " • ${st.cooldowns.size} in cooldown"
            } else {
                ""
            }
            return "Ready • ${st.textModel}$fbPart • ${st.cachedPages} cached$cooldownPart"
        }

        fun loadServerState(showToast: Boolean = false) {
            if (!remotePreferences.isConfiguredAndEnabled()) {
                statusSubtitle = "Configure Remote NAS Storage first"
                return
            }
            scope.launch {
                statusSubtitle = "Loading Jetson config..."
                val cfgRes = client.getTranslateConfig()
                val stRes = client.getTranslateStatus()
                cfgRes.onSuccess { cfg ->
                    serverConfig = cfg
                }.onFailure { e ->
                    statusSubtitle = "Failed to reach Jetson: ${e.message}"
                    if (showToast) context.toast("Load config failed: ${e.message}")
                }
                stRes.onSuccess { st ->
                    serverStatus = st
                    val formatted = formatStatus(st)
                    statusSubtitle = formatted
                    if (showToast) context.toast(formatted)
                }.onFailure { e ->
                    if (cfgRes.isSuccess) {
                        statusSubtitle = "Status check failed: ${e.message}"
                    }
                }
            }
        }

        fun fetchModels(force: Boolean = false) {
            if (!force && availableModels.isNotEmpty()) return
            if (!remotePreferences.isConfiguredAndEnabled()) {
                modelsError = "Configure Remote NAS Storage first"
                return
            }
            scope.launch {
                modelsLoading = true
                modelsError = null
                client.getTranslateModels()
                    .onSuccess { resp ->
                        availableModels = resp.models
                    }
                    .onFailure { e ->
                        modelsError = e.message ?: "Failed to fetch models"
                    }
                modelsLoading = false
            }
        }

        fun updateConfig(
            request: RemoteTranslateConfigUpdateRequest,
            successMsg: String,
            refreshModelsAfter: Boolean = false,
        ) {
            if (!remotePreferences.isConfiguredAndEnabled()) {
                context.toast("Configure Remote NAS Storage first")
                return
            }
            scope.launch {
                isSaving = true
                client.updateTranslateConfig(request)
                    .onSuccess { updated ->
                        serverConfig = updated
                        client.getTranslateStatus().onSuccess { st ->
                            serverStatus = st
                            statusSubtitle = formatStatus(st)
                        }
                        context.toast(successMsg)
                        if (refreshModelsAfter) {
                            fetchModels(force = true)
                        }
                    }
                    .onFailure { e ->
                        context.toast("Save failed: ${e.message}")
                    }
                isSaving = false
            }
        }

        LaunchedEffect(Unit) {
            loadServerState(showToast = false)
            chapterTranslationManager.refreshServerJobs()
        }

        val cfg = serverConfig
        val fallbackTextSummary = cfg?.textFallbackModels?.takeIf { it.isNotEmpty() }
            ?.mapIndexed { idx, id -> "${idx + 1}. $id" }
            ?.joinToString("  ->  ")
            ?: "None (tap to add fallback models)"
        val fallbackVisionSummary = cfg?.visionFallbackModels?.takeIf { it.isNotEmpty() }
            ?.mapIndexed { idx, id -> "${idx + 1}. $id" }
            ?.joinToString("  ->  ")
            ?: "None"
        val cooldownSummary = cfg?.cooldowns?.takeIf { it.isNotEmpty() }
            ?.joinToString("\n") { "${it.model}: retry in ${it.retryInSec}s (${it.reason.take(60)})" }

        return listOf(
            Preference.PreferenceGroup(
                title = "Jetson Server Status",
                preferenceItems = buildList {
                    val activeCurrent = activeJobs.values.firstOrNull { !it.queued } ?: activeJobs.values.firstOrNull()
                    val activeJobSubtitle = if (activeCurrent == null) {
                        "Idle (tidak ada proses translate berjalan)"
                    } else {
                        val queuedExtra = (activeJobs.size - 1).coerceAtLeast(0)
                        val progressText = if (activeCurrent.queued || activeCurrent.totalPages <= 0) {
                            "menyiapkan..."
                        } else {
                            "hal ${activeCurrent.completedPages}/${activeCurrent.totalPages}"
                        }
                        val phaseTag = when (activeCurrent.phase) {
                            eu.kanade.tachiyomi.data.translation.TranslationPhase.LOCAL_OCR -> "[OCR HP]"
                            eu.kanade.tachiyomi.data.translation.TranslationPhase.SERVER_QUEUED,
                            eu.kanade.tachiyomi.data.translation.TranslationPhase.SERVER_RUNNING,
                            -> "[Jetson]"
                            eu.kanade.tachiyomi.data.translation.TranslationPhase.LOCAL_TRANSLATING -> "[HP]"
                        }
                        val queueSuffix = if (queuedExtra > 0) " (+$queuedExtra antre)" else ""
                        "$phaseTag ${activeCurrent.mangaTitle} — ${activeCurrent.chapterName} " +
                            "($progressText)$queueSuffix • Tap to stop"
                    }
                    add(
                        Preference.PreferenceItem.TextPreference(
                            title = "Active translation",
                            subtitle = activeJobSubtitle,
                            onClick = if (activeCurrent != null) {
                                {
                                    chapterTranslationManager.cancelAll()
                                    context.toast("Stopped background translation")
                                }
                            } else {
                                null
                            },
                        ),
                    )
                    add(
                        Preference.PreferenceItem.TextPreference(
                            title = stringResource(MR.strings.pref_translate_status),
                            subtitle = statusSubtitle ?: "Tap to refresh status from Jetson",
                            onClick = { loadServerState(showToast = true) },
                        ),
                    )
                    if (cooldownSummary != null) {
                        add(
                            Preference.PreferenceItem.InfoPreference(
                                title = "Models temporarily in cooldown:\n$cooldownSummary",
                            ),
                        )
                    }
                    add(
                        Preference.PreferenceItem.TextPreference(
                            title = "Test active model",
                            subtitle = if (isTesting) {
                                "Sending live test prompt to Jetson / 9Router..."
                            } else {
                                "Verify active model & auto-fallback chain with a sample manga bubble"
                            },
                            onClick = if (isTesting) {
                                null
                            } else {
                                {
                                    if (!remotePreferences.isConfiguredAndEnabled()) {
                                        context.toast("Configure Remote NAS Storage first")
                                    } else {
                                        scope.launch {
                                            isTesting = true
                                            client.testTranslate(targetLang = translationPreferences.targetLang.get())
                                                .onSuccess { res ->
                                                    testResult = res
                                                    loadServerState(showToast = false)
                                                }
                                                .onFailure { e ->
                                                    context.toast("Test failed: ${e.message}")
                                                }
                                            isTesting = false
                                        }
                                    }
                                }
                            },
                        ),
                    )
                },
            ),
            Preference.PreferenceGroup(
                title = "AI Models & Auto-Fallback (Jetson)",
                preferenceItems = listOf(
                    Preference.PreferenceItem.TextPreference(
                        title = "Primary text model",
                        subtitle = cfg?.textModel?.ifBlank { "Not set" } ?: "Tap to choose from 9Router",
                        onClick = if (isSaving) {
                            null
                        } else {
                            {
                                fetchModels()
                                activeModelPicker = ModelPickerTarget.PRIMARY_TEXT
                            }
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Fallback text models",
                        subtitle = fallbackTextSummary,
                        onClick = if (isSaving) {
                            null
                        } else {
                            {
                                fetchModels()
                                activeFallbackTarget = FallbackListTarget.TEXT
                            }
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Primary vision model (optional)",
                        subtitle = cfg?.visionModel?.ifBlank { "Disabled (uses OCR + Text mode)" }
                            ?: "Disabled",
                        onClick = if (isSaving) {
                            null
                        } else {
                            {
                                fetchModels()
                                activeModelPicker = ModelPickerTarget.PRIMARY_VISION
                            }
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Fallback vision models",
                        subtitle = fallbackVisionSummary,
                        onClick = if (isSaving) {
                            null
                        } else {
                            {
                                fetchModels()
                                activeFallbackTarget = FallbackListTarget.VISION
                            }
                        },
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = "9Router Server Config (Jetson)",
                preferenceItems = listOf(
                    Preference.PreferenceItem.TextPreference(
                        title = "9Router base URL",
                        subtitle = cfg?.baseUrl?.ifBlank { "Not set" } ?: "Loading...",
                        onClick = if (isSaving) {
                            null
                        } else {
                            { showBaseUrlDialog = true }
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "9Router API key",
                        subtitle = when {
                            cfg == null -> "Loading..."
                            cfg.apiKeyConfigured -> "Configured (${cfg.apiKeyMasked}) • tap to replace"
                            else -> "Not set • tap to configure"
                        },
                        onClick = if (isSaving) {
                            null
                        } else {
                            { showApiKeyDialog = true }
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Request timeout",
                        subtitle = "${cfg?.timeoutSec ?: 90} seconds per model attempt",
                        onClick = if (isSaving) {
                            null
                        } else {
                            { showTimeoutDialog = true }
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Reset to server .env defaults",
                        subtitle = if (cfg?.usingOverride == true) {
                            "Custom remote config active on Jetson • tap to revert"
                        } else {
                            "Currently using Jetson systemd .env defaults"
                        },
                        onClick = if (isSaving) {
                            null
                        } else {
                            { showResetDialog = true }
                        },
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = "Reader & OCR (This Device)",
                preferenceItems = listOf(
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
        ).also {
            val pickerTarget = activeModelPicker
            if (pickerTarget != null) {
                val currentSelection = when (pickerTarget) {
                    ModelPickerTarget.PRIMARY_TEXT -> cfg?.textModel.orEmpty()
                    ModelPickerTarget.PRIMARY_VISION -> cfg?.visionModel.orEmpty()
                    ModelPickerTarget.ADD_TEXT_FALLBACK,
                    ModelPickerTarget.ADD_VISION_FALLBACK,
                    -> ""
                }
                val allowClear = pickerTarget == ModelPickerTarget.PRIMARY_VISION
                val title = when (pickerTarget) {
                    ModelPickerTarget.PRIMARY_TEXT -> "Choose primary text model"
                    ModelPickerTarget.PRIMARY_VISION -> "Choose primary vision model"
                    ModelPickerTarget.ADD_TEXT_FALLBACK -> "Add fallback text model"
                    ModelPickerTarget.ADD_VISION_FALLBACK -> "Add fallback vision model"
                }
                ModelPickerDialog(
                    title = title,
                    currentModel = currentSelection,
                    allowClear = allowClear,
                    models = availableModels,
                    isLoading = modelsLoading,
                    error = modelsError,
                    onRefresh = { fetchModels(force = true) },
                    onDismiss = { activeModelPicker = null },
                    onSelect = { chosen ->
                        activeModelPicker = null
                        when (pickerTarget) {
                            ModelPickerTarget.PRIMARY_TEXT -> updateConfig(
                                request = RemoteTranslateConfigUpdateRequest(textModel = chosen),
                                successMsg = "Primary text model set to $chosen",
                            )
                            ModelPickerTarget.PRIMARY_VISION -> updateConfig(
                                request = RemoteTranslateConfigUpdateRequest(visionModel = chosen),
                                successMsg = if (chosen.isBlank()) {
                                    "Vision model disabled"
                                } else {
                                    "Primary vision model set to $chosen"
                                },
                            )
                            ModelPickerTarget.ADD_TEXT_FALLBACK -> {
                                val updated = (cfg?.textFallbackModels.orEmpty() + chosen).distinct()
                                updateConfig(
                                    request = RemoteTranslateConfigUpdateRequest(textFallbackModels = updated),
                                    successMsg = "Added fallback: $chosen",
                                )
                            }
                            ModelPickerTarget.ADD_VISION_FALLBACK -> {
                                val updated = (cfg?.visionFallbackModels.orEmpty() + chosen).distinct()
                                updateConfig(
                                    request = RemoteTranslateConfigUpdateRequest(visionFallbackModels = updated),
                                    successMsg = "Added vision fallback: $chosen",
                                )
                            }
                        }
                    },
                )
            }

            val fbTarget = activeFallbackTarget
            if (fbTarget != null) {
                val initial = when (fbTarget) {
                    FallbackListTarget.TEXT -> cfg?.textFallbackModels.orEmpty()
                    FallbackListTarget.VISION -> cfg?.visionFallbackModels.orEmpty()
                }
                val title = if (fbTarget == FallbackListTarget.TEXT) {
                    "Fallback text models (priority order)"
                } else {
                    "Fallback vision models (priority order)"
                }
                FallbackModelsDialog(
                    title = title,
                    initialModels = initial,
                    onDismiss = { activeFallbackTarget = null },
                    onAddClick = {
                        activeFallbackTarget = null
                        fetchModels()
                        activeModelPicker = if (fbTarget == FallbackListTarget.TEXT) {
                            ModelPickerTarget.ADD_TEXT_FALLBACK
                        } else {
                            ModelPickerTarget.ADD_VISION_FALLBACK
                        }
                    },
                    onSave = { reordered ->
                        activeFallbackTarget = null
                        val req = if (fbTarget == FallbackListTarget.TEXT) {
                            RemoteTranslateConfigUpdateRequest(textFallbackModels = reordered)
                        } else {
                            RemoteTranslateConfigUpdateRequest(visionFallbackModels = reordered)
                        }
                        updateConfig(req, "Saved fallback priority (${reordered.size} models)")
                    },
                )
            }

            if (showBaseUrlDialog) {
                SingleTextEditDialog(
                    title = "9Router base URL",
                    label = "OpenAI-compatible base URL (e.g. http://100.104.112.122:20128/v1)",
                    initialValue = cfg?.baseUrl.orEmpty(),
                    onDismiss = { showBaseUrlDialog = false },
                    onConfirm = { newUrl ->
                        showBaseUrlDialog = false
                        updateConfig(
                            request = RemoteTranslateConfigUpdateRequest(baseUrl = newUrl.trim()),
                            successMsg = "Updated 9Router base URL on Jetson",
                            refreshModelsAfter = true,
                        )
                    },
                )
            }

            if (showApiKeyDialog) {
                SingleTextEditDialog(
                    title = "9Router API key",
                    label = "New API key (leave blank to keep current)",
                    initialValue = "",
                    isPassword = true,
                    onDismiss = { showApiKeyDialog = false },
                    onConfirm = { newKey ->
                        showApiKeyDialog = false
                        val trimmed = newKey.trim()
                        if (trimmed.isEmpty()) {
                            context.toast("Unchanged (kept existing API key)")
                        } else {
                            updateConfig(
                                request = RemoteTranslateConfigUpdateRequest(apiKey = trimmed),
                                successMsg = "Updated 9Router API key on Jetson",
                                refreshModelsAfter = true,
                            )
                        }
                    },
                )
            }

            if (showTimeoutDialog) {
                SingleTextEditDialog(
                    title = "Request timeout (seconds)",
                    label = "10 - 300 seconds per model attempt",
                    initialValue = (cfg?.timeoutSec ?: 90).toString(),
                    keyboardType = KeyboardType.Number,
                    onDismiss = { showTimeoutDialog = false },
                    onConfirm = { raw ->
                        val parsed = raw.trim().toIntOrNull()
                        if (parsed == null || parsed !in 10..300) {
                            context.toast("Enter a number between 10 and 300")
                        } else {
                            showTimeoutDialog = false
                            updateConfig(
                                request = RemoteTranslateConfigUpdateRequest(timeoutSec = parsed),
                                successMsg = "Timeout updated to ${parsed}s",
                            )
                        }
                    },
                )
            }

            if (showResetDialog) {
                AlertDialog(
                    onDismissRequest = { showResetDialog = false },
                    title = { Text("Reset translator config?") },
                    text = {
                        Text(
                            "This removes the remote config override on Jetson and reverts back to /etc/mihon-nas/config.env defaults.",
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                showResetDialog = false
                                scope.launch {
                                    isSaving = true
                                    client.resetTranslateConfig()
                                        .onSuccess { restored ->
                                            serverConfig = restored
                                            loadServerState(showToast = false)
                                            context.toast("Reverted to server .env defaults")
                                        }
                                        .onFailure { e ->
                                            context.toast("Reset failed: ${e.message}")
                                        }
                                    isSaving = false
                                }
                            },
                        ) {
                            Text("Reset")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showResetDialog = false }) {
                            Text("Cancel")
                        }
                    },
                )
            }

            val trTest = testResult
            if (trTest != null) {
                AlertDialog(
                    onDismissRequest = { testResult = null },
                    title = { Text(if (trTest.ok) "Translation Test Passed" else "Translation Test Failed") },
                    text = {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (trTest.ok) {
                                Text(
                                    text = "Model: ${trTest.modelUsed}" +
                                        if (trTest.fallbackUsed) " (fallback)" else " (primary)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = "Latency: ${trTest.latencyMs} ms",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Text(
                                    text = "Sample: ${trTest.sampleOriginal}  ->  ${trTest.sampleTranslated}",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            } else {
                                Text(
                                    text = trTest.error.ifBlank { "Unknown error" },
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (trTest.attempts.isNotEmpty()) {
                                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                Text(
                                    text = "Attempt chain:",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                                trTest.attempts.forEach { a ->
                                    val prefix = if (a.ok) "[OK]" else "[FAIL]"
                                    val detail = if (a.error.isNotBlank()) " — ${a.error.take(120)}" else ""
                                    Text(
                                        text = "$prefix ${a.model}$detail",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                    )
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { testResult = null }) {
                            Text("OK")
                        }
                    },
                )
            }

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

@Composable
private fun ModelPickerDialog(
    title: String,
    currentModel: String,
    allowClear: Boolean,
    models: List<RemoteTranslateModelInfo>,
    isLoading: Boolean,
    error: String?,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var customInput by remember { mutableStateOf(currentModel) }

    val filtered = remember(models, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            models
        } else {
            models.filter {
                it.id.contains(q, ignoreCase = true) || it.ownedBy.contains(q, ignoreCase = true)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = title,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(onClick = onRefresh, enabled = !isLoading) {
                    Icon(imageVector = MaterialSymbols.Rounded.Refresh, contentDescription = "Refresh")
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search 9Router models (${models.size})") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(8.dp))
                when {
                    isLoading -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 16.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.padding(horizontal = 6.dp))
                            Text("Loading models from 9Router...", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    error != null -> {
                        Text(
                            text = "Could not load /models: $error",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    filtered.isEmpty() -> {
                        Text(
                            text = "No matching models found.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 220.dp),
                        ) {
                            items(filtered, key = { it.id }) { m ->
                                val selected = m.id == currentModel
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelect(m.id) }
                                        .padding(vertical = 8.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = m.id,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (m.ownedBy.isNotBlank()) {
                                            Text(
                                                text = m.ownedBy,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    if (selected) {
                                        Icon(
                                            imageVector = MaterialSymbols.Rounded.Check,
                                            contentDescription = "Selected",
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = customInput,
                    onValueChange = { customInput = it },
                    label = { Text("Or enter custom model / combo ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSelect(customInput.trim()) },
                enabled = customInput.trim().isNotEmpty(),
            ) {
                Text("Use custom")
            }
        },
        dismissButton = {
            Row {
                if (allowClear) {
                    TextButton(onClick = { onSelect("") }) {
                        Text("Disable")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        },
    )
}

@Composable
private fun FallbackModelsDialog(
    title: String,
    initialModels: List<String>,
    onDismiss: () -> Unit,
    onAddClick: () -> Unit,
    onSave: (List<String>) -> Unit,
) {
    val draft = remember(initialModels) {
        mutableStateListOf<String>().apply { addAll(initialModels) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (draft.isEmpty()) {
                    Text(
                        text = "No fallback models configured yet. Add backup models from 9Router " +
                            "for automatic failover.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp),
                    ) {
                        itemsIndexed(draft) { index, modelId ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${index + 1}. $modelId",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                IconButton(
                                    onClick = {
                                        if (index > 0) {
                                            val item = draft.removeAt(index)
                                            draft.add(index - 1, item)
                                        }
                                    },
                                    enabled = index > 0,
                                ) {
                                    Icon(MaterialSymbols.Rounded.ArrowUpward, contentDescription = "Move up")
                                }
                                IconButton(
                                    onClick = {
                                        if (index < draft.lastIndex) {
                                            val item = draft.removeAt(index)
                                            draft.add(index + 1, item)
                                        }
                                    },
                                    enabled = index < draft.lastIndex,
                                ) {
                                    Icon(MaterialSymbols.Rounded.ArrowDownward, contentDescription = "Move down")
                                }
                                IconButton(onClick = { draft.removeAt(index) }) {
                                    Icon(MaterialSymbols.Rounded.Delete, contentDescription = "Remove")
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onAddClick,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(MaterialSymbols.Rounded.Add, contentDescription = null)
                    Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                    Text("Add fallback model")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(draft.toList()) }) {
                Text("Save order")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun SingleTextEditDialog(
    title: String,
    label: String,
    initialValue: String,
    isPassword: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember(initialValue) { mutableStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text(label) },
                singleLine = true,
                visualTransformation = if (isPassword) {
                    PasswordVisualTransformation()
                } else {
                    androidx.compose.ui.text.input.VisualTransformation.None
                },
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value) }) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
