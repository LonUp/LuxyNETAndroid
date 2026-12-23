package com.example

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.test.core.app.ApplicationProvider
import com.example.core.InstalledAppCatalog
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class InstalledAppCatalogTest {
    @Test
    fun queriesLaunchersDeduplicatesActivitiesAndRetainsOnlySavedNonLauncherApps() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val pm = shadowOf(context.packageManager)
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        fun install(name: String, label: String, hasLauncher: Boolean, flags: Int = 0) {
            val info = ApplicationInfo().apply {
                packageName = name
                nonLocalizedLabel = label
                this.flags = flags
                enabled = true
            }
            pm.installPackage(PackageInfo().apply { packageName = name; applicationInfo = info })
            if (hasLauncher) for (component in listOf("First", "Second")) {
                val activity = ActivityInfo().apply {
                    applicationInfo = info
                    packageName = info.packageName
                    this.name = "${info.packageName}.$component"
                    enabled = true
                    exported = true
                }
                pm.addActivityIfNotPresent(ComponentName(activity.packageName, activity.name))
                pm.addResolveInfoForIntentNoDefaults(launcher, ResolveInfo().apply { activityInfo = activity })
            }
        }
        install("com.example.launcher", "Launcher app", true)
        install("com.example.system", "System app", true, ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)
        install("com.example.hidden", "Unlisted background app", false)
        install("com.example.saved", "Saved background app", false)
        install(context.packageName, "LuxyNet", true)
        pm.setApplicationIcon("com.example.launcher", ColorDrawable(Color.BLUE))

        val catalog = InstalledAppCatalog(context)
        val installed = catalog.load(setOf("com.example.saved", "com.example.missing", context.packageName))
        assertEquals(3, installed.size)
        assertEquals(
            setOf("com.example.launcher", "com.example.system", "com.example.saved"),
            installed.map { it.packageName }.toSet()
        )
        assertEquals("Launcher app", installed.single { it.packageName == "com.example.launcher" }.label)
        assertTrue(installed.single { it.packageName == "com.example.system" }.isSystem)
        val firstIcon = checkNotNull(catalog.icon("com.example.launcher", 36))
        assertEquals(36, firstIcon.width)
        assertEquals(36, firstIcon.height)
        assertSame(firstIcon, catalog.icon("com.example.launcher", 36))
        assertNull(catalog.icon("com.example.missing", 36))
    }

    @Test
    fun excludedFirstLocaleSortPackageSearchAndSystemFilterPreserveMissingSelections() {
        val z = InstalledAppCatalog.App("com.example.z", "Zebra")
        val umlaut = InstalledAppCatalog.App("com.example.a", "Äpple")
        val system = InstalledAppCatalog.App("com.example.system", "Android Settings", isSystem = true)
        val installed = listOf(z, umlaut, system)
        val missing = "com.example.removed"
        fun visible(excluded: Set<String>, query: String = "", showSystem: Boolean = false, locale: Locale = Locale.ENGLISH) =
            InstalledAppCatalog.visibleApps(installed, excluded, query, showSystem, locale)

        assertEquals(listOf(umlaut, z), visible(emptySet()))
        assertEquals(listOf(z, umlaut), visible(emptySet(), locale = Locale.forLanguageTag("sv")))
        val excluded = setOf(z.packageName, missing)
        assertEquals(listOf(missing, z.packageName, umlaut.packageName), visible(excluded).map { it.packageName })
        assertNull(visible(excluded).first().label)
        assertEquals(listOf(umlaut), visible(excluded, "  ÄPP  "))
        assertEquals(listOf(missing), visible(excluded, "EXAMPLE.REMOVED").map { it.packageName })
        assertEquals(listOf(system), visible(emptySet(), "settings", showSystem = true))
        assertEquals(listOf(system), visible(setOf(system.packageName), "settings"))
    }
}
