package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upload blockers are cheaper to catch here than in a store console: a stale version code or a
 * non-semver name fails the build. `versionName` drives `versionCode` (major*10_000 + minor*100
 * + patch), so bumping one without the other is impossible.
 */
class ReleaseMetadataTest {

    @Test
    fun versionNameIsSemver() {
        assertTrue(
            "versionName must be a semver triple, was '${BuildConfig.VERSION_NAME}'",
            BuildConfig.VERSION_NAME.matches(Regex("^\\d+\\.\\d+\\.\\d+$"))
        )
    }

    @Test
    fun versionCodeMatchesTheNameAndExceedsTheLastPublishedBuild() {
        val (major, minor, patch) = BuildConfig.VERSION_NAME
            .split('.')
            .map { it.toIntOrNull() ?: -1 }
        assertTrue("versionName parts must parse, was '${BuildConfig.VERSION_NAME}'", minor >= 0 && patch >= 0)
        assertEquals(major * 10_000 + minor * 100 + patch, BuildConfig.VERSION_CODE)
        // v3.8.3 was published with code 30803. Keep this check valid for future version overrides.
        assertTrue("versionCode must exceed v3.8.3 (30803)", BuildConfig.VERSION_CODE > 30_803)
        assertTrue(
            "major*10_000 scheme requires a band of at least 100 per minor",
            minor in 0..99 && patch in 0..99
        )
    }

    @Test
    fun applicationIdIsFrozen() {
        assertEquals("com.aistudio.luxyvpn.kxmzpq", BuildConfig.APPLICATION_ID)
    }
}
