package com.example.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** A single UTF-8 ceiling for clipboard text, files, subscription bodies and decoded lists. */
object ImportInput {
    const val MAX_BYTES = 8 * 1024 * 1024
    const val TOO_LARGE = "Import exceeds the 8 MiB size limit"
    const val MAX_NODES = 4096
    const val TOO_MANY_NODES = "Import contains too many server entries"
    const val MAX_SUBSCRIPTION_URLS = 8
    const val TOO_MANY_URLS = "Import contains too many subscription URLs"
    private const val MAX_JSON_DEPTH = 32

    internal fun trimEntry(text: String): String =
        text.trim { it.isWhitespace() || it.category == CharCategory.FORMAT }

    /** Keep physical line indices before removing blank lines and comments. */
    internal fun entries(text: String): Sequence<IndexedValue<String>> =
        text.lineSequence().map(::trimEntry).withIndex()
            .filter { (_, line) -> line.isNotEmpty() && !line.startsWith("#") && !line.startsWith("//") }

    fun isWithinLimit(text: String): Boolean {
        if (text.length <= MAX_BYTES / 3) return true
        if (text.length > MAX_BYTES) return false
        var bytes = 0
        var index = 0
        while (index < text.length) {
            val char = text[index++]
            bytes += when {
                char.code < 0x80 -> 1
                char.code < 0x800 -> 2
                char.isHighSurrogate() && index < text.length && text[index].isLowSurrogate() -> {
                    index++
                    4
                }
                else -> 3
            }
            if (bytes > MAX_BYTES) return false
        }
        return true
    }

    /** Bound recursion and fan-out before invoking the platform's recursive JSON parser. */
    internal fun checkJsonStructure(
        text: String,
        label: String,
        maxSeparators: Int = 100_000,
        checkCancelled: () -> Unit = {}
    ) {
        val scope = CharArray(MAX_JSON_DEPTH)
        var depth = 0
        var separators = 0
        var quote = '\u0000'
        var escaped = false
        var previous = '\u0000'
        for (index in text.indices) {
            if (index % 4096 == 0) checkCancelled()
            val char = text[index]
            if (quote != '\u0000') {
                if (escaped) escaped = false
                else if (char == '\\') escaped = true
                else if (char == quote) {
                    quote = '\u0000'
                    previous = char
                }
                continue
            }
            when (char) {
                '"', '\'' -> {
                    // JSONTokener can otherwise consume a quote as part of a bare token.
                    require(previous == '{' || previous == '[' || previous == ',' || previous == ':')
                    quote = char
                }
                '{', '[' -> {
                    if (depth == scope.size) throw ImportStructureLimit("$label is nested too deeply")
                    scope[depth++] = if (char == '{') '}' else ']'
                }
                '}', ']' -> require(depth > 0 && scope[--depth] == char)
                ',', ':' -> if (++separators > maxSeparators) {
                    throw ImportStructureLimit("$label contains too many entries")
                }
                // Disallow lenient JSONTokener comments and alternate separators.
                '/', '#', '\\', ';', '=', '\u0000' -> throw IllegalArgumentException("Invalid $label")
            }
            if (char > ' ') previous = char
        }
        require(depth == 0 && quote == '\u0000')
    }

    fun readText(input: InputStream): String {
        val bytes = ByteArrayOutputStream(16 * 1024)
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_BYTES) throw ImportTooLargeException()
            bytes.write(buffer, 0, count)
        }
        return bytes.toString(Charsets.UTF_8.name())
    }
}

class ImportTooLargeException : IOException(ImportInput.TOO_LARGE)
internal class ImportStructureLimit(message: String) : IllegalArgumentException(message)
