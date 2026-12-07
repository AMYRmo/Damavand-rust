package com.amyrmo.damavand.lite

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/**
 * QR codes for sharing a profile (3.1.0, PattNG): the link encoded
 * as a black-on-white bitmap. Null when the link cannot be encoded.
 */
object QrShare {

    fun bitmap(link: String, size: Int = 512): Bitmap? {
        return try {
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                // 1.0.20: margin 1 is below the 4-module quiet zone
                // the QR spec requires, and the default error
                // correction (L) made codes harder to scan.
                EncodeHintType.MARGIN to 4,
                EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M,
            )
            val matrix = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, size, size, hints)
            val pixels = IntArray(size * size)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    pixels[y * size + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            null
        }
    }
}
