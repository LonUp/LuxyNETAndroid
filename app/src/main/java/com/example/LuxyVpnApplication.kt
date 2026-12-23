package com.example

import android.app.Application
import com.example.core.CountryDetector
import com.example.core.DiagnosticMode
import com.example.core.DiagnosticResult
import com.example.core.ExitCountryVerifier
import com.example.core.GeoIpDatabase
import com.example.core.NetworkDiagnostics
import com.example.core.PhysicalDiagnosticRoutes
import com.example.core.ServerProbe
import com.example.core.SubscriptionFetcher
import com.example.core.SubscriptionRefreshScheduler
import com.example.core.XrayServerProbe
import com.example.data.import.ProfileImporter
import com.example.data.local.LuxyVpnDatabase
import com.example.data.local.SettingsDataStore
import com.example.data.model.LogCategory
import com.example.data.model.LogLevel
import com.example.data.repository.LuxyVpnRepository
import com.example.i18n.LocaleManager
import com.example.vpn.TunnelManager
import com.example.xraycore.XrayEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LuxyVpnApplication : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val database: LuxyVpnDatabase by lazy { LuxyVpnDatabase.getInstance(this) }
    val settingsDataStore: SettingsDataStore by lazy { SettingsDataStore(this) }
    private val restoredLanguage by lazy { MutableStateFlow(LocaleManager.currentTag(this)) }
    internal val appLanguage by lazy { restoredLanguage.asStateFlow() }
    val repository: LuxyVpnRepository by lazy {
        LuxyVpnRepository(database, settingsDataStore) { language ->
            withContext(Dispatchers.IO) {
                LocaleManager.persistTag(this@LuxyVpnApplication, language)
                restoredLanguage.value = language
            }
        }
    }
    val tunnelManager: TunnelManager by lazy { TunnelManager(this, repository) }
    internal val networkDiagnostics by lazy {
        NetworkDiagnostics(
            PhysicalDiagnosticRoutes(this)::capture,
            tunnelManager::verifiedDiagnosticRoute,
            ExitCountryVerifier(geoIpLookup = { ip -> GeoIpDatabase.getInstance(this)?.lookupCountry(ip) }),
            onResult = { mode, result ->
                val route = if (mode == DiagnosticMode.DIRECT) "Direct path" else "VPN tunnel"
                val status = when (result) {
                    is DiagnosticResult.Measured -> "reached the HTTPS endpoint"
                    DiagnosticResult.RouteChanged -> "stopped after a route change"
                    else -> "did not complete"
                }
                appScope.launch {
                    repository.logEvent(
                        if (result is DiagnosticResult.Measured) LogLevel.INFO else LogLevel.WARN,
                        LogCategory.DIAGNOSTICS, "$route diagnostic $status"
                    )
                }
            }
        )
    }
    val countryDetector: CountryDetector by lazy {
        CountryDetector(geoIpLookup = { addr -> GeoIpDatabase.getInstance(this)?.lookupCountry(addr) })
    }
    internal val subscriptionImporter by lazy {
        ProfileImporter(repository, countryDetector) { subscription, group ->
            SubscriptionFetcher.fetchSubscription(
                subscription.url, subscription.id, group, endpoint = tunnelManager.subscriptionEndpoint()
            )
        }
    }
    internal val serverProbe: ServerProbe by lazy {
        XrayServerProbe(
            context = this,
            isVpnActive = { tunnelManager.isTunnelActiveOrConnecting() },
            observe = tunnelManager::observeHealth
        )
    }

    override fun onCreate() {
        super.onCreate()
        XrayEngine.setLogger { status ->
            appScope.launch {
                val level = if (status.endsWith("failed") || status.endsWith("error")) LogLevel.WARN else LogLevel.INFO
                repository.logEvent(level, LogCategory.CORE, status)
            }
        }
        appScope.launch {
            runCatching { repository.ensureMigrated() }
            runCatching { repository.reconcilePendingRestore() }
            runCatching {
                SubscriptionRefreshScheduler.reconcile(this@LuxyVpnApplication, repository)
            }
        }
    }
}
