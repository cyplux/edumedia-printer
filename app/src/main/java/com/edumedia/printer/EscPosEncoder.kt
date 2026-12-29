package com.edumedia.printer

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin ESC/POS encoder for 58mm/80mm thermal printers.
 * Converts ARGB pixel buffers into GS v 0 raster bit-image bands so it works
 * identically across all ESC/POS compatible mini Bluetooth thermal printers.
 */
object EscPosEncoder {

    const val DEFAULT_BAND_HEIGHT = 32

    /** ESC @ — Initialize printer */
    fun initCommand(): ByteArray = byteArrayOf(0x1B, 0x40)

    /** Line feed N times */
    fun feedLinesCommand(lines: Int): ByteArray {
        val count = lines.coerceAtLeast(0)
        return ByteArray(count) { 0x0A }
    }

    /** GS V 66 0 — Feed paper and partial cut (ignored by printers without a cutter) */
    fun cutCommand(): ByteArray = byteArrayOf(0x1D, 0x56, 0x42, 0x00)

    /**
     * Converts an ARGB_8888 pixel array into a list of ESC/POS `GS v 0` raster bands.
     * Splitting into small bands (default 32 rows) prevents internal buffer overflow
     * on low-RAM Bluetooth mini thermal printers.
     */
    fun encodeRasterBands(
        pixels: IntArray,
        width: Int,
        height: Int,
        threshold: Int = PrintPrefs.DEFAULT_THRESHOLD,
        useDithering: Boolean = false,
        trimWhitespace: Boolean = true,
        bandHeight: Int = DEFAULT_BAND_HEIGHT
    ): List<ByteArray> {
        if (width <= 0 || height <= 0 || pixels.size < width * height) {
            return emptyList()
        }

        // Convert ARGB pixels to luminance 0..255 (composited over white background)
        val gray = FloatArray(width * height)
        for (i in 0 until width * height) {
            val argb = pixels[i]
            val a = (argb ushr 24) and 0xFF
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF

            val lum = if (a == 255) {
                0.299f * r + 0.587f * g + 0.114f * b
            } else {
                val alpha = a / 255f
                val compR = r * alpha + 255f * (1f - alpha)
                val compG = g * alpha + 255f * (1f - alpha)
                val compB = b * alpha + 255f * (1f - alpha)
                0.299f * compR + 0.587f * compG + 0.114f * compB
            }
            gray[i] = lum
        }

        // Determine active vertical bounds if auto-trim is enabled
        var topRow = 0
        var bottomRow = height - 1
        if (trimWhitespace) {
            var firstDark = -1
            var lastDark = -1
            val contentCutoff = threshold.toFloat().coerceAtLeast(220f)
            for (y in 0 until height) {
                val rowOffset = y * width
                var hasContent = false
                for (x in 0 until width) {
                    if (gray[rowOffset + x] < contentCutoff) {
                        hasContent = true
                        break
                    }
                }
                if (hasContent) {
                    if (firstDark == -1) firstDark = y
                    lastDark = y
                }
            }
            if (firstDark == -1) {
                // Entire page is blank white
                return emptyList()
            }
            topRow = (firstDark - 6).coerceAtLeast(0)
            bottomRow = (lastDark + 8).coerceAtMost(height - 1)
        }

        val activeHeight = bottomRow - topRow + 1
        val mono = BooleanArray(width * activeHeight)

        if (useDithering) {
            // Floyd-Steinberg error diffusion on the cropped region
            val work = FloatArray(width * activeHeight)
            for (y in 0 until activeHeight) {
                System.arraycopy(gray, (topRow + y) * width, work, y * width, width)
            }
            val cutoff = threshold.toFloat()
            for (y in 0 until activeHeight) {
                val rowIdx = y * width
                for (x in 0 until width) {
                    val idx = rowIdx + x
                    val oldVal = work[idx]
                    val isBlack = oldVal < cutoff
                    mono[idx] = isBlack
                    val newVal = if (isBlack) 0f else 255f
                    val err = oldVal - newVal

                    if (x + 1 < width) work[idx + 1] += err * (7f / 16f)
                    if (y + 1 < activeHeight) {
                        val nextRow = idx + width
                        if (x > 0) work[nextRow - 1] += err * (3f / 16f)
                        work[nextRow] += err * (5f / 16f)
                        if (x + 1 < width) work[nextRow + 1] += err * (1f / 16f)
                    }
                }
            }
        } else {
            val cutoff = threshold.toFloat()
            for (y in 0 until activeHeight) {
                val srcOffset = (topRow + y) * width
                val dstOffset = y * width
                for (x in 0 until width) {
                    mono[dstOffset + x] = gray[srcOffset + x] < cutoff
                }
            }
        }

        val widthBytes = (width + 7) / 8
        val xL = (widthBytes and 0xFF).toByte()
        val xH = ((widthBytes ushr 8) and 0xFF).toByte()
        val safeBandHeight = bandHeight.coerceAtLeast(1)

        val bands = mutableListOf<ByteArray>()
        var yStart = 0
        while (yStart < activeHeight) {
            val rowsInBand = minOf(safeBandHeight, activeHeight - yStart)
            val yL = (rowsInBand and 0xFF).toByte()
            val yH = ((rowsInBand ushr 8) and 0xFF).toByte()

            val bandData = ByteArray(8 + widthBytes * rowsInBand)
            // GS v 0 m xL xH yL yH
            bandData[0] = 0x1D
            bandData[1] = 0x76
            bandData[2] = 0x30
            bandData[3] = 0x00 // normal mode (1x1)
            bandData[4] = xL
            bandData[5] = xH
            bandData[6] = yL
            bandData[7] = yH

            var outPos = 8
            for (dy in 0 until rowsInBand) {
                val rowOffset = (yStart + dy) * width
                for (bx in 0 until widthBytes) {
                    var packed = 0
                    val baseX = bx * 8
                    for (bit in 0 until 8) {
                        val px = baseX + bit
                        if (px < width && mono[rowOffset + px]) {
                            packed = packed or (1 shl (7 - bit))
                        }
                    }
                    bandData[outPos++] = packed.toByte()
                }
            }
            bands.add(bandData)
            yStart += rowsInBand
        }

        return bands
    }

