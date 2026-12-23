package com.example

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.lifecycle.ViewModelProvider
import com.example.data.local.ServerProfileEntity
import com.example.data.model.ConnectionState
import com.example.ui.LuxyVpnViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectPermissionPreflightTest {
    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var viewModel: LuxyVpnViewModel
    private lateinit var app: LuxyVpnApplication
    private val profile = ServerProfileEntity(
        id = "preflight", name = "Preflight", protocol = "VLESS", address = "vpn.example", port = 443,
        uuidOrPassword = "11111111-2222-3333-4444-555555555555", security = "TLS", isPinned = true
    )
    private val activity get() = controller.get()
    private val tunnel get() = app.tunnelManager

    @Before
    fun setUp() = runBlocking {
        // Start the activity-result callbacks without a rendered Compose window.
        controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        viewModel = ViewModelProvider(activity)[LuxyVpnViewModel::class.java]
        app = viewModel.getApplication()
        assertSame(tunnel.telemetry, viewModel.telemetry)
        tunnel.disconnectAndAwait("permission test setup")
        app.repository.saveProfile(profile)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        awaitPhase("Connect readiness") {
            viewModel.profiles.value.any { it.id == profile.id } &&
                viewModel.connectionSources.value.any { it.isEnabledForConnection } &&
                viewModel.eligibleProfiles.value.any { it.id == profile.id }
        }
    }

    @After
    fun tearDown() = runBlocking {
        controller.pause().stop().destroy()
        tunnel.disconnectAndAwait("permission test cleanup")
        app.repository.deleteProfile(profile.id)
        ShadowVpnService.setPrepareResult(null)
        shadowOf(app).clearStartedServices()
    }

    @Test
    fun alreadyGrantedVpnConsentPromptsForNotificationsAndDenialStillConnects() = runBlocking {
        requestConnect(vpnConsent = null)
        val requestCode = notificationRequest()
        val before = assertConnectIsWaitingForPermission()

        notificationResult(requestCode, PackageManager.PERMISSION_DENIED)
        awaitAttemptAfter(before)
    }

    @Test
    fun newVpnConsentPromptsForNotificationsBeforeStarting() = runBlocking {
        requestConnect(vpnConsent = Intent("test.vpn.consent"))
        grantVpnConsent()
        val requestCode = notificationRequest()
        val before = assertConnectIsWaitingForPermission()

        notificationResult(requestCode, PackageManager.PERMISSION_GRANTED)
        awaitAttemptAfter(before)
    }

    @Test
    fun lateNotificationResultDoesNotCancelAnExistingConnectionAttempt() = runBlocking {
        requestConnect(vpnConsent = Intent("test.vpn.consent"))
        grantVpnConsent()
        val requestCode = notificationRequest()
        val before = assertConnectIsWaitingForPermission()
        tunnel.connectCandidates(listOf(profile))
        awaitAttemptAfter(before)
        val attempt = tunnel.currentAttemptId()

        notificationResult(requestCode, PackageManager.PERMISSION_DENIED)
        ShadowLooper.idleMainLooper()
        assertEquals(ConnectionState.CONNECTING, viewModel.telemetry.value.connectionState)
        assertEquals(attempt, tunnel.currentAttemptId())
        assertFalse(viewModel.isSelectingFastestServer.value)
    }

    private fun requestConnect(vpnConsent: Intent?) {
        ShadowVpnService.setPrepareResult(vpnConsent)
        ReflectionHelpers.callInstanceMethod<Void?>(activity, "requestConnection")
    }

    private fun grantVpnConsent() {
        val shadow = shadowOf(activity)
        val request = requireNotNull(shadow.nextStartedActivityForResult)
        assertEquals("test.vpn.consent", request.intent.action)
        assertNull(shadow.lastRequestedPermission)
        ShadowVpnService.setPrepareResult(null)
        assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, null))
    }

    private fun notificationRequest(): Int {
        val shadow = shadowOf(activity)
        val request = requireNotNull(shadow.lastRequestedPermission)
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
        assertEquals(request.requestCode, requireNotNull(shadow.nextStartedActivityForResult).requestCode)
        return request.requestCode
    }

    private fun notificationResult(requestCode: Int, decision: Int) {
        val result = Intent()
            .putExtra(RequestMultiplePermissions.EXTRA_PERMISSIONS, arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            .putExtra(RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS, intArrayOf(decision))
        assertTrue(activity.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, result))
    }

    private fun assertConnectIsWaitingForPermission(): Long {
        assertEquals(ConnectionState.DISCONNECTED, viewModel.telemetry.value.connectionState)
        assertFalse(viewModel.isSelectingFastestServer.value)
        return tunnel.currentAttemptId()
    }

    private suspend fun awaitAttemptAfter(previous: Long) {
        awaitPhase("New attempt after $previous") {
            val status = viewModel.telemetry.value
            status.connectionState == ConnectionState.CONNECTING && status.activeNode?.id == profile.id &&
                tunnel.currentAttemptId() > previous
        }
    }

    private suspend fun awaitPhase(phase: String, condition: () -> Boolean) {
        val reached = withTimeoutOrNull(5_000) {
            ShadowLooper.idleMainLooper()
            while (!condition()) {
                delay(10)
                ShadowLooper.idleMainLooper()
            }
            true
        }
        assertEquals("$phase; state=${viewModel.telemetry.value.connectionState}, notice=${viewModel.uiNotice.value}", true, reached)
    }
}
