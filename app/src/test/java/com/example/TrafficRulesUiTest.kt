package com.example

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.core.DirectRoutingMode
import com.example.core.EffectiveTrafficPolicy
import com.example.core.InstalledAppCatalog
import com.example.data.model.ConnectionState
import com.example.data.model.StabilitySettings
import com.example.data.model.TunnelTelemetry
import com.example.i18n.BidiText
import com.example.ui.AppExclusionsContent
import com.example.ui.HomeTool
import com.example.ui.HomeToolsMenu
import com.example.ui.MinimalHome
import com.example.ui.TrafficRulesSheet
import com.example.ui.theme.LuxyVpnTheme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w360dp-h640dp", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficRulesUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun homeOffersOneSettingsEntryAndThreeToolCards() {
        var opened: HomeTool? = null
        compose.setContent {
            var showMenu by remember { mutableStateOf(false) }
            LuxyVpnTheme(MinimalTheme) {
                MinimalHome(
                    ConnectionState.CONNECTED, 1, false, false, false, remember { SnackbarHostState() },
                    onConnect = {}, onSubscriptions = {}, onSettings = { showMenu = true },
                    telemetry = TunnelTelemetry(connectionState = ConnectionState.CONNECTED),
                    detailsExpanded = true
                )
                if (showMenu) {
                    HomeToolsMenu(onSelect = { opened = it; showMenu = false }, onDismiss = { showMenu = false })
                }
            }
        }
        val settings = compose.onNodeWithContentDescription("Settings & Tools")
            .assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        assertEquals(
            compose.onNodeWithText("Subscriptions").fetchSemanticsNode().boundsInRoot.center.y,
            settings.fetchSemanticsNode().boundsInRoot.center.y,
            1f
        )
        val tools = mapOf(
            "Traffic Rules" to HomeTool.TRAFFIC_RULES,
            "Network Diagnostics" to HomeTool.DIAGNOSTICS,
            "Log Console" to HomeTool.LOGS
        )
        (tools.keys + listOf("Tools", "Bypass LAN")).forEach { label ->
            compose.onAllNodesWithText(label).assertCountEquals(0)
        }
        for ((label, destination) in tools) {
            settings.performClick()
            compose.onNodeWithText("Settings & Tools").assertIsDisplayed()
            compose.onNodeWithText(label).assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
            compose.runOnIdle { assertEquals(destination, opened) }
        }
        compose.onAllNodesWithText("Bypass LAN").assertCountEquals(0)
    }

    @Test
    fun editsShowPendingWithoutApplyingUntilReconnect() {
        var settings by mutableStateOf(StabilitySettings(excludedAppPackages = setOf("com.example.app")))
        var active by mutableStateOf(EffectiveTrafficPolicy.resolve(settings, "de"))
        var reconnects = 0
        var opensExclusions = 0
        compose.setContent {
            LuxyVpnTheme(MinimalTheme) {
                Box(Modifier.fillMaxSize()) {
                    TrafficRulesSheet(
                        settings = settings,
                        canReconnect = true,
                        pendingReconnect = !active.matches(settings),
                        snackbar = remember { SnackbarHostState() },
                        onSelectMode = { settings = settings.copy(directRoutingMode = it) },
                        onBypassLan = { settings = settings.copy(bypassLan = it) },
                        onBlockAds = { settings = settings.copy(blockAds = it) },
                        onManageExclusions = { opensExclusions++ },
                        onReconnect = { reconnects++; active = EffectiveTrafficPolicy.resolve(settings, "de") },
                        onDismiss = {}
                    )
                }
            }
        }
        compose.onNodeWithText("Automatic").assertIsSelected()
        compose.onNodeWithText("Proxy Everything").assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText("Proxy Everything").assertIsSelected()
        compose.onNodeWithText("Applies on next connection").assertIsDisplayed()
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Block ads"))
        compose.onNodeWithText("Block ads").assertIsOn().performClick().assertIsOff()
        list.performScrollToNode(hasText("Lockdown blocks excluded apps."))
        compose.onNodeWithText("Lockdown blocks excluded apps.").assertIsDisplayed()
        compose.onNodeWithText("Excluded apps").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            .assertTextContains("1").performClick()
        compose.onAllNodesWithText("Active traffic rules").assertCountEquals(0)
        compose.onAllNodesWithText("Routing:", substring = true).assertCountEquals(0)
        compose.runOnIdle {
            assertEquals(1, opensExclusions)
            assertEquals(DirectRoutingMode.AUTOMATIC, active.directRoutingMode)
            assertEquals(true, active.blockAds)
            assertEquals(0, reconnects)
        }
        list.performScrollToNode(hasText("Reconnect"))
        compose.onNodeWithText("Reconnect").assertHeightIsAtLeast(48.dp).performClick()
        compose.onAllNodesWithText("Applies on next connection").assertCountEquals(0)
        list.performScrollToNode(hasText("Proxy Everything"))
        compose.onNodeWithText("Proxy Everything").assertIsSelected()
        compose.runOnIdle {
            assertEquals(DirectRoutingMode.PROXY_ALL, active.directRoutingMode)
            assertEquals(false, active.blockAds)
            assertEquals(1, reconnects)
        }
    }

    @Test
    @Config(qualifiers = "fa-ldrtl-w360dp-h640dp")
    fun persianRoutingSubtitlesFitOnTheirOwnLineBelowTheTitle() {
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LuxyVpnTheme(MinimalTheme) {
                    Box(Modifier.fillMaxSize()) {
                        TrafficRulesSheet(
                            settings = StabilitySettings(),
                            canReconnect = false,
                            pendingReconnect = false,
                            snackbar = remember { SnackbarHostState() },
                            onSelectMode = {}, onBypassLan = {}, onBlockAds = {},
                            onManageExclusions = {}, onReconnect = {}, onDismiss = {}
                        )
                    }
                }
            }
        }
        for ((title, subtitle) in listOf(
            "خودکار" to "مسیر مستقیم بر اساس منطقه",
            "ایران مستقیم" to "ترافیک ایران بدون پراکسی",
            "همه از طریق پراکسی" to "بدون مسیر مستقیم داخلی"
        )) {
            val titleBounds = compose.onNodeWithText(title, useUnmergedTree = true)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val layouts = mutableListOf<TextLayoutResult>()
            val subtitleBounds = compose.onNodeWithText(subtitle, useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                .fetchSemanticsNode().boundsInRoot
            assertTrue("$subtitle should be below its title", subtitleBounds.top >= titleBounds.bottom)
            assertEquals(titleBounds.right, subtitleBounds.right, 1f)
            assertEquals(1, layouts.single().lineCount)
            assertTrue("$subtitle must fit without ellipsis", !layouts.single().isLineEllipsized(0))
        }
        compose.onAllNodesWithText("در اتصال بعدی اعمال می‌شود").assertCountEquals(0)
    }

    @Test
    @Config(qualifiers = "fa-ldrtl-w360dp-h640dp")
    fun rtlSearchCanRemoveAnUninstalledAppAndClearSelectionsOutsideTheFilter() {
        val missing = "com.example.removed2"
        val excludedSystem = "com.example.system3"
        var excluded by mutableStateOf(setOf(missing, excludedSystem))
        val loaded = Result.success(listOf(
            InstalledAppCatalog.App(excludedSystem, "تنظیمات", isSystem = true),
            InstalledAppCatalog.App("com.example.user", "پیام‌رسان")
        ))
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 1.6f),
                LocalLayoutDirection provides LayoutDirection.Rtl
            ) {
                LuxyVpnTheme(MinimalTheme) {
                    AppExclusionsContent(
                        loaded = loaded, excluded = excluded, pendingReconnect = false, canReconnect = false,
                        snackbar = remember { SnackbarHostState() }, loadIcon = { _, _ -> null },
                        onChange = { name, checked -> excluded = if (checked) excluded + name else excluded - name },
                        onClear = { excluded = emptySet() },
                        onReconnect = {}, onBack = {}
                    )
                }
            }
        }
        compose.onNodeWithText("استثناهای انتخاب‌شده: ۲").assertIsDisplayed()
        compose.onNodeWithText("نمایش برنامه‌های سیستمی").assertIsOff()
        val search = compose.onNodeWithText("جست‌وجوی برنامه یا نام بسته")
        search.performTextInput("removed2")
        val packageLabel = BidiText.isolateLtr(missing, Locale.forLanguageTag("fa"))
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText(packageLabel))
        compose.onNodeWithText("نصب نشده").assertIsDisplayed().assertIsOn().assertHeightIsAtLeast(48.dp).performClick()
        compose.onAllNodesWithText(packageLabel).assertCountEquals(0)
        list.performScrollToNode(hasText("پاک کردن همه"))
        compose.onNodeWithText("استثناهای انتخاب‌شده: ۱").assertIsDisplayed()
        compose.onNodeWithText("پاک کردن همه").assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText("استثناهای انتخاب‌شده: ۰").assertIsDisplayed()
        search.performTextClearance()
        compose.onAllNodesWithText("تنظیمات").assertCountEquals(0)
        compose.onNodeWithText("نمایش برنامه‌های سیستمی").performClick().assertIsOn()
        list.performScrollToNode(hasText("تنظیمات"))
        compose.onNodeWithText("تنظیمات").assertIsDisplayed().assertIsOff()
        compose.runOnIdle { assertEquals(emptySet<String>(), excluded) }
    }
}
