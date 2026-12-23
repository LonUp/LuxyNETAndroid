package com.example.xraycore

import android.icu.util.TimeZone as IcuTimeZone
import com.example.i18n.LocaleManager
import java.util.Locale
import java.util.TimeZone

/** Device-region hints only: neither a UI language nor a UTC offset identifies a country. */
object BuiltInRegion {
    private val isoCountries = Locale.getISOCountries().mapTo(HashSet()) { it.lowercase(Locale.ROOT) }

    // Pinned to the bundled GeoIP asset. A future Android ICU/ISO update must not emit a tag
    // the asset cannot resolve. The policy tests compare this allowlist against the asset manifest.
    private val bundledCountries = (
        "ad ae af ag ai al am ao aq ar as at au aw ax az ba bb bd be bf bg bh bi bj bl bm bn bo bq br bs bt bv bw by bz " +
            "ca cc cd cf cg ch ci ck cl cm cn co cr cu cv cw cx cy cz de dj dk dm do dz ec ee eg eh er es et fi fj fk fm fo fr " +
            "ga gb gd ge gf gg gh gi gl gm gn gp gq gr gs gt gu gw gy hk hm hn hr ht hu id ie il im in io iq ir is it je jm jo jp " +
            "ke kg kh ki km kn kp kr kw ky kz la lb lc li lk lr ls lt lu lv ly ma mc md me mf mg mh mk ml mm mn mo mp mq mr ms mt mu mv mw mx my mz " +
            "na nc ne nf ng ni nl no np nr nu nz om pa pe pf pg ph pk pl pm pn pr ps pt pw py qa re ro rs ru rw sa sb sc sd se sg sh si sj sk sl sm sn so sr ss st sv sx sy sz " +
            "tc td tf tg th tj tk tl tm tn to tr tt tv tw tz ua ug um us uy uz va vc ve vg vi vn vu wf ws ye yt za zm zw"
        ).split(' ').toSet()

    internal fun bundledCountry(country: String?): String? =
        country?.lowercase(Locale.ROOT)?.takeIf { it in bundledCountries }

    // IANA's country/location aliases without a slash. Do not accept ambiguous abbreviations
    // (CST, IST, EST, CET, etc.) just because ICU assigns one of their meanings a canonical ID.
    private val locationAliases = setOf(
        "Cuba", "Egypt", "Eire", "GB", "Hongkong", "Iceland", "Iran", "Israel",
        "Jamaica", "Japan", "Kwajalein", "Libya", "Navajo", "NZ", "NZ-CHAT",
        "Poland", "Portugal", "PRC", "ROC", "ROK", "Singapore", "Turkey"
    )

    // These ISO codes have no delegated ccTLD. Other exceptions are ccTLDs marketed globally:
    // sending their unrelated international services outside the tunnel is not a safe default.
    private val excludedTlds = setOf(
        "bq", "eh", "um", "ai", "cc", "co", "fm", "gg", "io", "la", "ly",
        "me", "nu", "tk", "to", "tv", "ws"
    )

    // Explicit service suffixes, not keyword/wildcard matches (in particular, never all .com).
    private val iranDomains = listOf(
        "digikala.com", "divar.ir", "sheypoor.com", "torob.com", "emalls.ir",
        "snapp.ir", "snapp.market", "snapp.taxi", "snappfood.ir", "snapptrip.com", "snappmarket.com",
        "snappshop.ir", "snappbox.ir", "snapp.doctor", "tapsi.ir", "aparat.com",
        "filimo.com", "namava.ir", "telewebion.com", "cafebazaar.ir", "myket.ir",
        "rubika.ir", "eitaa.com", "bale.ai", "splus.ir", "gap.im", "neshan.org",
        "balad.ir", "shaparak.ir", "zarinpal.com",
        "varzesh3.com", "okala.com", "basalam.com", "jabama.com"
    )

    private val iranRules = listOf("domain:ir") + iranDomains.map { "domain:$it" }

    /**
     * A named geographic timezone wins over a conflicting locale (including a traveler using
     * Persian). Unknown, fixed-offset and shared/abbreviated zones need an explicit locale
     * country; language-only locales deliberately have no fallback. ICU supplies the timezone
     * metadata already installed on the device, without downloading geodata.
     */
    fun country(
        timeZoneId: String = TimeZone.getDefault().id,
        locale: Locale = LocaleManager.systemLocale()
    ): String? {
        val localeCountry = supportedCountry(locale.country)
        // This legacy name explicitly spans two countries, unlike the GB and Eire aliases.
        if (timeZoneId == "GB-Eire") return localeCountry?.takeIf { it == "gb" || it == "ie" }

        val geographicId = (timeZoneId.contains('/') && !timeZoneId.startsWith("SystemV/")) ||
            timeZoneId in locationAliases
        if (!geographicId) return localeCountry
        return try {
            val canonical = IcuTimeZone.getCanonicalID(timeZoneId) ?: return localeCountry
            // Keep the original region first: tzdb links can cross national borders, e.g.
            // Europe/Bratislava and Europe/Prague. Canonicalization must not change the country.
            region(timeZoneId) ?: region(canonical) ?: localeCountry
        } catch (_: RuntimeException) {
            // Missing platform ICU metadata (including JVM stubs) must not break compilation.
            localeCountry
        } catch (_: LinkageError) {
            localeCountry
        }
    }

    /** Xray domain: rules match the suffix and its subdomains, never a substring. */
    fun directDomains(country: String?): List<String> {
        val code = country?.lowercase(Locale.ROOT) ?: return emptyList()
        if (code !in isoCountries || code in excludedTlds) return emptyList()
        if (code == "ir") return iranRules
        return listOf("domain:${if (code == "gb") "uk" else code}")
    }

    private fun supportedCountry(value: String): String? =
        value.lowercase(Locale.ROOT).takeIf { it in isoCountries }

    private fun region(id: String): String? = try {
        supportedCountry(IcuTimeZone.getRegion(id))
    } catch (_: IllegalArgumentException) {
        null
    }
}
