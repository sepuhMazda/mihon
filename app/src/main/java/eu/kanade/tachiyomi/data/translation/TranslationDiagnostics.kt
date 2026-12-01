package eu.kanade.tachiyomi.data.translation

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.remote.RemoteStorageClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.RemoteStoragePreferences
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Persistent ring-buffer logger for the translation pipeline so issues can be inspected
 * directly inside Settings (and forwarded to Jetson journalctl) without needing ADB.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationDiagnostics(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    private val remoteStoragePreferences: RemoteStoragePreferences,
    private val remoteStorageClient: RemoteStorageClient,
) {

    private val lock = Any()
    private val entries = ArrayDeque<String>(MAX_LINES)
    private val logFile = File(context.cacheDir, "translation_diagnostics.log")
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    private val _logsText = MutableStateFlow("")
    val logsText: StateFlow<String> = _logsText.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            if (logFile.exists()) {
                val restored = runCatching { logFile.readLines().takeLast(MAX_LINES) }.getOrDefault(emptyList())
                synchronized(lock) {
                    entries.clear()
                    entries.addAll(restored)
                    _logsText.value = entries.joinToString("\n")
                }
            }
        }
    }

    fun info(tag: String, message: String, sendToServer: Boolean = false) {
        record("I", tag, message, sendToServer)
    }

    fun warn(tag: String, message: String, error: Throwable? = null, sendToServer: Boolean = true) {
        val full = if (error != null) {
            "$message (${error::class.java.simpleName}: ${error.message})"
        } else {
            message
        }
        logcat(LogPriority.WARN, error) { "[$tag] $full" }
        record("W", tag, full, sendToServer)
    }

    fun error(tag: String, message: String, error: Throwable? = null, sendToServer: Boolean = true) {
        val full = if (error != null) {
            val frames = error.stackTrace
                .take(4)
                .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            val stackPart = if (frames.isNotEmpty()) " [$frames]" else ""
            "$message (${error::class.java.simpleName}: ${error.message})$stackPart"
        } else {
            message
        }
        logcat(LogPriority.ERROR, error) { "[$tag] $full" }
        record("E", tag, full, sendToServer)
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            _logsText.value = ""
        }
        scope.launch(Dispatchers.IO) {
            runCatching { logFile.delete() }
        }
    }

    private fun record(level: String, tag: String, message: String, sendToServer: Boolean) {
        val line = synchronized(lock) {
            val stamp = timeFormat.format(Date())
            val formatted = "$stamp [$level/$tag] $message"
            if (entries.size >= MAX_LINES) {
                entries.removeFirst()
            }
            entries.addLast(formatted)
            val joined = entries.joinToString("\n")
            _logsText.value = joined
            formatted to joined
        }

        scope.launch(Dispatchers.IO) {
            runCatching { logFile.writeText(line.second) }
            if (sendToServer && remoteStoragePreferences.isConfiguredAndEnabled()) {
                remoteStorageClient.sendTranslationClientLog(level, "[$tag] $message")
            }
        }
    }

    companion object {
        private const val MAX_LINES = 100
    }
}
