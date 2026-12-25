package com.example

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.example.core.ImportFailure
import com.example.core.ImportFailure.Message
import com.example.core.ProxyRejectionReason
import com.example.data.import.ImportSummary
import com.example.i18n.UiNotice
import com.example.i18n.UiText
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class MinimalNoticesTest {
    @Test fun partialImportLocalizesCountsAndNestedHttpStatus() {
        val notice = UiNotice.Import(ImportSummary(
            profiles = 12,
            failures = List(3) { Message("Subscription returned HTTP 503") },
            notes = listOf("Ignored imported directive")
        ))
        val translated = UiText.render(resourcesFor("fa"), notice)
        assertFalse(translated.any { it in '0'..'9' })
        assertTrue(translated.contains("۱۲"))
        assertTrue(translated.contains("۳"))
        assertTrue(translated.contains("۵۰۳"))
        assertTrue(translated.contains("HTTP"))
        assertEquals(
            "Imported 12 server(s). Rejected 3: Subscription returned HTTP 503. Ignored unsafe or app-managed configuration directives",
            UiText.render(resourcesFor("en"), notice)
        )
    }

    @Test fun multiSentenceFailureIsNotSplitIntoUntranslatedFragments() {
        val notice = UiNotice.Import(ImportSummary(
            failures = listOf(Message("Subscription request failed. Check your network and URL"))
        ))
        val translated = UiText.render(resourcesFor("fa"), notice)
        assertFalse(translated.contains("Subscription"))
        assertFalse(translated.contains("Check"))
        assertFalse(translated.any { it in '0'..'9' })
    }

    @Test fun eachLinkReasonUsesANonemptyLocalizedLabelAndOnlyTheLineNumber() {
        val en = resourcesFor("en")
        val fa = resourcesFor("fa")
        for (reason in ProxyRejectionReason.entries) {
            val failure = ImportFailure.Link(27, reason)
            val english = UiText.importFailure(en, failure)
            val persian = UiText.importFailure(fa, failure)
            assertTrue(english.startsWith("Line 27: "))
            assertTrue(persian.startsWith("خط ۲۷: "))
            assertTrue(persian.any { it in '\u0600'..'\u06ff' && it.isLetter() })
            assertFalse(english.substringAfter(": ").isBlank())
            assertFalse(persian.substringAfter(": ").isBlank())
            assertFalse(persian.substringAfter(": ") == english.substringAfter(": "))
            assertFalse(english.contains(reason.name))
        }
    }

    @Test fun backupExportReportsBothOmittedCountsInPersian() {
        val input = "Backup exported; skipped 2 configuration(s) and 1 subscription(s)"
        assertEquals(
            "نسخهٔ پشتیبان ذخیره شد؛ ۲ پیکربندی و ۱ اشتراک در آن قرار نگرفت",
            UiText.translate("fa", input)
        )
        assertEquals(input, UiText.translate("en", input))
    }

    @Test fun nonPublicSubscriptionDestinationIsLocalized() {
        assertEquals(
            "نشانی اشتراک باید به یک مقصد عمومی در اینترنت اشاره کند",
            UiText.translate("fa", "Subscription URL must use a public network destination")
        )
    }

    private fun resourcesFor(language: String): Context {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val configuration = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
        return app.createConfigurationContext(configuration)
    }
}
