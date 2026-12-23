package com.example.xraycore

import com.example.core.SensitiveDataRedactor
import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Thin, process-wide façade over the bundled Xray core (libv2ray).
 *
 * Lifecycle: [initialize] once per process → [start] with the compiled config and the
 * established TUN fd → [stop]. The core owns the TUN device through its `tun` inbound,
 * so no userspace TCP/IP stack or external tun2socks process is involved.
 *
 * See docs/adr/0001-tunnel-core-xray-tun.md.
 */
object XrayEngine {

    private const val TAG = "XrayEngine"
    private const val PREFS = "luxy_core_env"
    private const val KEY_XUDP = "xudp_base_key"
    internal const val XUDP_KEY_BYTES = 32
    private const val MAX_CORE_ERROR_LENGTH = 1_024


    private val initialized = AtomicBoolean(false)
    private val initLock = Any()
    private val lifecycle = NativeCoreLifecycle(
        Executors.newSingleThreadExecutor { Thread(it, "xray-start").apply { isDaemon = true } },
        Executors.newSingleThreadExecutor { Thread(it, "xray-stop").apply { isDaemon = true } }
    ) { emit("core stop failed: ${it.message}") }

    @Volatile
    private var logger: ((String) -> Unit)? = null

    fun setLogger(sink: ((String) -> Unit)?) {
        logger = sink
    }

    /** Prepares the Go bridge, fixed routing assets and XUDP key once per process. */
    fun initialize(context: Context): Result<Unit> {
        if (initialized.get()) return Result.success(Unit)
        synchronized(initLock) {
            if (initialized.get()) return Result.success(Unit)
            return runCatching {
                val app = context.applicationContext
                Seq.setContext(app)
                val assets = CoreRoutingAssets.directory(app)
                Libv2ray.initCoreEnv(assets.absolutePath, xudpKey(app))
                initialized.set(true)
                emit("core environment ready (${version()})")
            }.onFailure { emit("core environment failed: ${it.message}") }
        }
    }

    internal suspend fun start(
        context: Context,
        configJson: String,
        tunFd: Int,
        attempt: Long,
        endpoint: VerificationEndpoint,
        onStopped: (Long) -> Unit
    ): Result<Unit> {
        if (tunFd <= 0) return Result.failure(IllegalArgumentException("No VPN interface descriptor"))
        return lifecycle.startTunnel(
            attempt,
            create = { controller(context, configJson, tunFd) {
                if (lifecycle.ownsTunnel(attempt)) onStopped(attempt)
            } },
            requireReady = endpoint::requireReady
        ).onFailure { emit("core start failed: ${it.message}") }
    }

    internal suspend fun <T> withProbe(
        context: Context,
        configJson: String,
        endpoint: VerificationEndpoint,
        canProbe: () -> Boolean,
        check: suspend () -> T
    ): T? = lifecycle.withProbe(
        canProbe, { controller(context, configJson, 0) {} }, endpoint::requireReady, check
    )

    internal fun stop(throughAttempt: Long) = lifecycle.stopTunnel(throughAttempt)

    private fun controller(context: Context, configJson: String, tunFd: Int, onStopped: () -> Unit): NativeCore {
        initialize(context).getOrThrow()
        val callback = Callback(onStopped)
        return Controller(Libv2ray.newCoreController(callback), callback, configJson, tunFd)
    }

    fun version(): String = runCatching { Libv2ray.checkVersionX() }.getOrDefault("unavailable")
    fun lastCoreError(): String? = lifecycle.tunnelCore()?.lastError()
    fun queryTrafficStats(): Pair<Long, Long> = lifecycle.tunnelCore()?.trafficStats() ?: (0L to 0L)

    internal fun parseOutboundTrafficStats(stats: String?): Pair<Long, Long> {
        if (stats.isNullOrBlank()) return 0L to 0L
        var downlink = 0L
        var uplink = 0L
        stats.split(';').forEach { entry ->
            val fields = entry.split(',', limit = 3)
            if (fields.size != 3 || fields[0].trim() != "proxy-out") return@forEach
            val value = fields[2].trim().toLongOrNull()?.takeIf { it >= 0L } ?: return@forEach
            when (fields[1].trim().lowercase()) {
                "downlink" -> downlink = addTraffic(downlink, value)
                "uplink" -> uplink = addTraffic(uplink, value)
            }
        }
        return downlink to uplink
    }

    private fun addTraffic(current: Long, increment: Long): Long =
        if (Long.MAX_VALUE - current < increment) Long.MAX_VALUE else current + increment





    /**
     * `xray.xudp.basekey` is **base64url text that decodes to exactly 32 bytes** — the core
     * reports the *decoded* length, which is why a 36-char UUID showed "len 27" (36/4*3) and a
     * 32-char ASCII key showed "len 24". Keys are therefore 32 random bytes in unpadded base64url
     * (43 chars), and a stored key is validated by decoding it, so devices carrying either of the
     * two broken formats self-heal on the next start.
     */
    internal fun xudpKey(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_XUDP, null)
        if (isValidXudpKey(stored)) return stored!!
        val generated = generateXudpKey()
        prefs.edit { putString(KEY_XUDP, generated) }
        return generated
    }

    /** 32 random bytes in unpadded base64url: 43 characters that decode back to [XUDP_KEY_BYTES]. */
    internal fun generateXudpKey(random: java.security.SecureRandom = java.security.SecureRandom()): String {
        val bytes = ByteArray(XUDP_KEY_BYTES).also(random::nextBytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    internal fun isValidXudpKey(stored: String?): Boolean {
        if (stored.isNullOrEmpty()) return false
        return runCatching {
            Base64.decode(stored, Base64.URL_SAFE or Base64.NO_WRAP).size == XUDP_KEY_BYTES
        }.getOrDefault(false)
    }

    private fun emit(message: String) {
        val sanitized = SensitiveDataRedactor.redact(message).take(MAX_CORE_ERROR_LENGTH)
        Log.i(TAG, sanitized)
        logger?.invoke(sanitized)
    }

    private class Controller(
        private val controller: CoreController,
        private val callback: Callback,
        private val configJson: String,
        private val tunFd: Int
    ) : NativeCore {
        private val rx = AtomicLong()
        private val tx = AtomicLong()

        override fun start() {
            // v26.11.9 returns after core.Instance.Start(), but sets IsRunning before it.
            controller.startLoop(configJson, tunFd)
        }

        override fun stop() = controller.stopLoop()

        override fun trafficStats(): Pair<Long, Long> = runCatching {
            val (down, up) = parseOutboundTrafficStats(controller.queryAllOutboundTrafficStats())
            rx.updateAndGet { addTraffic(it, down) } to tx.updateAndGet { addTraffic(it, up) }
        }.getOrElse { rx.get() to tx.get() }

        override fun lastError(): String? = callback.lastError.get()
    }

    private class Callback(private val onStopped: () -> Unit) : CoreCallbackHandler {
        val lastError = AtomicReference<String?>(null)

        override fun startup(): Long {
            Log.i(TAG, "core callback: startup")
            return 0
        }

        override fun shutdown(): Long {
            Log.i(TAG, "core callback: shutdown")
            onStopped()
            return 0
        }

        override fun onEmitStatus(code: Long, message: String?): Long {
            if (code != 0L && !message.isNullOrBlank()) {
                val line = "[$code] ${SensitiveDataRedactor.redact(message).take(MAX_CORE_ERROR_LENGTH)}"
                lastError.set(line)
                Log.w(TAG, "core status $line")
            }
            return 0
        }
    }
}
