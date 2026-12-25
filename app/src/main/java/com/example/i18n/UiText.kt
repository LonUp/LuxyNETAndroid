package com.example.i18n

import android.content.Context
import androidx.annotation.StringRes
import com.example.R
import com.example.core.ImportFailure
import com.example.core.ProxyRejectionReason
import com.example.data.import.ImportSummary

internal sealed interface UiNotice {
    data class Message(val text: String) : UiNotice
    data class Import(
        val profiles: Int,
        val duplicates: Int,
        val rejectionCount: Int,
        val firstFailure: ImportFailure?,
        val ignoredDirectives: Boolean
    ) : UiNotice {
        constructor(summary: ImportSummary) : this(
            summary.profiles, summary.duplicates, summary.failures.size, summary.failures.firstOrNull(),
            summary.notes.isNotEmpty()
        )
    }
}

/** Display-only import, connection and subscription-management messages. */
object UiText {
    private val fa = mapOf(
        "Subscription updated" to "اشتراک به‌روزرسانی شد",
        "Subscription saved" to "اشتراک ذخیره شد",
        "Subscription deleted" to "اشتراک حذف شد",
        "Could not update subscription" to "به‌روزرسانی اشتراک ممکن نشد",
        "Could not save subscription" to "ذخیرهٔ اشتراک ممکن نشد",
        "Could not delete subscription" to "حذف اشتراک ممکن نشد",
        "Disconnect before managing subscriptions" to "پیش از مدیریت اشتراک‌ها، اتصال را قطع کنید",
        "Server selection cancelled" to "انتخاب سرور لغو شد",
        "Import a supported server first" to "ابتدا یک پیکربندی پشتیبانی‌شده اضافه کنید",
        "No servers responded. Check your network and try again" to "سروری پاسخ نداد؛ اتصال اینترنت را بررسی و دوباره تلاش کنید",
        "Server list changed. Try again" to "فهرست سرورها تغییر کرد؛ دوباره تلاش کنید",
        "Could not select a server. Try again" to "انتخاب سرور ممکن نشد؛ دوباره تلاش کنید",
        "No servers available for the selected country" to "سروری برای کشور انتخاب‌شده در دسترس نیست",
        "The selected server is unavailable" to "سرور انتخاب‌شده در دسترس نیست",
        "Selected location changed. Try again" to "موقعیت انتخاب‌شده تغییر کرد؛ دوباره تلاش کنید",
        "Wait for the current operation to finish" to "منتظر پایان عملیات فعلی بمانید",
        "Disconnect before importing" to "پیش از افزودن پیکربندی، اتصال را قطع کنید",
        "Nothing imported" to "پیکربندی اضافه نشد",
        "Nothing to import" to "پیکربندی برای افزودن وجود ندارد",
        "Invalid HTTP(S) subscription URL" to "نشانی لینک اشتراک معتبر نیست",
        "Invalid subscription URL" to "نشانی لینک اشتراک معتبر نیست",
        "Subscription URL must use HTTP or HTTPS" to "لینک اشتراک باید از نوع HTTP یا HTTPS باشد",
        "Subscription URL must use HTTPS" to "لینک اشتراک باید از نوع HTTPS باشد؛ نشانی‌های http ناامن هستند",
        "Subscription URL must use a public network destination" to "نشانی اشتراک باید به یک مقصد عمومی در اینترنت اشاره کند",
        "No supported stable Xray servers found; Clash and sing-box are not supported" to "پیکربندی پایدار Xray پیدا نشد؛ Clash و sing-box پشتیبانی نمی‌شوند",
        "Unsupported experimental servers were rejected" to "پیکربندی‌های آزمایشی یا پشتیبانی‌نشده پذیرفته نشدند",
        "Subscription contains no supported stable Xray servers" to "اشتراک، پیکربندی پایدار Xray ندارد",
        "Subscription request failed. Check your network and URL" to "دریافت اشتراک ناموفق بود؛ اینترنت و لینک را بررسی کنید",
        "Could not read subscription response" to "پاسخ اشتراک قابل خواندن نیست",
        "Imported configuration could not be saved" to "ذخیرهٔ پیکربندی ممکن نشد",
        "Could not read the imported file" to "فایل پیکربندی قابل خواندن نیست",
        "Could not read or save the imported configuration" to "خواندن یا ذخیرهٔ پیکربندی ممکن نشد",
        "Malformed or unsupported stable Xray outbound" to "خروجی Xray نامعتبر یا پشتیبانی‌نشده است",
        "Malformed Xray server entry" to "اطلاعات سرور Xray معتبر نیست",
        "Malformed Xray user entry" to "اطلاعات کاربر Xray معتبر نیست",
        "Expected an Xray configuration with outbounds; Clash and sing-box are not supported" to "پیکربندی Xray با خروجی معتبر لازم است؛ Clash و sing-box پشتیبانی نمی‌شوند",
        "This server requires unsupported or insecure features" to "این پیکربندی به ویژگی‌های ناامن یا پشتیبانی‌نشده نیاز دارد",
        "This profile is not supported by the stable Xray client" to "این پیکربندی در کلاینت پایدار Xray پشتیبانی نمی‌شود",
        "Core failed to compile the profile" to "آماده‌سازی پیکربندی ممکن نشد",
        "Connection timed out; try again" to "مهلت اتصال تمام شد؛ دوباره تلاش کنید",
        "No supported server is available" to "سرور پشتیبانی‌شده‌ای در دسترس نیست",
        "Unable to start this server" to "راه‌اندازی این سرور ممکن نشد",
        "VPN service stopped" to "سرویس VPN متوقف شد",
        "VPN core stopped" to "هستهٔ VPN متوقف شد",
        "No server passed the secure connection check" to "اتصال اینترنت از طریق هیچ سروری تأیید نشد",
        "Unable to establish the VPN interface" to "ایجاد رابط VPN ممکن نشد",
        "The VPN core could not start this server" to "هستهٔ VPN نتوانست این سرور را راه‌اندازی کند",
        "Import exceeds the 8 MiB size limit" to "حجم پیکربندی بیشتر از ۸٫۳۹ مگابایت است",
        "Import contains too many server entries" to "تعداد سرورها بیش از حد مجاز است",
        "Import contains too many subscription URLs" to "تعداد لینک‌های اشتراک بیش از حد مجاز است",
        "QR configuration exceeds the import structure limits" to "ساختار پیکربندی QR بیش از حد پیچیده است",
        "QR configuration contains invalid JSON" to "پیکربندی QR حاوی JSON نامعتبر است",
        "Could not read the QR configuration" to "خواندن پیکربندی QR ممکن نشد",
        "All connection sources are disabled. Enable at least one source in Subscriptions" to "همهٔ منابع اتصال غیرفعال هستند؛ دست‌کم یک منبع را در اشتراک‌ها فعال کنید",
        "All configurations in enabled sources are disabled" to "همهٔ پیکربندی‌های منابع فعال غیرفعال شده‌اند",
        "No supported configurations in enabled sources" to "پیکربندی پشتیبانی‌شده‌ای در منابع فعال وجود ندارد",
        "Disconnect before deleting the active server" to "پیش از حذف سرور فعال، اتصال را قطع کنید",
        "No duplicate configurations found" to "پیکربندی تکراری یافت نشد",
        "Cleanup suggestions changed. Review them again" to "پیشنهادهای پاک‌سازی تغییر کرده‌اند؛ دوباره آن‌ها را بررسی کنید",
        "No additional country metadata found" to "اطلاعات کشور بیشتری یافت نشد",
        "Health check cancelled" to "بررسی سلامت لغو شد",
        "Changes apply to the next connection" to "تغییرات در اتصال بعدی اعمال می‌شوند",
        "Network unavailable" to "شبکه در دسترس نیست",
        "DNS resolution failed" to "تفکیک DNS ناموفق بود",
        "Connection timed out" to "مهلت اتصال به پایان رسید",
        "TLS handshake failed" to "توافق امنیتی TLS ناموفق بود",
        "Server authentication failed" to "احراز هویت سرور ناموفق بود",
        "Remote server refused connection" to "سرور مقصد اتصال را رد کرد",
        "Configuration is invalid or unsupported" to "پیکربندی نامعتبر یا پشتیبانی‌نشده است",
        "Server exited in a different country" to "سرور در کشوری متفاوت از کشور انتخاب‌شده قرار دارد",
        "Could not verify exit country" to "تأیید کشور سرور خروجی ممکن نشد",
        "Could not verify exit country for the selected location" to "تأیید کشور سرور برای موقعیت انتخاب‌شده ممکن نشد",
        "Exit or leak verification was incomplete" to "بررسی خروجی یا نشت اطلاعات کامل نشد",
        "Tunnel connectivity was lost after a network change" to "پس از تغییر شبکه، اتصال تونل قطع شد",
        "Server probe timed out" to "مهلت بررسی سرور به پایان رسید",
        "No servers responded" to "هیچ سروری پاسخ نداد",
        "Exit verification failed" to "تأیید خروجی ناموفق بود",
        "Connection failed" to "اتصال برقرار نشد",
        "Waiting for network to reconnect…" to "در انتظار بازگشت شبکه برای اتصال مجدد…",
        "Backup exported" to "نسخهٔ پشتیبان ذخیره شد",
        "Could not export backup" to "ذخیرهٔ نسخهٔ پشتیبان ممکن نشد",
        "Invalid backup file or wrong passphrase" to "فایل پشتیبان نامعتبر است یا گذرواژه اشتباه است",
        "Backup data was restored, but settings could not be applied. Try again before connecting." to
            "داده‌های پشتیبان بازیابی شدند، اما تنظیمات اعمال نشدند. قبل از اتصال دوباره تلاش کنید.",
        "Could not read settings" to "خواندن تنظیمات ممکن نشد",
        "Could not save traffic rules" to "ذخیرهٔ قوانین ترافیک ممکن نشد",
        "Subscription URL already exists" to "این نشانی اشتراک از قبل وجود دارد",
        "Disconnect before restoring a backup" to "پیش از بازیابی نسخهٔ پشتیبان، اتصال را قطع کنید"
    )
    private val imported = Regex("^Imported (\\d+) server\\(s\\)$")
    private val importedWithDup = Regex("^Imported (\\d+) server\\(s\\), skipped (\\d+) duplicate\\(s\\)$")
    private val skippedDup = Regex("^Skipped (\\d+) duplicate\\(s\\)$")
    private val deletedCount = Regex("^Deleted (\\d+) configuration\\(s\\)(; active server kept)?$")
    private val restoredCount = Regex("^Restored (\\d+) configuration\\(s\\)$")
    private val keptCleanupCount = Regex("^Kept (\\d+) configuration\\(s\\)$")
    private val removedDupCount = Regex("^Removed (\\d+) duplicate configuration\\(s\\)$")
    private val movedManualCount = Regex("^Moved (\\d+) configuration\\(s\\) to Manual Configurations$")
    private val updatedCountriesCount = Regex("^Updated country estimates for (\\d+) configuration\\(s\\)$")
    private val finishedTestingCount = Regex("^Finished testing (\\d+) configuration\\(s\\)$")
    private val movedTrashCount = Regex("^Moved (\\d+) configuration\\(s\\) to Trash(?:; active server kept)?$")
    private val permDeletedCount = Regex("^Permanently deleted (\\d+) configuration\\(s\\)$")
    private val backupRestoredSummary = Regex("^Restored (\\d+) configuration\\(s\\) and (\\d+) subscription\\(s\\)$")
    private val backupExportedSummary = Regex("^Backup exported; skipped (\\d+) configuration\\(s\\) and (\\d+) subscription\\(s\\)$")
    private val badOutbound = Regex("^Outbound (\\d+): expected an Xray outbound object$")
    private val badConfig = Regex("^Config (\\d+): expected an Xray object$")
    private val httpError = Regex("^Subscription returned HTTP (\\d+)$")
    internal fun render(context: Context, notice: UiNotice): String = when (notice) {
        is UiNotice.Message -> translate(context.resources.configuration.locales[0].language, notice.text)
        is UiNotice.Import -> importSummary(context, notice)
    }

