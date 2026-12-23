package com.example.ui

import android.app.Application
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.example.MinimalTheme
import com.example.core.AppLogBuffer
import com.example.core.DiagnosticMode
import com.example.core.DiagnosticResult
import com.example.core.DownloadSample
import com.example.core.ExitCountryVerifier
import com.example.data.local.ServerProfileEntity
import com.example.data.model.LogCategory
import com.example.data.model.LogLevel
import com.example.i18n.BidiText
import com.example.ui.theme.LuxyVpnTheme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h720dp", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeToolsUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun englishDiagnosticsReadinessProgressCancelAndRouteChange() {
        val state = mutableStateOf(DiagnosticsUiState())
        val vpnReady = mutableStateOf(false)
        render("en") {
            DiagnosticsContent(state.value, vpnReady.value, onRun = { state.value = DiagnosticsUiState(running = it) },
                onCancel = { state.value = DiagnosticsUiState(results = mapOf(DiagnosticMode.DIRECT to DiagnosticResult.Cancelled)) })
        }
        compose.onNodeWithText("Network Diagnostics").assertIsDisplayed()
        compose.onNodeWithText("Connect to a verified VPN first.").assertIsDisplayed()
        compose.onNodeWithText("Run VPN test").assertIsNotEnabled()
        compose.onNodeWithText("Run direct test").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("Testing…").assertIsDisplayed()
        compose.onNodeWithText("Cancel test").assertIsDisplayed()
        compose.onNodeWithText("Run VPN test").assertIsNotEnabled()
        compose.onNodeWithText("Cancel test").performClick()
        compose.onNodeWithText("Test cancelled").assertIsDisplayed()
        compose.runOnIdle {
            vpnReady.value = true
            state.value = DiagnosticsUiState(results = mapOf(DiagnosticMode.DIRECT to DiagnosticResult.RouteChanged))
        }
        compose.onNodeWithText("Route changed during test").assertIsDisplayed()
        compose.onNodeWithText("Run VPN test").assertIsEnabled()
        for (metric in listOf("Latency", "Exit IP", "Exit country", "Download speed")) {
            compose.onAllNodesWithText(metric).assertCountEquals(0)
        }
    }

    @Test fun persianDiagnosticsIsolateExitAndSampleMetricsAndDiscloseTheSampleSize() {
        val state = DiagnosticsUiState(results = mapOf(
            DiagnosticMode.DIRECT to DiagnosticResult.NoValidatedNetwork,
            DiagnosticMode.VPN to DiagnosticResult.Measured(
                latencyMs = 123L,
                exit = ExitCountryVerifier.ExitVerificationResult("198.51.100.27", "DE"),
                download = DownloadSample(500_000L, 500_000_000L)
            )
        ))
        render("fa") { DiagnosticsContent(state, vpnAvailable = true, onRun = {}, onCancel = {}) }
        val persian = Locale.forLanguageTag("fa")
        compose.onNodeWithText("عیب‌یابی شبکه").assertIsDisplayed()
        compose.onNodeWithText("شبکهٔ فیزیکی تأییدشده‌ای در دسترس نیست.").assertIsDisplayed()
        for ((key, value) in listOf(
            "تأخیر" to "${BidiText.isolateLtr("۱۲۳", persian)} میلی‌ثانیه",
            "آی‌پی خروجی" to BidiText.isolateLtr("198.51.100.27", persian),
            "کشور خروجی" to "آلمان",
            "سرعت دانلود" to BidiText.isolateLtr("۸.۰۰ Mbps", persian)
        )) {
            val label = compose.onNodeWithText(key).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val measured = compose.onNodeWithText(value).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("$value should be on the RTL trailing edge of $key", measured.right < label.left)
            assertEquals(label.center.y, measured.center.y, 1f)
        }
        compose.onAllNodesWithText("۵۰۰٬۰۰۰", substring = true).assertCountEquals(0)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("حداکثر ۸ ثانیه", substring = true))
        compose.onNodeWithText("تا ۱ مگابایت و حداکثر ۸ ثانیه", substring = true).assertIsDisplayed()
    }

    @Test fun englishLogFiltersCopiesRedactedTextAndClears() = exerciseLog("en")

    @Test fun persianLogFiltersCopiesRedactedTextAndClears() = exerciseLog("fa")

    private fun exerciseLog(language: String) {
        val fa = language == "fa"
        val profile = ServerProfileEntity(name = "Confidential plan")
        val buffer = AppLogBuffer { profile }
        buffer.record(LogLevel.WARN, LogCategory.CORE, "Core warning for ${profile.name} password=hide-me", 0L)
        buffer.record(LogLevel.INFO, LogCategory.TUNNEL, "VPN connected", 1L)
        render(language) {
            val entries by buffer.entries.collectAsState()
            LogConsoleContent(entries, buffer::formatForExport, onClear = { buffer.clear(); true })
        }
        val row = "Core warning for <redacted> password=<redacted>"
        val copy = if (fa) "کپی" else "Copy"
        val confirmation = if (fa) "گزارش بدون اطلاعات حساس کپی شد" else "Redacted log copied"
        val clear = if (fa) "پاک کردن" else "Clear"
        compose.onNodeWithText(if (fa) "گزارش رویدادها" else "Log Console").assertIsDisplayed()
        val firstChip = compose.onNodeWithText(if (fa) "همه" else "All").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val lastChip = compose.onNodeWithText(if (fa) "عیب‌یابی" else "Diagnostics")
            .performScrollTo().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(firstChip.top, lastChip.top, 1f)
        compose.onNode(hasText(if (fa) "هسته" else "Core") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText(if (fa) "هشدار · هسته" else "Warning · Core").assertIsDisplayed()
        compose.onAllNodesWithText("VPN connected", substring = true).assertCountEquals(0)
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(BidiText.isolateLtr(row, Locale.forLanguageTag(language))).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(TextDirection.Ltr, layouts.single().layoutInput.style.textDirection)
        assertEquals(TextAlign.Left, layouts.single().layoutInput.style.textAlign)
        compose.onNodeWithText(copy).performClick()
        compose.onNodeWithText(confirmation).assertIsDisplayed()
        compose.runOnIdle {
            val context = ApplicationProvider.getApplicationContext<Application>()
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            val clip = checkNotNull(clipboard.primaryClip)
            assertTrue(checkNotNull(clip.description.extras).getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
            val header = if (fa) "لاکسی‌نت — گزارش بدون اطلاعات حساس (زمان هماهنگ جهانی)" else "LuxyNet — redacted log (UTC)"
            assertEquals("$header\n1970-01-01T00:00:00.000Z [WARN] [CORE] $row", clip.getItemAt(0).text.toString())
        }
        compose.onNodeWithText(clear).performClick()
        compose.onNodeWithText(if (fa) "رویدادی برای نمایش نیست" else "No log entries").assertIsDisplayed()
        compose.onNodeWithText(copy).assertIsNotEnabled()
        compose.onNodeWithText(clear).assertIsNotEnabled()
        assertFalse(buffer.entries.value.any())
    }

    private fun render(language: String, content: @Composable () -> Unit) {
        compose.setContent {
            val config = Configuration(LocalConfiguration.current).apply { setLocale(Locale.forLanguageTag(language)) }
            val localized = LocalContext.current.createConfigurationContext(config)
            CompositionLocalProvider(
                LocalContext provides localized,
                LocalConfiguration provides config,
                LocalLayoutDirection provides if (language == "fa") LayoutDirection.Rtl else LayoutDirection.Ltr
            ) {
                LuxyVpnTheme(MinimalTheme, content = content)
            }
        }
    }
}
