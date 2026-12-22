package com.example.vpn

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer

object QrCodeDecoder {
    private const val MAX_IMAGE_DIMENSION = 1600

    private val decodeHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.CHARACTER_SET to "UTF-8"
    )

    fun extractTtLink(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        return trimmed.takeIf { it.startsWith("tt://", ignoreCase = true) }
    }

    /**
     * Decodes a QR code from a CameraX YUV_420_888 Y-plane buffer.
     * Tightly repacks rows when [rowStride] differs from [width] so drivers that omit
     * trailing padding on the final row never trigger bounds errors.
     */
    fun decodeFromYPlane(
        yData: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int
    ): String? {
        if (width <= 0 || height <= 0 || yData.isEmpty()) return null
        val tight = if (rowStride == width && yData.size >= width * height) {
            yData
        } else {
            val out = ByteArray(width * height)
            for (row in 0 until height) {
                val srcOffset = row * rowStride
                val available = (yData.size - srcOffset).coerceAtLeast(0)
                val copyLen = minOf(width, available)
                if (copyLen > 0) {
                    System.arraycopy(yData, srcOffset, out, row * width, copyLen)
                }
            }
            out
        }

        val source = PlanarYUVLuminanceSource(
            tight,
            width,
            height,
            0,
            0,
            width,
            height,
            false
        )
        return decodeSource(source)
    }

    fun decodeFromBitmap(bitmap: Bitmap): String? {
        val scaled = scaleDownIfNeeded(bitmap)
        return try {
            val width = scaled.width
            val height = scaled.height
            val pixels = IntArray(width * height)
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
            val source = RGBLuminanceSource(width, height, pixels)
            decodeSource(source)
        } finally {
            if (scaled !== bitmap) {
                scaled.recycle()
            }
        }
    }

    fun decodeFromUri(context: Context, uri: Uri): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return null

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / sampleSize > MAX_IMAGE_DIMENSION * 2 ||
            bounds.outHeight / sampleSize > MAX_IMAGE_DIMENSION * 2
        ) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        return try {
            decodeFromBitmap(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeSource(source: LuminanceSource): String? {
        val reader = MultiFormatReader().apply { setHints(decodeHints) }
        val candidates = listOf(
            source,
            source.invert()
        )
        for (candidate in candidates) {
            try {
                return reader.decodeWithState(BinaryBitmap(HybridBinarizer(candidate))).text
            } catch (_: NotFoundException) {
                // Fallback to GlobalHistogramBinarizer below
            } finally {
                reader.reset()
            }

            try {
                return reader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(candidate))).text
            } catch (_: NotFoundException) {
                // Try next candidate
            } finally {
                reader.reset()
            }
        }
        return null
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap): Bitmap {
        val maxSide = maxOf(bitmap.width, bitmap.height)
        if (maxSide <= MAX_IMAGE_DIMENSION) return bitmap
        val ratio = MAX_IMAGE_DIMENSION.toFloat() / maxSide.toFloat()
        val targetW = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val targetH = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }
}
