package com.example.vpn

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.StringRes
import com.example.LuxyVpnApplication
import com.example.MainActivity
import com.example.R
import com.example.core.AutomaticServerSelector.SelectionPlan
import com.example.core.ConnectionTarget
import com.example.core.ConnectionTargetResolver
import com.example.data.model.ConnectionState
import com.example.i18n.LocaleManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class LuxyVpnTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listening: Job? = null
    private var clicking: Job? = null

    override fun onTileAdded() = requestRefresh(this)

    override fun onStartListening() {
        super.onStartListening()
        val app = application as? LuxyVpnApplication ?: return
        val manager = app.tunnelManager
        listening?.cancel()
        listening = scope.launch {
            val repository = app.repository
            manager.telemetry.map { it.connectionState }.distinctUntilChanged().collectLatest { state ->
                if (state == ConnectionState.DISCONNECTED || state == ConnectionState.ERROR) {
                    combine(
                        repository.profilesFlow, repository.subscriptionsFlow, repository.settingsFlow
                    ) { profiles, subscriptions, settings ->
                        val plan = ConnectionTargetResolver.resolve(
                            ConnectionTarget.from(settings), profiles, subscriptions, settings
                        )
                        plan is SelectionPlan.Candidates && plan.ordered.isNotEmpty()
                    }.flowOn(Dispatchers.Default).catch { emit(true) }.distinctUntilChanged().collect {
                        render(tilePresentation(state, hasServers = it))
                    }
                } else {
                    render(tilePresentation(state, hasServers = true))
                }
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val manager = (application as? LuxyVpnApplication)?.tunnelManager ?: return
        if (clicking?.isActive == true) return
        clicking = scope.launch {
            handleTileClick(
                state = manager.telemetry.value.connectionState,
                disconnect = manager::disconnect,
                connect = manager::connectFromQuickSettings,
                openApp = { if (isLocked) unlockAndRun(::openApp) else openApp() }
            )
        }
    }

    private fun render(presentation: TilePresentation) {
        val tile = qsTile ?: return
        val resources = LocaleManager.wrap(this, updateDefault = false).resources
        tile.state = presentation.state
        tile.label = resources.getString(presentation.label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = resources.getString(presentation.subtitle)
        }
        tile.updateTile()
    }

    // This lint check uses targetSdk without inspecting the runtime guard below. The PendingIntent
    // overload does not exist on API 24–33.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun openApp() {
        if (scope.coroutineContext[Job]?.isActive != true) return
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            startActivityAndCollapse(pending)
        } else {
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        internal fun requestRefresh(context: Context) {
            runCatching { requestListeningState(context, ComponentName(context, LuxyVpnTileService::class.java)) }
        }
    }
}

internal const val QUICK_SETTINGS_DISCONNECT = "Disconnected from Quick Settings"

internal data class TilePresentation(
    val state: Int,
    @StringRes val subtitle: Int,
    @StringRes val label: Int = R.string.tile_label
)

/** Deliberately takes only the state and a Boolean: no profile/exit data enters tile text. */
internal fun tilePresentation(state: ConnectionState, hasServers: Boolean): TilePresentation = when (state) {
    ConnectionState.CONNECTED -> TilePresentation(Tile.STATE_ACTIVE, R.string.minimal_connected)
    ConnectionState.CONNECTING -> TilePresentation(Tile.STATE_ACTIVE, R.string.details_status_connecting)
    ConnectionState.RECONNECTING -> TilePresentation(Tile.STATE_ACTIVE, R.string.details_status_reconnecting)
    ConnectionState.FAILOVER -> TilePresentation(Tile.STATE_ACTIVE, R.string.details_status_failover)
    ConnectionState.DISCONNECTING -> TilePresentation(Tile.STATE_ACTIVE, R.string.details_status_disconnecting)
    ConnectionState.DISCONNECTED, ConnectionState.ERROR -> TilePresentation(
        Tile.STATE_INACTIVE, if (hasServers) R.string.tile_disconnected else R.string.sub_status_no_servers
    )
}

internal suspend fun handleTileClick(
    state: ConnectionState,
    disconnect: (String) -> Unit,
    connect: suspend () -> Boolean,
    openApp: () -> Unit
) {
    when (state) {
        ConnectionState.CONNECTED, ConnectionState.CONNECTING,
        ConnectionState.RECONNECTING, ConnectionState.FAILOVER -> disconnect(QUICK_SETTINGS_DISCONNECT)
        ConnectionState.DISCONNECTING -> Unit
        ConnectionState.DISCONNECTED, ConnectionState.ERROR -> {
            val started = try {
                connect()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!started) openApp()
        }
    }
}