    private fun importSummary(context: Context, summary: UiNotice.Import): String {
        val language = context.resources.configuration.locales[0].language
        val status = when {
            summary.profiles > 0 && summary.duplicates > 0 ->
                "Imported ${summary.profiles} server(s), skipped ${summary.duplicates} duplicate(s)"
            summary.profiles > 0 -> "Imported ${summary.profiles} server(s)"
            summary.duplicates > 0 -> "Skipped ${summary.duplicates} duplicate(s)"
            else -> "Nothing imported"
        }
        return buildString {
            append(translate(language, status))
            summary.firstFailure?.let { failure ->
                val count = Digits.localize(summary.rejectionCount.toString(), language)
                append(context.getString(R.string.import_rejected_suffix, count, importFailure(context, failure)))
            }
            if (summary.ignoredDirectives) append(context.getString(R.string.import_directives_ignored_suffix))
        }
    }

    internal fun importFailure(context: Context, failure: ImportFailure): String {
        val language = context.resources.configuration.locales[0].language
        return when (failure) {
            is ImportFailure.Message -> translate(language, failure.text)
            is ImportFailure.Link -> context.getString(
                R.string.import_link_rejection,
                Digits.localize(failure.lineNumber.toString(), language),
                context.getString(reasonLabel(failure.reason))
            )
        }
    }

