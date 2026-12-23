package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.GeoIpDatabase
import com.example.xraycore.CoreRoutingAssets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Properties

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CoreRoutingAssetsTest {
    @Test
    fun packagedDatabasesSurviveFirstStartReuseAndInterruptedExtraction() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manifest = Properties().apply {
            context.assets.open("routing-assets.properties").use { load(it) }
        }
        val directory = CoreRoutingAssets.directory(context)
        fun verify() {
            for (name in listOf("geoip", "geosite")) {
                val file = File(directory, "$name.dat")
                val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                    .joinToString("") { "%02x".format(it) }
                assertEquals(manifest.getProperty("$name.sha256"), hash)
            }
        }
        verify()
        val geoip = File(directory, "geoip.dat")
        assertTrue(geoip.setLastModified(1234000L))
        assertEquals(directory, CoreRoutingAssets.directory(context))
        assertEquals("Cached extraction must not rewrite the database", 1234000L, geoip.lastModified())
        val length = geoip.length()
        RandomAccessFile(geoip, "rw").use { file ->
            val first = file.readUnsignedByte()
            file.seek(0)
            file.writeByte(first xor 1)
        }
        assertEquals("Corruption must not change the file length", length, geoip.length())
        File(directory, "geoip.tmp").writeText("interrupted previous extraction")
        CoreRoutingAssets.directory(context)
        verify()
        assertTrue("No partial asset remains", !File(directory, "geoip.tmp").exists())
        val stale = File(context.filesDir, "xray-routing-0000000000000000-0000000000000000").apply {
            mkdirs()
            File(this, "geoip.dat").writeText("stale")
        }
        assertTrue(stale.exists())
        CoreRoutingAssets.directory(context)
        assertTrue("Stale routing asset directories must be pruned", !stale.exists())
    }

    @Test
    @Config(application = android.app.Application::class)
    fun corruptGeoIpGenerationIsRebuiltBeforeEitherIpFamilyIsUsed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val original = GeoIpDatabase.loadOrBuildFromAssets(context)
        val index = context.filesDir.listFiles()!!.single { it.name.startsWith("geoip-index-") }
        val originalLength = index.length()
        for (offset in listOf(0L, 4L, 12L, originalLength - 5)) {
            RandomAccessFile(index, "rw").use { file ->
                file.seek(offset)
                val value = file.readUnsignedByte()
                file.seek(offset)
                file.writeByte(value xor 1)
            }
            assertEquals(originalLength, index.length())
            val healed = GeoIpDatabase.loadOrBuildFromAssets(context)
            assertEquals(original.entryCounts(), healed.entryCounts())
            assertEquals("IR", healed.lookupCountry("5.160.0.1"))
            assertEquals("CA", healed.lookupCountry("2001:4860:4860::8888"))
            assertEquals(listOf(index), context.filesDir.listFiles()!!.filter { it.name.startsWith("geoip-index-") })
        }
    }
}
