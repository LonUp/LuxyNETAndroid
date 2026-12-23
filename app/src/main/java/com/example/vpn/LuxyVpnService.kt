package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.example.LuxyVpnApplication
import com.example.MainActivity
import com.example.R
import com.example.core.SensitiveDataRedactor
import com.example.core.VpnMode
import com.example.data.model.ConnectionState
import com.example.i18n.LocaleManager
import com.example.xraycore.BuiltInNetworkDefaults
import com.example.xraycore.LuxyVpnCore
import com.example.xraycore.VpnSocketProtector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the TUN device and the native core lifetime.
 *
 * Order matters: the core is started only after `Builder.establish()` returns a descriptor,
 * because the Xray `tun` inbound consumes that fd. On stop the core is stopped first, then
 * the descriptor is closed — closing it first would make the core read from a dead fd.
 */
class LuxyVpnService : VpnService() {

    private class TunInterface(val fd: ParcelFileDescriptor, val configuration: AppliedTunConfiguration)

    private var tunInterface: TunInterface? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tunAttempt = 0L
    private var drainingFd: Deferred<Unit>? = null
    @Volatile private var lastStartAttempt = 0L
    @Volatile private var lastStartId = 0
    @Volatile private var destroyed = false
    private val notificationLock = Any()
    private var notificationState: ConnectionState? = null
    private var pendingAlwaysOnStart: AlwaysOnStart? = null

    private class AlwaysOnStart(val idleState: ConnectionState)