    @StringRes
    private fun reasonLabel(reason: ProxyRejectionReason): Int = when (reason) {
        ProxyRejectionReason.MALFORMED_LINK -> R.string.import_reason_malformed_link
        ProxyRejectionReason.UNSUPPORTED_PROTOCOL -> R.string.import_reason_protocol
        ProxyRejectionReason.MISSING_HOST -> R.string.import_reason_missing_host
        ProxyRejectionReason.INVALID_HOST -> R.string.import_reason_invalid_host
        ProxyRejectionReason.IPV6_NEEDS_BRACKETS -> R.string.import_reason_ipv6_brackets
        ProxyRejectionReason.INVALID_PORT -> R.string.import_reason_invalid_port
        ProxyRejectionReason.MISSING_CREDENTIAL -> R.string.import_reason_missing_credential
        ProxyRejectionReason.UNSUPPORTED_TRANSPORT -> R.string.import_reason_transport
        ProxyRejectionReason.UNSUPPORTED_SECURITY -> R.string.import_reason_security
        ProxyRejectionReason.UNSUPPORTED_ENCRYPTION -> R.string.import_reason_encryption
        ProxyRejectionReason.UNENCRYPTED_VLESS -> R.string.import_reason_unencrypted_vless
        ProxyRejectionReason.TLS_VERIFICATION_DISABLED -> R.string.import_reason_tls_verification
        ProxyRejectionReason.INVALID_TLS_VERIFICATION_OPTION -> R.string.import_reason_invalid_tls_verification
        ProxyRejectionReason.UNSUPPORTED_FINGERPRINT -> R.string.import_reason_fingerprint
        ProxyRejectionReason.UNSUPPORTED_REALITY_TRANSPORT -> R.string.import_reason_reality_transport
        ProxyRejectionReason.MISSING_REALITY_KEY -> R.string.import_reason_reality_key
        ProxyRejectionReason.INVALID_REALITY_SHORT_ID -> R.string.import_reason_reality_short_id
        ProxyRejectionReason.INVALID_REALITY_SPIDER_PATH -> R.string.import_reason_reality_spider_path
        ProxyRejectionReason.REALITY_OPTION_REQUIRES_REALITY -> R.string.import_reason_reality_option
        ProxyRejectionReason.UNSUPPORTED_FLOW -> R.string.import_reason_flow
        ProxyRejectionReason.VISION_REQUIRES_RAW -> R.string.import_reason_vision_raw
        ProxyRejectionReason.UNSUPPORTED_HEADER_TYPE -> R.string.import_reason_header_type
        ProxyRejectionReason.UNSUPPORTED_XHTTP_MODE -> R.string.import_reason_xhttp_mode
        ProxyRejectionReason.UNSUPPORTED_GRPC_MODE -> R.string.import_reason_grpc_mode
        ProxyRejectionReason.UNSUPPORTED_TRANSPORT_OPTION -> R.string.import_reason_transport_option
        ProxyRejectionReason.UNSUPPORTED_SECURITY_OPTION -> R.string.import_reason_security_option
        ProxyRejectionReason.UNSUPPORTED_PACKET_ENCODING -> R.string.import_reason_packet_encoding
        ProxyRejectionReason.UNSUPPORTED_XHTTP_EXTRA -> R.string.import_reason_xhttp_extra
        ProxyRejectionReason.UNSUPPORTED_CERTIFICATE_PIN -> R.string.import_reason_certificate_pin
        ProxyRejectionReason.UNSUPPORTED_CERTIFICATE_NAME -> R.string.import_reason_certificate_name
        ProxyRejectionReason.UNSUPPORTED_ECH -> R.string.import_reason_ech
        ProxyRejectionReason.UNSUPPORTED_REALITY_PQV -> R.string.import_reason_pqv
        ProxyRejectionReason.UNSUPPORTED_FINAL_MASK -> R.string.import_reason_final_mask
        ProxyRejectionReason.UNKNOWN_QUERY_OPTION -> R.string.import_reason_unknown_option
        ProxyRejectionReason.CONFLICTING_QUERY_OPTIONS -> R.string.import_reason_conflicting_options
        ProxyRejectionReason.UNSUPPORTED_PROFILE_OPTION -> R.string.import_reason_profile_option
        ProxyRejectionReason.PROFILE_EXPIRED -> R.string.import_reason_profile_expired
    }

