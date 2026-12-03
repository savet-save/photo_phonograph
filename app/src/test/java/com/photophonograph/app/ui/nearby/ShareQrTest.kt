package com.photophonograph.app.ui.nearby

import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareQrTest {
    private val now = 1_700_000_000_000L
    private val offer = ShareInvite("0123456789abcdef0123456789abcdef", "我的留声相册", 3, 842_000)
    private val qr = ShareQr(offer, now + ShareQr.LIFETIME_MS)

    @Test
    fun generatedCodeCanBeScanned() {
        val matrix = qr.matrix()
        val size = matrix.width * 5
        val pixels = ByteArray(size * size) {
            if (matrix[it % size / 5, it / size / 5]) 0 else 0xff.toByte()
        }
        val source = PlanarYUVLuminanceSource(pixels, size, size, 0, 0, size, size, false)
        val scanned = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
        assertEquals(qr, ShareQr.decode(scanned))
        assertTrue(qr.isCurrent(now))
    }

    @Test
    fun rejectsUnrelatedMalformedAndExpiredInvites() {
        assertNull(ShareQr.decode("https://example.com/"))
        assertNull(ShareQr.decode(qr.encode() + "AAAA"))
        assertNull(ShareQr.decode(qr.encode() + "x".repeat(640)))
        assertFalse(qr.isCurrent(qr.expiresAtMillis + 1))
    }
}
