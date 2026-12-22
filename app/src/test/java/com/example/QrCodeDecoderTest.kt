package com.example

import com.example.vpn.QrCodeDecoder
import com.example.vpn.TrustTunnelDeepLink
import com.example.vpn.TrustTunnelProfile
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class QrCodeDecoderTest {

    @Test
    fun roundTrip_ttDeepLinkEncodedAsQr_decodesSuccessfully() {
        val profile = TrustTunnelProfile(
            name = "Frankfurt H2",
            hostname = "vpn.example.com",
            address = "1.2.3.4:443",
            port = 443,
            username = "alice",
            password = "secret"
        )
        val ttUri = TrustTunnelDeepLink.encode(profile)

        val hints = mapOf(
            EncodeHintType.MARGIN to 2,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(ttUri, BarcodeFormat.QR_CODE, 400, 400, hints)
        val width = matrix.width
        val height = matrix.height
        val rowStride = width + 16 // simulate padded CameraX Y-plane stride
        val yPlane = ByteArray(rowStride * height) { 0xFF.toByte() }
        for (y in 0 until height) {
            for (x in 0 until width) {
                yPlane[y * rowStride + x] = if (matrix.get(x, y)) 0x00.toByte() else 0xFF.toByte()
            }
        }

        val decoded = QrCodeDecoder.decodeFromYPlane(yPlane, width, height, rowStride)
        assertNotNull(decoded)
        assertEquals(ttUri, QrCodeDecoder.extractTtLink(decoded))

        val parsed = TrustTunnelDeepLink.parse(decoded!!).getOrThrow()
        assertEquals("vpn.example.com", parsed.hostname)
        assertEquals("Frankfurt H2", parsed.name)
    }

    @Test
    fun roundTrip_invertedDarkModeQr_decodesSuccessfully() {
        val ttUri = TrustTunnelDeepLink.encode(
            TrustTunnelProfile(name = "Dark QR", hostname = "dark.example.com", port = 443)
        )
        val matrix = QRCodeWriter().encode(ttUri, BarcodeFormat.QR_CODE, 320, 320)
        val w = matrix.width
        val h = matrix.height
        val invertedY = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                // White modules on black background (dark theme screenshot)
                invertedY[y * w + x] = if (matrix.get(x, y)) 0xFF.toByte() else 0x00.toByte()
            }
        }

        val decoded = QrCodeDecoder.decodeFromYPlane(invertedY, w, h, w)
        assertEquals(ttUri, QrCodeDecoder.extractTtLink(decoded))
    }

    @Test
    fun extractTtLink_rejectsNonTtPayloads() {
        assertNull(QrCodeDecoder.extractTtLink(null))
        assertNull(QrCodeDecoder.extractTtLink(""))
        assertNull(QrCodeDecoder.extractTtLink("https://example.com"))
        assertNull(QrCodeDecoder.extractTtLink("vless://abc"))
        assertEquals("tt://?abc123", QrCodeDecoder.extractTtLink("  tt://?abc123 \n"))
    }
}