    fun translate(language: String?, text: String): String =
        if (language == "fa" && text.isNotEmpty()) Digits.localize(segment(text), language) else text

    private fun segment(text: String): String {
        fa[text]?.let { return it }
        imported.matchEntire(text)?.let { return "${it.groupValues[1]} سرور اضافه شد" }
        importedWithDup.matchEntire(text)?.let { return "${it.groupValues[1]} سرور اضافه شد و ${it.groupValues[2]} مورد تکراری نادیده گرفته شد" }
        skippedDup.matchEntire(text)?.let { return "${it.groupValues[1]} مورد تکراری نادیده گرفته شد" }
        deletedCount.matchEntire(text)?.let {
            return if (it.groupValues[2].isNotEmpty()) "${it.groupValues[1]} پیکربندی حذف شد؛ سرور فعال نگه داشته شد"
            else "${it.groupValues[1]} پیکربندی حذف شد"
        }
        restoredCount.matchEntire(text)?.let { return "${it.groupValues[1]} پیکربندی بازیابی شد" }
        removedDupCount.matchEntire(text)?.let { return "${it.groupValues[1]} پیکربندی تکراری حذف شد" }
        movedManualCount.matchEntire(text)?.let { return "${it.groupValues[1]} پیکربندی به پیکربندی‌های دستی منتقل شد" }
        updatedCountriesCount.matchEntire(text)?.let { return "کشور تخمینی برای ${it.groupValues[1]} پیکربندی به‌روزرسانی شد" }
        finishedTestingCount.matchEntire(text)?.let { return "آزمایش ${it.groupValues[1]} پیکربندی پایان یافت" }
        movedTrashCount.matchEntire(text)?.let { return "${it.groupValues[1]} پیکربندی به سطل زباله منتقل شد" }
        permDeletedCount.matchEntire(text)?.let { return "${it.groupValues[1]} پیکربندی به‌طور دائمی حذف شد" }
        keptCleanupCount.matchEntire(text)?.let {
            return "${it.groupValues[1]} پیکربندی نگه داشته شد"
        }
        backupRestoredSummary.matchEntire(text)?.let { return "${it.groupValues[1]} پیکربندی و ${it.groupValues[2]} اشتراک بازیابی شد" }
        backupExportedSummary.matchEntire(text)?.let {
            return "نسخهٔ پشتیبان ذخیره شد؛ ${it.groupValues[1]} پیکربندی و ${it.groupValues[2]} اشتراک در آن قرار نگرفت"
        }
        badOutbound.matchEntire(text)?.let { return "خروجی ${it.groupValues[1]}: ساختار خروجی Xray معتبر نیست" }
        badConfig.matchEntire(text)?.let { return "پیکربندی ${it.groupValues[1]}: ساختار Xray معتبر نیست" }
        httpError.matchEntire(text)?.let { return "خطای HTTP ${it.groupValues[1]} در دریافت اشتراک" }
        return text
    }
}
