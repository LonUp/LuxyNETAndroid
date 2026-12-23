package com.example

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.core.ImportInput
import com.example.core.QrCodeDecoder
import com.example.core.QrPayloadRejected
import com.example.core.SubscriptionInputException
import com.example.core.SubscriptionInputFailure
import com.example.data.import.PreparedQrImport
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QrCodeDecoderTest {
    @get:Rule val folder = TemporaryFolder()
    private val decoder = QrCodeDecoder()
    private val link = "vless://11111111-2222-3333-4444-555555555555@test.example:443?security=tls#Test"

    @Test
    fun decodesProxyQrInBothPolarities() {
        assertEquals(link, decode(link))
        assertEquals(link, decode(link, inverted = true))
    }

    @Test
    fun decodesAndNormalizesAnHttpsProviderWithoutExposingItsTokens() {
        val url = "https://EXAMPLE.test/private/path?token=my-secret"
        val decoded = checkNotNull(decode(url))
        val prepared = PreparedQrImport.inspect(decoded) {}
        assertEquals(listOf("example.test"), prepared.hosts)
        assertEquals(0, prepared.directServerCount)
    }

    @Test
    fun publicCleartextSubscriptionQrFailsBeforeAProviderCanBeConfirmed() {
        val decoded = checkNotNull(decode("http://example.test/feed?token=secret"))
        val failure = assertThrows(SubscriptionInputException::class.java) {
            PreparedQrImport.inspect(decoded) {}
        }
        assertEquals(SubscriptionInputFailure.HTTPS_REQUIRED, failure.reason)
    }

    @Test
    fun rejectsNonQrAndOverLimitPayloads() {
        val flat = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
        try {
            flat.eraseColor(Color.WHITE)
            assertNull(decoder.decodeBitmap(flat))
        } finally {
            flat.recycle()
        }
        val deep = "[".repeat(40) + "0" + "]".repeat(40)
        assertEquals(QrCodeDecoder.STRUCTURE_LIMIT, assertThrows(QrPayloadRejected::class.java) { decode(deep) }.reason)
        // A physical QR cannot hold 8 MiB, but the boundary also rejects oversized caller input.
        val oversized = "a".repeat(ImportInput.MAX_BYTES + 1)
        assertEquals(ImportInput.TOO_LARGE, assertThrows(QrPayloadRejected::class.java) {
            QrCodeDecoder.requireValidPayload(oversized)
        }.reason)
    }

    @Test
    fun stillImageIsDownsampledAndDecodedFromTheSameStream() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val photo = folder.newFile("gallery-image.png")
        val bitmap = bitmap(link, 2304, 600, inverted = true)
        try {
            photo.outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
        } finally {
            bitmap.recycle()
        }
        assertEquals(link, decoder.decodePhoto(app.contentResolver, Uri.fromFile(photo)))
    }

    @Test
    fun decodesPaddedCroppedLumaAndKeepsThePlanePosition() {
        val edge = 256
        val crop = Rect(6, 8, 6 + edge, 8 + edge)
        val stride = (edge + 20) * 2
        val offset = 9
        val buffer = ByteBuffer.allocateDirect(offset + stride * (edge + 16))
        buffer.position(offset)
        val code = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, edge, edge)
        for (row in 0 until edge) {
            for (column in 0 until edge) {
                buffer.put(offset + (row + crop.top) * stride + (column + crop.left) * 2,
                    if (code[column, row]) 0.toByte() else 255.toByte())
            }
        }
        assertEquals(link, decoder.decodeLuminance(buffer, crop, stride, 2))
        assertEquals(offset, buffer.position())
    }

    private fun decode(text: String, inverted: Boolean = false): String? {
        val qr = bitmap(text, 320, 320, inverted)
        return try {
            decoder.decodeBitmap(qr)
        } finally {
            qr.recycle()
        }
    }

    private fun bitmap(text: String, width: Int, height: Int, inverted: Boolean): Bitmap {
        val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, width, height)
        val pixels = IntArray(width * height) { index ->
            if (code[index % width, index / width] xor inverted) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }
}
