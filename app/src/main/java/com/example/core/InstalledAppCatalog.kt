package com.example.core

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.util.LruCache
import androidx.core.graphics.drawable.toBitmap
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Queries only this Android user's launcher apps and individually rechecks saved selections. */
internal class InstalledAppCatalog(context: Context) {
    private val appContext = context.applicationContext
    private val packages = appContext.packageManager
    private val icons = object : LruCache<Pair<String, Int>, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: Pair<String, Int>, value: Bitmap): Int = value.byteCount
    }

    data class App(val packageName: String, val label: String?, val isSystem: Boolean = false)

    @Suppress("DEPRECATION")
    suspend fun load(savedExclusions: Set<String>): List<App> = withContext(Dispatchers.IO) {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = LinkedHashMap<String, ApplicationInfo>()
        for (result in packages.queryIntentActivities(launcher, 0)) {
            val info = result.activityInfo?.applicationInfo ?: continue
            if (info.packageName != appContext.packageName) apps.putIfAbsent(info.packageName, info)
        }
        for (name in savedExclusions - apps.keys - appContext.packageName) {
            try {
                apps[name] = packages.getApplicationInfo(name, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                // The saved package remains visible as a removable entry.
            }
        }
        apps.values.map { info ->
            App(
                packageName = info.packageName,
                label = info.loadLabel(packages).toString().ifBlank { info.packageName },
                isSystem = info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            )
        }
    }

    suspend fun icon(packageName: String, size: Int): Bitmap? = withContext(Dispatchers.IO) {
        val side = size.coerceIn(1, 192)
        val key = packageName to side
        icons.get(key)?.let { return@withContext it }
        try {
            // Render a bounded bitmap off-main; no mutable Drawable is shared across rows.
            val drawable: Drawable? = packages.getApplicationIcon(packageName)
            drawable?.toBitmap(side, side)?.also { icons.put(key, it) }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: Resources.NotFoundException) {
            null
        }
    }

    companion object {
        fun visibleApps(
            installed: List<App>,
            excluded: Set<String>,
            query: String,
            showSystem: Boolean,
            locale: Locale
        ): List<App> {
            val byPackage = installed.associateBy { it.packageName }
            val term = query.trim()
            val collator = Collator.getInstance(locale)
            return (installed.asSequence() + (excluded - byPackage.keys).asSequence().map { App(it, null) })
                .filter { showSystem || !it.isSystem || it.packageName in excluded }
                .filter {
                    it.label?.contains(term, ignoreCase = true) == true ||
                        it.packageName.contains(term, ignoreCase = true)
                }
                .sortedWith(
                    compareByDescending<App> { it.packageName in excluded }
                        .thenComparator { a, b -> collator.compare(a.label ?: a.packageName, b.label ?: b.packageName) }
                        .thenBy { it.packageName }
                )
                .toList()
        }
    }
}
