package com.businesscard.scanner.util

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * ZXing を用いたオフライン QR コード生成ユーティリティ。
 */
object QrCodeUtils {

    suspend fun generateQrBitmap(content: String, size: Int = 512): Bitmap = withContext(Dispatchers.Default) {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.MARGIN to 1
        )
        val bits = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565).also { bmp ->
            val pixels = IntArray(size * size) { i ->
                if (bits[i % size, i / size]) Color.BLACK else Color.WHITE
            }
            bmp.setPixels(pixels, 0, size, 0, 0, size, size)
        }
    }
}
