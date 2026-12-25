package com.guvenlik.kamera

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

object QrUtil {
    const val PREFIX = "GKCAM:"

    /** Oda kodunu QR bitmap'e çevirir. */
    fun make(roomCode: String, size: Int = 640): Bitmap {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 1
        )
        val matrix = QRCodeWriter().encode(PREFIX + roomCode, BarcodeFormat.QR_CODE, size, size, hints)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) for (y in 0 until size) {
            bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
        }
        return bmp
    }

    /** Taranan metinden oda kodunu ayıkla. */
    fun parse(scanned: String): String {
        val s = scanned.trim()
        val raw = if (s.startsWith(PREFIX)) s.substring(PREFIX.length) else s
        return raw.filter { it.isLetterOrDigit() }
    }
}
