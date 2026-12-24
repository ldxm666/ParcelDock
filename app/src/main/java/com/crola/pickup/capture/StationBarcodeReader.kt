package com.crola.pickup.capture

import com.crola.pickup.model.CainiaoStationCode
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.oned.Code128Reader

/** Local Code 128 decoding for a single frame requested by the floating capture button. */
internal object StationBarcodeReader {
    fun read(width: Int, height: Int, pixels: IntArray): String? {
        if (width < 64 || height <= 0 || width.toLong() * height > pixels.size) return null
        val image = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width, height, pixels)))
        return try {
            Code128Reader().decode(image, mapOf(DecodeHintType.TRY_HARDER to true))
                .text.takeIf { CainiaoStationCode.accepts(it, "screen_barcode") }
        } catch (_: ReaderException) {
            null
        }
    }
}
