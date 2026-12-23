package com.example.core

import com.example.data.local.ServerProfileEntity
import com.example.data.model.LogCategory
import com.example.data.model.LogLevel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class AppLogEntry(
    val sequence: Long,
    val timestampMs: Long,
    val level: LogLevel,
    val category: LogCategory,
    val message: String
)

/** A process-local, ordered console. Raw text is never published or used for persistence. */
internal class AppLogBuffer(private val activeProfile: () -> ServerProfileEntity? = { null }) {
    private val lock = Any()
    private val ring = ArrayDeque<AppLogEntry>(CAPACITY)
    private var sequence = 0L
    private val _entries = MutableStateFlow<List<AppLogEntry>>(emptyList())
    val entries = _entries.asStateFlow()

    fun record(
        level: LogLevel,
        category: LogCategory,
        message: String,
        timestampMs: Long = System.currentTimeMillis()
    ): AppLogEntry {
        val safeMessage = redact(message, activeProfile())
        return synchronized(lock) {
            if (ring.size == CAPACITY) ring.removeFirst()
            val entry = AppLogEntry(++sequence, timestampMs, level, category, safeMessage)
            ring.addLast(entry)
            _entries.value = ring.toList()
            entry
        }
    }

    fun clear() = synchronized(lock) {
        ring.clear()
        _entries.value = emptyList()
    }

    fun formatForExport(snapshot: List<AppLogEntry>, header: String): String {
        val profile = activeProfile()
        val date = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return buildString {
            appendLine(redact(header, profile))
            for (entry in snapshot) {
                append(date.format(Date(entry.timestampMs)))
                append(" [${entry.level.name}] [${entry.category.name}] ")
                appendLine(redact(entry.message, profile))
            }
        }.trimEnd()
    }

    private fun redact(message: String, profile: ServerProfileEntity?): String =
        SensitiveDataRedactor.redact(message, activeProfile = profile, redactProfileName = true)
            .replace(logControls, " ")
            .trim()
            .take(MAX_MESSAGE_LENGTH)

    companion object {
        const val CAPACITY = 250
        private const val MAX_MESSAGE_LENGTH = 1024
        // Persian uses ZWNJ within words. Strip line breaks and directional controls while
        // preserving script joiners.
        private val logControls = Regex("""(?:[\p{Cc}\p{Zl}\p{Zp}]|[\p{Cf}&&[^\u200c\u200d]])+""")
    }
}
