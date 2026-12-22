package com.flylink.desktop.account

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * QR module rows for a payload the user must scan (recharge
 * payment entry, gift claim link, TOTP enrollment). Returns rows
 * of '1' (dark) / '0' (light) without quiet zone; the UI adds
 * the margin. The payload itself is never logged. Null when the
 * payload cannot be encoded (too long) — the UI then says so
 * honestly instead of drawing a broken code.
 */
fun qrRows(payload: String): List<String>? {
    if (payload.isBlank()) return null
    return try {
        val matrix = QRCodeWriter().encode(
            payload,
            BarcodeFormat.QR_CODE,
            0,
            0,
            mapOf(
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.MARGIN to 0,
            ),
        )
        (0 until matrix.height).map { y ->
            buildString(matrix.width) {
                for (x in 0 until matrix.width) {
                    append(if (matrix[x, y]) '1' else '0')
                }
            }
        }
    } catch (_: Exception) {
        null
    }
}
