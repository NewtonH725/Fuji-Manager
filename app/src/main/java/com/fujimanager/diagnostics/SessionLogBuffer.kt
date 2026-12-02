package com.fujimanager.diagnostics

import android.util.Log
import androidx.compose.runtime.Immutable
import com.fujimanager.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Immutable
data class SessionLogEntry(
    val timestampMs: Long,
    val elapsedMs: Long,
    val category: String,
    val message: String,
    val formatted: String
)

/**
 * Ring buffer in memoria (max [maxEntries] = 300 righe) per diagnostica di sessione.
 *
 * La stampa su Logcat resta attiva solo in `BuildConfig.DEBUG` ([emitToLogcat]).
 */
class SessionLogBuffer(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val isDebugEnabled: Boolean = true,
    private val emitToLogcat: Boolean = BuildConfig.DEBUG,
    private val clockMillis: () -> Long = System::currentTimeMillis
) {
    private val lock = Any()
    private val deque = ArrayDeque<SessionLogEntry>(maxEntries.coerceAtLeast(1))
    private val startMs: Long = clockMillis()

    private val _entries = MutableStateFlow<List<SessionLogEntry>>(emptyList())
    val entries: StateFlow<List<SessionLogEntry>> = _entries.asStateFlow()

    fun log(category: String, message: String) {
        if (!isDebugEnabled) return

        val now = clockMillis()
        val elapsed = (now - startMs).coerceAtLeast(0L)
        val cleanCategory = category.trim().uppercase(Locale.ROOT).ifEmpty { "LOG" }
        val cleanMessage = message.replace('\n', ' ').replace('\r', ' ').trim()
        val timeText = TIME_FORMATTER.format(Instant.ofEpochMilli(now))
        val formatted = "$timeText (+${elapsed}ms) [$cleanCategory] $cleanMessage"

        val entry = SessionLogEntry(
            timestampMs = now,
            elapsedMs = elapsed,
            category = cleanCategory,
            message = cleanMessage,
            formatted = formatted
        )

        synchronized(lock) {
            val capacity = maxEntries.coerceAtLeast(1)
            while (deque.size >= capacity) {
                deque.removeFirst()
            }
            deque.addLast(entry)
            _entries.value = deque.toList()
        }

        if (emitToLogcat) {
            runCatching {
                Log.d(LOGCAT_TAG, "[$cleanCategory] $cleanMessage")
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            deque.clear()
            _entries.value = emptyList()
        }
    }

    fun exportText(): String = entries.value.joinToString(separator = "\n") { it.formatted }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 300
        private const val LOGCAT_TAG: String = "FujiManager"

        private val TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)
                .withZone(ZoneId.systemDefault())

        fun elapsedMsSince(startNs: Long): Long {
            if (startNs == 0L) return 0L
            return ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        }

        fun hexPreview(bytes: ByteArray?, maxBytes: Int = 8): String {
            if (bytes == null) return "<null>"
            if (bytes.isEmpty()) return "<empty>"
            val limit = maxBytes.coerceAtLeast(1)
            val shown = bytes.take(limit).joinToString(" ") { "%02X".format(it) }
            return if (bytes.size > limit) {
                "$shown … (${bytes.size}B)"
            } else {
                "$shown (${bytes.size}B)"
            }
        }

        fun maskedSecretPreview(bytes: ByteArray?): String {
            if (bytes == null) return "<null>"
            if (bytes.isEmpty()) return "<empty>"
            val head = bytes.take(2).joinToString(" ") { "%02X".format(it) }
            return "first2=[$head] (len=${bytes.size}, masked)"
        }
    }
}
