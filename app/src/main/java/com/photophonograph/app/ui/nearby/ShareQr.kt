package com.photophonograph.app.ui.nearby

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64

internal data class ShareQr(val invite: ShareInvite, val expiresAtMillis: Long) {
    fun isCurrent(now: Long = System.currentTimeMillis()) =
        expiresAtMillis in now..(now + LIFETIME_MS + 60_000)

    fun encode(): String {
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).use {
            it.writeByte(ShareInvite.VERSION)
            it.writeLong(expiresAtMillis)
            invite.write(it)
        }
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())
    }

    fun matrix() = QRCodeWriter().encode(encode(), BarcodeFormat.QR_CODE, 0, 0,
        mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 4))

    companion object {
        const val LIFETIME_MS = 5 * 60_000L
        private const val PREFIX = "photo-phonograph:nearby:"

        fun decode(value: String): ShareQr? = runCatching {
            if (!value.startsWith(PREFIX) || value.length > 640) return null
            val bytes = Base64.getUrlDecoder().decode(value.substring(PREFIX.length))
            DataInputStream(ByteArrayInputStream(bytes)).use {
                require(it.readUnsignedByte() == ShareInvite.VERSION)
                val expires = it.readLong()
                val invite = ShareInvite.read(it)
                require(it.available() == 0)
                ShareQr(invite, expires)
            }
        }.getOrNull()
    }
}
