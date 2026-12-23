package com.example.xraycore

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

/** Extract only the two packaged rule sets, once per content revision, before native startup. */
internal object CoreRoutingAssets {
    private const val PREFIX = "xray-routing-"
    private const val EXTRACTION_VERSION = 1

    @Synchronized
    fun directory(context: Context): File {
        val manifest = Properties().apply {
            context.assets.open("routing-assets.properties").use { load(it) }
        }
        val assets = listOf("geoip", "geosite").map { name ->
            val checksum = manifest.getProperty("$name.sha256")
            val size = manifest.getProperty("$name.size").toLong()
            check(checksum.matches(Regex("[0-9a-f]{64}")) && size > 0) { "Invalid routing asset manifest" }
            Asset("$name.dat", size, checksum)
        }
        val revision = assets.joinToString("-") { it.sha256 }
        val directory = File(context.filesDir, "${PREFIX}v$EXTRACTION_VERSION-$revision")
        if (!assets.all { it.matches(File(directory, it.name)) }) {
            val staging = File(context.filesDir, "${PREFIX}staging-${UUID.randomUUID()}")
            check(staging.mkdir()) { "Unable to stage routing assets" }
            try {
                for (asset in assets) {
                    val target = File(staging, asset.name)
                    context.assets.open(asset.name).use { input ->
                        target.outputStream().use { input.copyTo(it) }
                    }
                    check(asset.matches(target)) { "Invalid packaged routing asset: ${asset.name}" }
                }
                // Only an already invalid generation can be removed. The new pair appears together.
                check(!directory.exists() || directory.deleteRecursively()) { "Unable to remove corrupt routing assets" }
                check(staging.renameTo(directory)) { "Unable to install routing assets" }
            } finally {
                staging.deleteRecursively()
            }
        }
        context.filesDir.listFiles()?.forEach { entry ->
            if (entry.isDirectory && entry.name.startsWith(PREFIX) && entry != directory) {
                entry.deleteRecursively()
            }
        }
        return directory
    }

    private data class Asset(val name: String, val size: Long, val sha256: String) {
        fun matches(file: File): Boolean {
            if (!file.isFile || file.length() != size) return false
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) } == sha256
        }
    }
}
