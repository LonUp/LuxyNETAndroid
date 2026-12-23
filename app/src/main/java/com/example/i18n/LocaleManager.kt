package com.example.i18n

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.core.content.edit
import java.io.IOException
import java.util.Locale

/**
 * Persian-first locale handling without AppCompat: the tag is kept in SharedPreferences so it
 * can be applied in `attachBaseContext`, before any resources are resolved.
 */
object LocaleManager {

    private const val PREFS = "luxy_locale"
    private const val KEY_TAG = "tag"
    const val DEFAULT_TAG = "fa"

    /** Locales with a real translation today; ru/zh land with the P2 copy pass. */
    val available: List<String> = listOf("fa", "en")

    fun currentTag(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TAG, null)
            ?.takeIf { it in available }
            ?: DEFAULT_TAG

    fun setTag(context: Context, tag: String) {
        val safe = tag.takeIf { it in available } ?: DEFAULT_TAG
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString(KEY_TAG, safe) }
    }

    internal fun persistTag(context: Context, tag: String) {
        val safe = tag.takeIf { it in available } ?: DEFAULT_TAG
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TAG, safe).commit()
        if (!stored) {
            throw IOException("Could not save locale")
        }
    }

    /** Android's system configuration is independent of the app's wrapped context and JVM locale. */
    internal fun systemLocale(): Locale =
        runCatching { Resources.getSystem().configuration.locales[0] }.getOrNull() ?: Locale.ROOT

    /** Wraps the base context with the stored locale and its layout direction. */
    fun wrap(base: Context, updateDefault: Boolean = true): Context {
        val locale = Locale.forLanguageTag(currentTag(base))
        if (updateDefault) Locale.setDefault(locale)
        val configuration = Configuration(base.resources.configuration)
        configuration.setLocale(locale)
        configuration.setLayoutDirections(locale)
        return base.createConfigurationContext(configuration)
    }

    private fun Configuration.setLayoutDirections(locale: Locale) {
        setLayoutDirection(locale)
    }
}