    private val tunnelManager: TunnelManager?
        get() = (application as? LuxyVpnApplication)?.tunnelManager

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleManager.wrap(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        tunnelManager?.onServiceCreated(this)
        VpnSocketProtector.attach(this)
        createNotificationChannel()
        serviceScope.launch(Dispatchers.Main) {
            val manager = tunnelManager ?: return@launch
            manager.telemetry.map { it.connectionState }.distinctUntilChanged().collect {
                updateForegroundNotification(manager)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val action = intent?.action
        when (action) {
            ACTION_STOP -> {
                val command = intent ?: return START_NOT_STICKY
                val cutoff = command.getLongExtra(EXTRA_ATTEMPT_ID, -1L)
                if (cutoff < 0L) return START_NOT_STICKY
                requestStop(cutoff, startId)
            }
            ACTION_START -> {
                val command = intent ?: return START_NOT_STICKY
                val attempt = command.getLongExtra(EXTRA_ATTEMPT_ID, -1L)
                lastStartAttempt = maxOf(lastStartAttempt, attempt)
                startForegroundNotification(tunnelManager)
                serviceScope.launch {
                    lifecycleMutex.withLock {
                        val manager = tunnelManager
                        if (destroyed) {
                            stopSelf(startId)
                            return@withLock
                        }
                        if (manager?.isCurrentAttempt(attempt) != true) {
                            if (tunAttempt == 0L || manager?.isCurrentAttempt(tunAttempt) != true) {
                                stopSelf(startId)
                            }
                            return@withLock
                        }
                        startTunnel(attempt, manager)
                    }
                }
            }
            VpnService.SERVICE_INTERFACE, null -> {
                val manager = tunnelManager
                if (manager == null) {
                    stopSelf(startId)
                } else {
                    startForegroundNotification(manager, alwaysOn = true)
                }
            }
            else -> stopSelf(startId)
        }
        return if (action == null || action == VpnService.SERVICE_INTERFACE) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        cleanupScope.launch {
            lifecycleMutex.withLock {
                val attempt = maxOf(lastStartAttempt, tunAttempt)
                val closed = closeTunnel(attempt)
                clearNotification()
                tunnelManager?.onServiceDestroyed(attempt, closed, this@LuxyVpnService)
                VpnSocketProtector.detach(this@LuxyVpnService)
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onRevoke() {
        tunnelManager?.disconnect("VPN permission revoked by system")
        super.onRevoke()
    }

    internal fun requestStop(cutoff: Long, startId: Int = lastStartId) {
        cleanupScope.launch {
            lifecycleMutex.withLock {
                val closed = closeTunnel(cutoff)
                if (lastStartAttempt <= cutoff && stopSelfResult(startId)) clearNotification()
                tunnelManager?.onServiceStopped(cutoff, closed)
                if (!closed) drainingFd?.invokeOnCompletion { failure ->
                    if (failure == null) tunnelManager?.onServiceStopped(cutoff, true)
                }
            }
        }
    }

    private suspend fun startTunnel(attempt: Long, manager: TunnelManager) {
        if (!awaitDrainingFd()) {
            manager.onTunnelFailed(attempt, "Previous VPN core did not finish stopping")
            return
        }
        if (tunAttempt > 0L) {
            val stopped = manager.stopCore(tunAttempt)
            if (!awaitNativeStop(stopped)) {
                releaseTunWhenStopped(stopped)
                manager.onTunnelFailed(attempt, "Previous VPN core did not finish stopping")
                return
            }
            tunAttempt = 0L
        }
        if (destroyed) return
        val spec = manager.tunSpec(attempt) ?: return
        val tun = obtainTunInterface(spec)
        if (tun == null) {
            manager.onTunnelFailed(attempt, "Unable to establish the VPN interface")
            return
        }
        tunAttempt = attempt
        manager.attachTun(attempt, tun.fd.fd)
            .onSuccess {
                if (!destroyed && manager.isCurrentAttempt(attempt)) {
                    manager.onTunnelEstablished(attempt, tun.configuration.excludedApps.size, ::readVpnMode)
                } else {
                    closeTunnel(attempt)
                }
            }
            .onFailure { failure ->
                val safeMessage = SensitiveDataRedactor.redact(
                    failure.message ?: failure.cause?.message ?: "The VPN core could not start this server",
                    activeProfile = manager.telemetry.value.activeNode
                )
                closeTunnel(attempt)
                manager.onTunnelFailed(attempt, safeMessage)
            }
    }


    @Suppress("DEPRECATION") // getPackageUid(String, Int) is available on API 24.
    private fun obtainTunInterface(spec: LuxyVpnCore.TunSpec): TunInterface? {
        try {
            val builder = Builder()
                .setSession("LuxyVPN")
                .setMtu(spec.mtu)
                .addAddress("10.89.0.1", 24)
                .addAddress("fd89::1", 64)
                .addDnsServer(BuiltInNetworkDefaults.VPN_DNS)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
            val applied = AppliedTunConfiguration.apply(
                mtu = spec.mtu,
                ownPackage = packageName,
                requested = spec.policy.excludedAppPackages,
                packageUid = { packageManager.getPackageUid(it, 0) },
                addDisallowedApplication = { builder.addDisallowedApplication(it) }
            )
            val previous = tunInterface
            if (previous?.configuration == applied) return previous
            // Android can replace the TUN in place. Keep the old descriptor until establish
            // succeeds; its native owner has already acknowledged stop.
            val fd = builder.establish() ?: return null
            return TunInterface(fd, applied).also {
                tunInterface = it
                previous?.let { old -> closeTunFd(old.fd) }
            }
        } catch (_: Exception) {
            return null
        }
    }

    private fun readVpnMode(): VpnMode? =
        if (destroyed || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) null
        else VpnMode(isAlwaysOn(), isLockdownEnabled())

    private suspend fun closeTunnel(throughAttempt: Long): Boolean {
        if (tunAttempt > throughAttempt) return true
        val stopped = tunAttempt.takeIf { it > 0L }?.let { tunnelManager?.stopCore(it) }
        releaseTunWhenStopped(stopped)
        return awaitDrainingFd()
    }

    private fun releaseTunWhenStopped(nativeStop: Deferred<Unit>?) {
        val fd = tunInterface?.fd ?: return
        tunInterface = null
        tunAttempt = 0L
        // The cleanup scope outlives onDestroy. A stalled JNI call never causes early FD close.
        drainingFd = closeTunAfterNativeStop(cleanupScope, nativeStop) { closeTunFd(fd) }
    }

    private fun closeTunFd(fd: ParcelFileDescriptor) {
        runCatching { fd.close() }
    }

    private suspend fun awaitDrainingFd(): Boolean {
        val closed = drainingFd?.let { awaitNativeStop(it) } ?: true
        if (closed) drainingFd = null
        return closed
    }

    private fun clearNotification() {
        synchronized(notificationLock) {
            notificationState = null
            pendingAlwaysOnStart = null
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }


    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                notificationChannelId(),
                getString(R.string.vpn_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun startForegroundNotification(manager: TunnelManager?, alwaysOn: Boolean = false) =
        synchronized(notificationLock) {
            val state = manager?.telemetry?.value?.connectionState ?: ConnectionState.CONNECTING
            val pending = if (alwaysOn && (state == ConnectionState.DISCONNECTED || state == ConnectionState.ERROR)) {
                AlwaysOnStart(state)
            } else {
                null
            }
            pendingAlwaysOnStart = pending
            val initialState = if (pending != null) ConnectionState.CONNECTING else state
            startForeground(NOTIFICATION_ID, buildNotification(initialState))
            notificationState = initialState

            if (pending != null && manager != null) {
                val startup = manager.onAlwaysOnStart()
                if (startup == null) {
                    pendingAlwaysOnStart = null
                } else {
                    // Reconcile on completion even if startup ends in the same idle state.
                    startup.invokeOnCompletion {
                        synchronized(notificationLock) {
                            if (pendingAlwaysOnStart === pending) {
                                pendingAlwaysOnStart = null
                                updateForegroundNotification(manager)
                            }
                        }
                    }
                }
            }
            updateForegroundNotification(manager)
        }

    private fun updateForegroundNotification(manager: TunnelManager?) {
        synchronized(notificationLock) {
            val state = manager?.telemetry?.value?.connectionState ?: return
            if (notificationState == null || destroyed || pendingAlwaysOnStart?.idleState == state) return
            pendingAlwaysOnStart = null
            if (notificationState == state) return
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotification(state))
            notificationState = state
        }
    }

    private fun notificationChannelId(): String =
        "${CHANNEL_ID_PREFIX}_${LocaleManager.currentTag(this)}"

    internal fun buildNotification(state: ConnectionState): Notification {
        val contentText = when (state) {
            ConnectionState.CONNECTED -> R.string.minimal_connected
            ConnectionState.CONNECTING -> R.string.details_status_connecting
            ConnectionState.DISCONNECTING -> R.string.details_status_disconnecting
            ConnectionState.RECONNECTING -> R.string.details_status_reconnecting
            ConnectionState.FAILOVER -> R.string.details_status_failover
            ConnectionState.ERROR -> R.string.details_status_error
            ConnectionState.DISCONNECTED -> R.string.minimal_disconnected
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, notificationChannelId())
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(contentText))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    companion object {
        const val ACTION_START = "com.example.vpn.START"
        const val ACTION_STOP = "com.example.vpn.STOP"
        const val EXTRA_ATTEMPT_ID = "extra_attempt_id"
        private const val CHANNEL_ID_PREFIX = "luxyvpn_tunnel_channel"
        private const val NOTIFICATION_ID = 10808
        private val lifecycleMutex = Mutex()
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/** Returns the FD-close acknowledgment; the caller can wait without owning the cleanup lifetime. */
internal fun closeTunAfterNativeStop(
    cleanupScope: CoroutineScope,
    nativeStop: Deferred<Unit>?,
    closeFd: () -> Unit
): Deferred<Unit> = cleanupScope.async(start = CoroutineStart.UNDISPATCHED) {
    nativeStop?.await()
    closeFd()
}

internal suspend fun awaitNativeStop(stopped: Deferred<Unit>): Boolean =
    withTimeoutOrNull(3_000L) { stopped.await(); true } ?: false
