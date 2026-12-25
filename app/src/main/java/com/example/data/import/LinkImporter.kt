package com.example.data.import

import com.example.core.ImportFailure
import com.example.core.ImportFailure.Message
import com.example.core.ImportInput
import com.example.core.ProxyUriParser
import com.example.core.RawXrayJsonSanitizer
import com.example.core.SubscriptionInputException
import com.example.core.SubscriptionInputFailure
import com.example.core.SubscriptionUrlPolicy
import com.example.data.local.ServerProfileEntity
import com.example.data.model.ProxyProtocol
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Recognizes only formats the stable Xray client actually imports. */
object LinkImporter {
    val supportedSchemes = listOf("http", "https", "vless", "vmess", "trojan", "ss", "socks", "socks5")
    val compilableProtocols = setOf(
        ProxyProtocol.VLESS, ProxyProtocol.VMESS, ProxyProtocol.TROJAN,
        ProxyProtocol.SHADOWSOCKS, ProxyProtocol.SOCKS
    )

    sealed interface Result {
        data class Nodes(
            val nodes: List<ServerProfileEntity>,
            val failures: List<ImportFailure> = emptyList(),
            val notes: List<String> = emptyList()
        ) : Result
        data class Subscription(val url: String, val name: String = "") : Result
        data class Unsupported(
            val failure: ImportFailure,
            val subscriptionFailure: SubscriptionInputFailure? = null
        ) : Result
    }

    fun isCompilable(protocol: ProxyProtocol): Boolean = protocol in compilableProtocols

    fun handle(rawInput: String?, groupName: String = "Imported", checkCancelled: () -> Unit = {}): Result {
        val raw = rawInput.orEmpty()
        if (!ImportInput.isWithinLimit(raw)) return tooLarge()
        val trimmed = ImportInput.trimEntry(raw)
        if (trimmed.isEmpty()) return Result.Unsupported(Message("Nothing to import"))
        return handleSubscription(trimmed) ?: handleBatch(raw, groupName, checkCancelled)
    }

    private fun handleSubscription(input: String): Result? {
        if (!input.startsWith("http://", true) && !input.startsWith("https://", true)) return null
        return try {
            Result.Subscription(SubscriptionUrlPolicy.validateInput(input).toString())
        } catch (failure: SubscriptionInputException) {
            Result.Unsupported(Message(failure.reason.message), failure.reason)
        }
    }

    private fun handleBatch(
        raw: String, groupName: String, checkCancelled: () -> Unit, sourceLine: Int? = null
    ): Result {
        val report = ProxyUriParser.parseBatchWithReport(raw, groupName = groupName, checkCancelled = checkCancelled)
        val failures = if (sourceLine == null) report.failures else report.failures.map { failure ->
            if (failure is ImportFailure.Link) failure.copy(lineNumber = sourceLine) else failure
        }
        if (report.nodes.isEmpty()) {
            return Result.Unsupported(failures.firstOrNull()
                ?: Message("No supported stable Xray servers found; Clash and sing-box are not supported"))
        }
        return Result.Nodes(
            report.nodes,
            failures,
            report.strippedDirectives.map { "Ignored imported directive: $it" }
        )
    }

    fun handleMany(text: String?, groupName: String = "Imported", checkCancelled: () -> Unit = {}): List<Result> {
        val raw = text.orEmpty()
        if (!ImportInput.isWithinLimit(raw)) return listOf(tooLarge())
        val expanded = ProxyUriParser.expandLinkList(raw)
        if (!ImportInput.isWithinLimit(expanded)) return listOf(tooLarge())
        if (RawXrayJsonSanitizer.looksLikeJsonConfig(ImportInput.trimEntry(expanded))) {
            return listOf(handleBatch(expanded, groupName, checkCancelled))
        }
        val results = ArrayList<Result>()
        val urls = HashSet<String>()
        var nodeCount = 0
        for ((index, indexedEntry) in ImportInput.entries(expanded).withIndex()) {
            checkCancelled()
            if (index >= ImportInput.MAX_NODES) return listOf(Result.Unsupported(Message(ImportInput.TOO_MANY_NODES)))
            val (sourceIndex, entry) = indexedEntry
            val parsed = handleSubscription(entry) ?: handleBatch(entry, groupName, checkCancelled, sourceIndex + 1)
            if (parsed is Result.Nodes) {
                nodeCount += parsed.nodes.size
                if (nodeCount > ImportInput.MAX_NODES) {
                    return listOf(Result.Unsupported(Message(ImportInput.TOO_MANY_NODES)))
                }
            }
            if (parsed is Result.Subscription) {
                val normalized = parsed.url.toHttpUrlOrNull()!!.newBuilder().fragment(null).build().toString()
                if (!urls.add(normalized)) continue
                if (urls.size > ImportInput.MAX_SUBSCRIPTION_URLS) {
                    return listOf(Result.Unsupported(Message(ImportInput.TOO_MANY_URLS)))
                }
            }
            results += parsed
        }
        return results
    }

    private fun tooLarge() = Result.Unsupported(Message(ImportInput.TOO_LARGE), SubscriptionInputFailure.TOO_LARGE)
}

/** Result reported only after imports have finished persisting. */
data class ImportSummary(
    val profiles: Int = 0,
    val duplicates: Int = 0,
    val invalid: Int = 0,
    val subscriptions: Int = 0,
    val failures: List<ImportFailure> = emptyList(),
    val notes: List<String> = emptyList(),
    val subscriptionFailure: SubscriptionInputFailure? = null
)
