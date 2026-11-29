package io.github.androidimdad.agypocket.ui.pair

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrDecoderTest {
    private val payload =
        "agypocket://pair?v=1&name=Studio%20Mac&addrs=192.168.1.20:47347,10.0.0.5:47347" +
            "&fp=q3uS0n2x8P0r5s2u9DkqQ6m3W1yQxQv1kR0bZ8eYJ0A&t=Zm9vYmFyYmF6cXV4cXV1eHF1dXhxdXV4cXV1eHF1dXg"

    /** Renders [text] as a QR code into a Y plane with [padding] extra bytes per row. */
    private fun luminance(text: String, size: Int, padding: Int, inverted: Boolean): Pair<ByteArray, Int> {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 4))
        val stride = size + padding
        val data = ByteArray(stride * size) { 0x7F }
        for (y in 0 until size) {
            for (x in 0 until size) {
                val dark = matrix[x, y] != inverted
                data[y * stride + x] = if (dark) 0 else 0xFF.toByte()
            }
        }
        return data to stride
    }

    @Test
    fun decodesAPairingUriWithRowStridePadding() {
        val (data, stride) = luminance(payload, 400, padding = 24, inverted = false)
        assertEquals(payload, QrDecoder().decode(data, stride, 400, 400))
    }

    @Test
    fun decodesLightOnDarkCodes() {
        val (data, stride) = luminance(payload, 400, padding = 0, inverted = true)
        assertEquals(payload, QrDecoder().decode(data, stride, 400, 400))
    }

    @Test
    fun returnsNullWithoutACode() {
        val blank = ByteArray(200 * 200) { 0x40 }
        assertNull(QrDecoder().decode(blank, 200, 200, 200))
        assertNull(QrDecoder().decode(ByteArray(10), 200, 200, 200))
    }
}
