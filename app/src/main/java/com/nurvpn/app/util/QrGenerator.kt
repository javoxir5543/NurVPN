package com.nurvpn.app.util

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** Matn -> QR bitmap (zxing yordamida). */
object QrGenerator {

    /** QR (40-versiya, xato tuzatish L) sig'dira oladigan eng katta matn ~2953 bayt; xavfsiz chegara. */
    const val MAX_BYTES = 2900

    /**
     * NV-QR-12: avval M (ishonchli), sig'masa L (sig'im ~2331 -> ~2953 bayt). Zich (uzun) kodlar uchun bitmap
     * kattaroq va tinch zona (margin) 4 modul - kamerada o'qilishi osonroq bo'lsin.
     * @param text QR ichiga yoziladigan matn (link, config, URL)
     * @param sizePx kvadrat bitmap o'lchami (piksel)
     * @return Bitmap yoki null (sig'masa / xato bo'lsa)
     */
    fun generate(text: String, sizePx: Int = 768): Bitmap? {
        if (text.isEmpty()) return null
        for (level in arrayOf(ErrorCorrectionLevel.M, ErrorCorrectionLevel.L)) {
            try {
                val dense = level == ErrorCorrectionLevel.L
                val size = if (dense) maxOf(sizePx, 1100) else sizePx
                val hints = mapOf(
                    EncodeHintType.ERROR_CORRECTION to level,
                    EncodeHintType.CHARACTER_SET to "UTF-8",
                    EncodeHintType.MARGIN to (if (dense) 4 else 1)
                )
                val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
                val px = IntArray(size * size)
                for (y in 0 until size) {
                    val row = y * size
                    for (x in 0 until size) px[row + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
                }
                val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                bmp.setPixels(px, 0, size, 0, 0, size, size)
                return bmp
            } catch (_: Throwable) {
                // sig'maydi - keyingi (kattaroq sig'imli) darajaga o'tamiz
            }
        }
        return null
    }
}
