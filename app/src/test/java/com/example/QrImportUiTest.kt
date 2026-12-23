package com.example

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.example.core.SubscriptionRefreshSchedule
import com.example.data.import.PreparedQrImport
import com.example.data.import.QrProviderConsent
import com.example.ui.QrCameraState
import com.example.ui.QrProviderDialog
import com.example.ui.QrScannerContent
import com.example.ui.theme.LuxyVpnTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w360dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QrImportUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun deniedCameraPermissionStillAllowsPickingFromGallery() {
        var picks = 0
        compose.setContent {
            LuxyVpnTheme(MinimalTheme) {
                QrScannerContent(
                    enabled = true, busy = false, cameraState = QrCameraState.PERMISSION_REQUIRED, error = null,
                    onClose = {}, onAllowCamera = {}, onPickPhoto = { picks++ }, onRetryScan = {},
                    preview = { error("Camera preview must stay unbound after denial") }
                )
            }
        }
        compose.onNodeWithText("Camera access is off. You can still import a QR image.").assertIsDisplayed()
        compose.onNodeWithText("Choose from gallery").assertIsEnabled().assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals(1, picks) }
    }

    @Test
    @Config(qualifiers = "fa-w360dp-h640dp")
    fun deviceWithoutCameraOffersGalleryAtLargePersianFont() {
        var picks = 0
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.8f)) {
                LuxyVpnTheme(MinimalTheme) {
                    QrScannerContent(
                        enabled = true, busy = false, cameraState = QrCameraState.UNAVAILABLE, error = null,
                        onClose = {}, onAllowCamera = { error("No camera permission prompt is needed") },
                        onPickPhoto = { picks++ }, onRetryScan = {}, preview = { error("No camera may be bound") }
                    )
                }
            }
        }
        compose.onNodeWithText("دوربین در دسترس نیست. تصویر کد QR را از گالری انتخاب کنید.").assertIsDisplayed()
        compose.onAllNodesWithText("اجازهٔ دسترسی به دوربین").assertCountEquals(0)
        compose.onNodeWithText("انتخاب از گالری").performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals(1, picks) }
    }

    @Test
    fun providerConsentShowsHostsAndCountsWithoutSavingTheNameDraftOrDisplayingSecrets() {
        val draft = PreparedQrImport.inspect(
            "https://alpha.example.test/private-path?token=secret-query\n" +
                "https://beta.example.test/feed\nsocks://fixture.example.test:1080"
        ) {}
        val consent = QrProviderConsent(draft)
        var submitted: Pair<List<String>, SubscriptionRefreshSchedule>? = null
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            LuxyVpnTheme(MinimalTheme) {
                ProviderDialogHost(consent) { names, schedule ->
                    submitted = names to schedule
                }
            }
        }
        compose.onNodeWithText("Review providers").performClick()
        compose.onNodeWithText("Subscription links detected: 2. Fetch from the providers below?").assertIsDisplayed()
        compose.onNodeWithText("Direct servers detected: 1.").assertIsDisplayed()
        compose.onNodeWithText("alpha.example.test").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("beta.example.test").performScrollTo().assertIsDisplayed()
        for (secret in listOf("private-path", "secret-query", "fixture.example.test")) {
            compose.onAllNodesWithText(secret, substring = true, useUnmergedTree = true).assertCountEquals(0)
        }
        assertNull(submitted)
        compose.onAllNodesWithText("Name (optional)")[0].performScrollTo().performTextInput("Work draft")
        restoration.emulateSavedInstanceStateRestore()
        compose.onAllNodesWithText("Work draft").assertCountEquals(0)
        compose.onNodeWithText("Fetch and import").assertIsDisplayed().performClick()
        assertEquals(listOf("", "") to SubscriptionRefreshSchedule.DEFAULT, submitted)
    }

    @Test
    fun dismissingProviderConsentDiscardsTheDraftWithoutSubmittingIt() {
        val consent = QrProviderConsent(PreparedQrImport.inspect("https://example.test/feed") {})
        compose.setContent {
            LuxyVpnTheme(MinimalTheme) {
                ProviderDialogHost(consent) { _, _ ->
                    error("Cancel must not submit the provider")
                }
            }
        }
        compose.onNodeWithText("Review providers").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onAllNodesWithText("Confirm subscription providers").assertCountEquals(0)
        compose.runOnIdle { assertNull(consent.take()) }
    }

    @Composable
    private fun ProviderDialogHost(
        consent: QrProviderConsent,
        onConfirm: (List<String>, SubscriptionRefreshSchedule) -> Unit
    ) {
        var showDialog by rememberSaveable { mutableStateOf(false) }
        // The scanner has a laid-out activity window behind its dialog. Reproduce that host
        // instead of mounting a separate dialog without activity content.
        Box(Modifier.fillMaxSize()) {
            TextButton(onClick = { showDialog = true }) { Text("Review providers") }
            if (showDialog) QrProviderDialog(consent, false, onDismiss = {
                consent.cancel()
                showDialog = false
            }, onConfirm = onConfirm)
        }
    }
}
