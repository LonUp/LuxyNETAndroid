package com.example.core

import com.example.data.local.ServerProfileEntity

/** Removes credentials and subscription material before diagnostic text is retained or displayed. */
object SensitiveDataRedactor {
    private const val REDACTED = "<redacted>"

    private val uuidPattern = Regex(
        "(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b"
    )
    private val bearerPattern = Regex("(?i)\\bBearer\\s+([A-Za-z0-9._~+/-]+=*)")
    private val basicAuthPattern = Regex("(?i)\\bBasic\\s+([A-Za-z0-9+/]+=*)")
    private val keyValueSecretPattern = Regex(
        """(?i)["']?(?:uuid|password|passwd|pass|user|username|user[_-]?id|client[_-]?id|auth|token|access[_-]?token|refresh[_-]?token|subscription[_-]?(?:token|url)|private[ _-]?key(?:[_-]?base64)?|secret[_-]?key|public[_-]?key|short[_-]?id|secret|credential|authorization)["']?\s*[:=]\s*("(?:\\.|[^"\\]++)*+(?:"|$)|'(?:\\.|[^'\\]++)*+(?:'|$)|[^"'&,\s}\]]+)"""
    )
    private val uriPattern = Regex("""(?i)\b[a-z][a-z0-9+.-]*://([^\s/?#]+(?:[/?#][^\s]*)?)""")
    private val bareSubscriptionPathPattern = Regex(
        "(?i)(/(?:sub|subscription|subscribe|token)(?:/|=)[^\\s?#&]*)"
    )
    private val secretValuePatterns = listOf(bearerPattern, basicAuthPattern, keyValueSecretPattern, uriPattern, bareSubscriptionPathPattern)

    fun redact(
        text: String,
        activeProfile: ServerProfileEntity? = null,
        extraSecrets: Collection<String> = emptyList(),
        redactProfileName: Boolean = false
    ): String {
        if (text.isEmpty()) return text
        val profileSecrets = activeProfile?.let { profile ->
            listOf(
                profile.uuidOrPassword,
                profile.publicKey,
                profile.shortId,
                profile.address,
                profile.sni,
                profile.hostHeader,
                profile.path,
                profile.serviceName,
                profile.rawUri,
                profile.echConfigList,
                profile.mldsa65Verify,
                profile.finalMask,
                if (profile.isLocked && profile.address.isNotBlank()) "${profile.address}:${profile.port}" else ""
            )
        }.orEmpty()
        // Match against the original text so a URL/UUID inside a profile name cannot hide the
        // name from redaction, and a profile name matching a credential label cannot mask it.
        val ranges = buildList {
            for (pattern in secretValuePatterns) {
                pattern.findAll(text).forEach { add(checkNotNull(it.groups[1]).range) }
            }
            uuidPattern.findAll(text).forEach { add(it.range) }
            if (redactProfileName && activeProfile != null) {
                val shortPassword = activeProfile.uuidOrPassword.trim()
                if (shortPassword.length in 1..2) {
                    val token = Regex("""(?<![\p{L}\p{N}])${Regex.escape(shortPassword)}(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
                    token.findAll(text).forEach { add(it.range) }
                }
            }
            val name = activeProfile?.name.orEmpty().trim().takeIf { redactProfileName && it.isNotEmpty() }
            val literals = (profileSecrets + extraSecrets).map(String::trim).filter { it.length >= 3 }
            for (secret in (literals + listOfNotNull(name, REDACTED)).distinct()) {
                var match = text.indexOf(secret, ignoreCase = true)
                while (match >= 0) {
                    add(match until match + secret.length)
                    match = text.indexOf(secret, startIndex = match + 1, ignoreCase = true)
                }
            }
        }.sortedBy { it.first }
        if (ranges.isEmpty()) return text

        return buildString {
            var copied = 0
            var start = ranges.first().first
            var end = start
            for (range in ranges) {
                if (range.first > end) {
                    append(text, copied, start)
                    append(REDACTED)
                    copied = end
                    start = range.first
                }
                end = maxOf(end, range.last + 1)
            }
            append(text, copied, start)
            append(REDACTED)
            append(text, end, text.length)
        }
    }
}
