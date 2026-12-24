package com.example

import com.example.core.ImportFailure.Message
import com.example.core.ImportInput
import com.example.core.ImportTooLargeException
import com.example.core.ProxyUriParser
import com.example.data.import.LinkImporter
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportInputTest {
    @Test fun utf8LimitCountsBytesNotCharacters() {
        assertTrue(ImportInput.isWithinLimit("a".repeat(ImportInput.MAX_BYTES)))
        assertFalse(ImportInput.isWithinLimit("a".repeat(ImportInput.MAX_BYTES + 1)))
        assertFalse(ImportInput.isWithinLimit("\u20ac".repeat(ImportInput.MAX_BYTES / 3 + 1)))
        assertTrue(ImportInput.isWithinLimit("\ud83d\ude00".repeat(ImportInput.MAX_BYTES / 4)))
    }

    @Test fun streamRejectsOversizedBodiesInsteadOfReturningPartialText() {
        val source = ByteArrayInputStream(ByteArray(ImportInput.MAX_BYTES + 1))
        val error = assertThrows(ImportTooLargeException::class.java) { ImportInput.readText(source) }
        assertEquals(ImportInput.TOO_LARGE, error.message)
    }

    @Test fun clipboardImportRejectsWholeOversizedInputBeforeParsingAnyNodes() {
        val text = "socks://host.example:1080\n" + "x".repeat(ImportInput.MAX_BYTES)
        val result = LinkImporter.handleMany(text).single() as LinkImporter.Result.Unsupported
        assertEquals(Message(ImportInput.TOO_LARGE), result.failure)
    }

    @Test fun streamPreservesValidUtf8Text() {
        val text = "سرور \ud83c\udf0d\n{\"outbounds\":[]}"
        assertEquals(text, ImportInput.readText(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8))))
    }

    @Test fun rejectsDeepAndWideJsonEvenWhenItFitsUnderTheByteCap() {
        val nested = "{\"outbounds\":[],\"metadata\":" + "[".repeat(32) + "0" + "]".repeat(32) + "}"
        val wide = "{\"outbounds\":[],\"metadata\":[" + "0,".repeat(100_001) + "0]}"
        for ((json, reason) in listOf(
            nested to "Xray JSON is nested too deeply",
            wide to "Xray JSON contains too many entries"
        )) {
            assertTrue(ImportInput.isWithinLimit(json))
            val report = ProxyUriParser.parseBatchWithReport(json)
            assertTrue(report.nodes.isEmpty())
            assertEquals(listOf(Message(reason)), report.failures)
        }
    }

    @Test fun capsJsonNodesAndBulkUrlsBeforeReturningAnyImportResults() {
        val outbound = """{"protocol":"socks","settings":{"servers":[{"address":"test.example","port":1080}]}}"""
        val outbounds = List(ImportInput.MAX_NODES + 1) { outbound }.joinToString(",")
        val report = ProxyUriParser.parseBatchWithReport("""{"outbounds":[$outbounds]}""")
        assertTrue(report.nodes.isEmpty())
        assertEquals(listOf(Message(ImportInput.TOO_MANY_NODES)), report.failures)
        val urls = (0..ImportInput.MAX_SUBSCRIPTION_URLS).joinToString("\n") { "https://example.test/$it" }
        val result = LinkImporter.handleMany("socks://test.example:1080\n$urls").single() as LinkImporter.Result.Unsupported
        assertEquals(Message(ImportInput.TOO_MANY_URLS), result.failure)
    }
}