    /**
     * Generates a clean, zero-watermark ESC/POS test receipt to verify Bluetooth connectivity.
     */
    fun buildTestPrintBytes(printerName: String, feedLines: Int, autoCut: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        // ESC @ (init)
        out.write(initCommand())
        // Center align: ESC a 1
        out.write(byteArrayOf(0x1B, 0x61, 0x01))
        // Bold ON: ESC E 1
        out.write(byteArrayOf(0x1B, 0x45, 0x01))
        out.write("EDUMEDIA PRINTER\n".toByteArray(StandardCharsets.US_ASCII))
        // Bold OFF: ESC E 0
        out.write(byteArrayOf(0x1B, 0x45, 0x00))
        out.write("Tes Koneksi Berhasil!\n".toByteArray(StandardCharsets.US_ASCII))
        out.write("--------------------------------\n".toByteArray(StandardCharsets.US_ASCII))
        // Left align: ESC a 0
        out.write(byteArrayOf(0x1B, 0x61, 0x00))
        out.write("Printer : $printerName\n".toByteArray(StandardCharsets.US_ASCII))
        out.write("Status  : Siap cetak dari Chrome\n".toByteArray(StandardCharsets.US_ASCII))
        out.write("Watermark: TIDAK ADA (100% Gratis)\n".toByteArray(StandardCharsets.US_ASCII))
        out.write("--------------------------------\n".toByteArray(StandardCharsets.US_ASCII))
        out.write(feedLinesCommand(feedLines.coerceAtLeast(3)))
        if (autoCut) {
            out.write(cutCommand())
        }
        return out.toByteArray()
    }
}
