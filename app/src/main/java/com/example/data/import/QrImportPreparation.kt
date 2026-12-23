package com.example.data.import

import com.example.core.QrCodeDecoder
import com.example.core.SubscriptionInputException
import com.example.core.SubscriptionUrlPolicy
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.atomic.AtomicReference

internal sealed interface QrImportResult {
    data class Finished(val summary: ImportSummary) : QrImportResult
    data class Rejected(val message: String) : QrImportResult
}

/**
 * The UI receives only host labels and counts. The parsed input is held once, in memory, and is
 * released on cancel or confirm. The default toString never contains provider URLs or node data.
 */
internal class QrProviderConsent(draft: PreparedQrImport) : QrImportResult {
    val hosts = draft.hosts
    val directServerCount = draft.directServerCount
    val rejectedCount = draft.rejectedCount
    private val pending = AtomicReference<PreparedQrImport?>(draft)

    fun cancel() { pending.set(null) }
    internal fun take(): PreparedQrImport? = pending.getAndSet(null)
}

internal class PreparedQrImport private constructor(
    internal val entries: List<LinkImporter.Result>,
    val hosts: List<String>,
    val directServerCount: Int,
    val rejectedCount: Int
) {
    companion object {
        fun inspect(payload: String, checkCancelled: () -> Unit): PreparedQrImport {
            QrCodeDecoder.requireValidPayload(payload)
            val hosts = mutableListOf<String>()
            var nodes = 0
            var rejected = 0
            val entries = LinkImporter.handleMany(payload, checkCancelled = checkCancelled).map { entry ->
                when (entry) {
                    is LinkImporter.Result.Subscription -> {
                        val normalized = SubscriptionUrlPolicy.normalizeInput(entry.url)
                        hosts += normalized.toHttpUrl().host
                        entry.copy(url = normalized)
                    }
                    is LinkImporter.Result.Nodes -> {
                        nodes += entry.nodes.size
                        rejected += entry.failures.size
                        entry
                    }
                    is LinkImporter.Result.Unsupported -> {
                        // Reject a QR with any invalid provider URL before asking for consent.
                        entry.subscriptionFailure?.let { throw SubscriptionInputException(it) }
                        rejected++
                        entry
                    }
                }
            }
            return PreparedQrImport(entries, hosts.toList(), nodes, rejected)
        }
    }
}
