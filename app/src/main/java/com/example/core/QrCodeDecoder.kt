package com.example.core

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.IOException
import java.nio.ByteBuffer

internal class QrImageUnreadable : IOException()
internal class QrPayloadRejected(val reason: String) : IllegalArgumentException(reason)

/** Offline QR decoder, confined to a single analyzer thread or photo job. */
internal class QrCodeDecoder {
    private val reader = MultiFormatReader().apply {
        setHints(mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.ALSO_INVERTED to true
        ))
    }
    private var frameBytes = ByteArray(0)

    fun decodeLuminance(buffer: ByteBuffer, crop: Rect, rowStride: Int, pixelStride: Int): String? {
        val width = crop.width()
        val height = crop.height()
        if (width !in 1..MAX_EDGE || height !in 1..MAX_EDGE ||
            rowStride <= 0 || pixelStride <= 0 || crop.left < 0 || crop.top < 0 ||
            (crop.right - 1L) * pixelStride >= rowStride
        ) return null
        val first = buffer.position() + crop.top.toLong() * rowStride + crop.left.toLong() * pixelStride
        val last = first + (height - 1L) * rowStride + (width - 1L) * pixelStride
        if (last >= buffer.limit()) return null

        if (frameBytes.size != width * height) frameBytes = ByteArray(width * height)
        val plane = buffer.duplicate()
        for (row in 0 until height) {
            val start = first.toInt() + row * rowStride
            val output = row * width
            if (pixelStride == 1) {
                plane.position(start)
                plane.get(frameBytes, output, width)
            } else {
                for (column in 0 until width) frameBytes[output + column] = plane[start + column * pixelStride]
            }
        }
        return decode(frameBytes, width, height)
    }

    suspend fun decodePhoto(resolver: ContentResolver, uri: Uri): String? = withContext(Dispatchers.Default) {
        val bitmap = try {
            resolver.openInputStream(uri)?.buffered()?.use(::sampledBitmap) ?: throw QrImageUnreadable()
        } catch (_: IOException) {
            throw QrImageUnreadable()
        } catch (_: SecurityException) {
            throw QrImageUnreadable()
        }
        try {
            ensureActive()
            decodeBitmap(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    fun decodeBitmap(bitmap: Bitmap): String? {
        val width = bitmap.width
        val height = bitmap.height
        if (width !in 1..MAX_EDGE || height !in 1..MAX_EDGE) throw QrImageUnreadable()
        val pixels = IntArray(width)
        val luminance = ByteArray(width * height)
        for (row in 0 until height) {
            bitmap.getPixels(pixels, 0, width, 0, row, width, 1)
            for (column in pixels.indices) {
                val color = pixels[column]
                val gray = ((color shr 16 and 255) + 2 * (color shr 8 and 255) + (color and 255)) / 4
                val alpha = color ushr 24
                // Paint transparent quiet zones on white before thresholding.
                luminance[row * width + column] = ((gray * alpha + 255 * (255 - alpha)) / 255).toByte()
            }
        }
        return decode(luminance, width, height)
    }

    private fun sampledBitmap(input: BufferedInputStream): Bitmap {
        // Inspect and decode the same stream; a content provider cannot swap in a larger image
        // between the two passes. Excessive headers fail at reset without a bitmap allocation.
        input.mark(MAX_HEADER_BYTES)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(input, null, bounds)
        val edge = maxOf(bounds.outWidth, bounds.outHeight)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || edge > MAX_SOURCE_EDGE ||
            bounds.outWidth.toLong() * bounds.outHeight > MAX_SOURCE_PIXELS
        ) throw QrImageUnreadable()
        input.reset()

        var sample = 1
        while ((edge + sample - 1) / sample > MAX_EDGE) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeStream(input, null, options) ?: throw QrImageUnreadable()
    }

    private fun decode(bytes: ByteArray, width: Int, height: Int): String? {
        val source = PlanarYUVLuminanceSource(bytes, width, height, 0, 0, width, height, false)
        val text = try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        } catch (_: NotFoundException) {
            return null
        } finally {
            reader.reset()
        }
        requireValidPayload(text)
        return text
    }

    companion object {
        private const val MAX_EDGE = 2048
        private const val MAX_HEADER_BYTES = 1024 * 1024
        private const val MAX_SOURCE_EDGE = 32768
        private const val MAX_SOURCE_PIXELS = 120_000_000L
        const val STRUCTURE_LIMIT = "QR configuration exceeds the import structure limits"
        const val INVALID_JSON = "QR configuration contains invalid JSON"

        fun requireValidPayload(text: String) {
            if (!ImportInput.isWithinLimit(text)) throw QrPayloadRejected(ImportInput.TOO_LARGE)
            val trimmed = text.trim().removePrefix("\uFEFF").trimStart()
            if (!RawXrayJsonSanitizer.looksLikeJsonConfig(trimmed)) return
            try {
                ImportInput.checkJsonStructure(trimmed, "QR configuration")
            } catch (_: ImportStructureLimit) {
                throw QrPayloadRejected(STRUCTURE_LIMIT)
            } catch (_: IllegalArgumentException) {
                throw QrPayloadRejected(INVALID_JSON)
            }
        }
    }
}
