package com.example.vpn

import android.app.Application
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AppliedTunConfigurationTest {
    @Test
    fun alwaysExcludesSelfAndAppliesEveryOtherValidPackageEvenIfOneVanishes() {
        val calls = mutableListOf<String>()
        val applied = AppliedTunConfiguration.apply(
            1400, "self", linkedSetOf("self", "missing", "first", "vanished", "last"),
            packageUid = { if (it == "missing") throw PackageManager.NameNotFoundException(it) else it.length },
            addDisallowedApplication = {
                calls += it
                if (it == "vanished") throw PackageManager.NameNotFoundException(it)
            }
        )
        assertEquals(listOf("self", "first", "vanished", "last"), calls)
        assertEquals(mapOf("first" to 5, "last" to 4), applied.excludedApps)
    }

    @Test
    fun failedSelfExclusionIsNotSwallowed() {
        val failure = assertThrows(PackageManager.NameNotFoundException::class.java) {
            AppliedTunConfiguration.apply(1400, "self", setOf("other"),
                packageUid = { error("must stop before app lookups") },
                addDisallowedApplication = { throw PackageManager.NameNotFoundException(it) })
        }
        assertEquals("self", failure.message)
    }

    @Test
    fun reuseKeyTracksMtuAndActualPackageUidsRatherThanSavedRequests() {
        fun apply(mtu: Int, requested: Set<String>, uid: Int = 33) = AppliedTunConfiguration.apply(
            mtu, "self", requested,
            packageUid = { if (it == "missing") throw PackageManager.NameNotFoundException(it) else uid },
            addDisallowedApplication = {}
        )
        val used = apply(1400, setOf("installed", "missing"))
        assertEquals(used, apply(1400, setOf("installed")))
        assertNotEquals(used, apply(1350, setOf("installed")))
        assertNotEquals(used, apply(1400, setOf("other")))
        assertNotEquals(used, apply(1400, setOf("installed"), uid = 34))
        assertNotEquals(used, apply(1400, emptySet()))
    }
}
