package com.example.vpn

import android.content.pm.PackageManager

/** Reuse depends on what the builder accepted, including UIDs that can change after reinstall. */
internal data class AppliedTunConfiguration(
    val mtu: Int,
    val excludedApps: Map<String, Int>
) {
    companion object {
        fun apply(
            mtu: Int,
            ownPackage: String,
            requested: Set<String>,
            packageUid: (String) -> Int,
            addDisallowedApplication: (String) -> Unit
        ): AppliedTunConfiguration {
            // Failure to exclude LuxyNet itself is fatal: its control traffic must stay outside the TUN.
            addDisallowedApplication(ownPackage)
            val applied = buildMap {
                for (app in requested) {
                    if (app == ownPackage) continue
                    try {
                        val uid = packageUid(app)
                        addDisallowedApplication(app)
                        put(app, uid)
                    } catch (_: PackageManager.NameNotFoundException) {
                        // Keep the user's saved choice so a missing app can be removed or reinstalled.
                    }
                }
            }
            return AppliedTunConfiguration(mtu, applied)
        }
    }
}
