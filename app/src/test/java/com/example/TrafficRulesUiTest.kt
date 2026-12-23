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
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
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
import com.example.ui.MinimalHome
import com.example.ui.TrafficRulesSheet
import com.example.ui.theme.LuxyVpnTheme
import java.util.Locale
import org.junit.Assert.assertEquals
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
    fun homeOffersOneCompactTrafficRulesAction() {
        var opens = 0
        compose.setContent {
            LuxyVpnTheme(MinimalTheme) {
                MinimalHome(ConnectionState.DISCONNECTED, 0, false, false, false, remember { SnackbarHostState() },
                    onConnect = {}, onTrafficRules = { opens++ })
            }
        }
        compose.onNodeWithText("Traffic Rules").performScrollTo().assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp).performClick()
        compose.onAllNodesWithText("Bypass LAN").assertCountEquals(0)
        compose.runOnIdle { assertEquals(1, opens) }
    }

    @Test
    fun editsShowPendingAndKeepTheAppliedPolicyVisibleUntilReconnect() {
        var settings by mutableStateOf(StabilitySettings(excludedAppPackages = setOf("com.example.app")))
        var active by mutableStateOf(EffectiveTrafficPolicy.resolve(settings, "de"))
        var reconnects = 0
        compose.setContent {
            LuxyVpnTheme(MinimalTheme) {
                Box(Modifier.fillMaxSize()) {
                    TrafficRulesSheet(
                        settings = settings,
                        telemetry = TunnelTelemetry(
                            connectionState = ConnectionState.CONNECTED, lockdownEnabled = true, trafficPolicy = active,
                            appliedExcludedAppCount = 1
                        ),
                        pendingReconnect = !active.matches(settings),
                        snackbar = remember { SnackbarHostState() },
                        onSelectMode = { settings = settings.copy(directRoutingMode = it) },
                        onBypassLan = { settings = settings.copy(bypassLan = it) },
                        onBlockAds = { settings = settings.copy(blockAds = it) },
                        onManageExclusions = {},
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
        list.performScrollToNode(hasText("App exclusions applied: 1"))
        compose.onNodeWithText("App exclusions applied: 1").assertIsDisplayed()
        compose.onNodeWithText("Android Lockdown is on and blocks excluded apps.").assertIsDisplayed()
        compose.onNodeWithText("Routing: Automatic").assertIsDisplayed()
        list.performScrollToNode(hasText("Reconnect"))
        compose.onNodeWithText("Reconnect").assertHeightIsAtLeast(48.dp).performClick()
        compose.onAllNodesWithText("Applies on next connection").assertCountEquals(0)
        list.performScrollToNode(hasText("Routing: Proxy Everything"))
        compose.onNodeWithText("Routing: Proxy Everything").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(DirectRoutingMode.PROXY_ALL, active.directRoutingMode)
            assertEquals(false, active.blockAds)
            assertEquals(1, reconnects)
        }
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
