package com.edumedia.printer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EscPosEncoderTest {

    @Test
    fun blankWhitePageReturnsEmptyWhenTrimEnabled() {
        val width = 16
        val height = 16
        val white = IntArray(width * height) { 0xFFFFFFFF.toInt() }

        val bands = EscPosEncoder.encodeRasterBands(
            pixels = white,
            width = width,
            height = height,
            trimWhitespace = true
        )

        assertTrue(bands.isEmpty())
    }

    @Test
    fun encodesGsV0HeaderAndPackedBitsCorrectly() {
        val width = 8
        val height = 2
        // Row 0: alternating black/white (10101010 = 0xAA)
        // Row 1: all black (11111111 = 0xFF)
        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()
        val pixels = intArrayOf(
            black, white, black, white, black, white, black, white,
            black, black, black, black, black, black, black, black
        )

        val bands = EscPosEncoder.encodeRasterBands(
            pixels = pixels,
            width = width,
            height = height,
            trimWhitespace = false,
            bandHeight = 32
        )

        assertEquals(1, bands.size)
        val expected = byteArrayOf(
            0x1D, 0x76, 0x30, 0x00, // GS v 0 m=0
            0x01, 0x00,             // xL=1, xH=0 (1 byte wide = 8 dots)
            0x02, 0x00,             // yL=2, yH=0 (2 rows)
            0xAA.toByte(),          // row 0
            0xFF.toByte()           // row 1
        )
        assertArrayEquals(expected, bands[0])
    }

    @Test
    fun splitsTallImageIntoFixedHeightBands() {
        val width = 384 // 58mm = 48 bytes
        val height = 70
        val pixels = IntArray(width * height) { 0xFF000000.toInt() }

        val bands = EscPosEncoder.encodeRasterBands(
            pixels = pixels,
            width = width,
            height = height,
            trimWhitespace = false,
            bandHeight = 32
        )

        // 70 rows / 32 = 3 bands (32, 32, 6)
        assertEquals(3, bands.size)
        assertEquals(8 + 48 * 32, bands[0].size)
        assertEquals(8 + 48 * 32, bands[1].size)
        assertEquals(8 + 48 * 6, bands[2].size)
    }

    @Test
    fun trimsTrailingBlankPaper() {
        val width = 16
        val height = 200
        val pixels = IntArray(width * height) { 0xFFFFFFFF.toInt() }
        // Draw a single black line at row 10
        for (x in 0 until width) {
            pixels[10 * width + x] = 0xFF000000.toInt()
        }

        val bands = EscPosEncoder.encodeRasterBands(
            pixels = pixels,
            width = width,
            height = height,
            trimWhitespace = true,
            bandHeight = 64
        )

        assertEquals(1, bands.size)
        val encodedRows = (bands[0][6].toInt() and 0xFF) or ((bands[0][7].toInt() and 0xFF) shl 8)
        assertTrue("Expected trimmed rows to be much smaller than 200, got $encodedRows", encodedRows < 30)
    }

    @Test
    fun testPrintContainsInitAndCutWhenEnabled() {
        val bytes = EscPosEncoder.buildTestPrintBytes("RPP02N", feedLines = 3, autoCut = true)
        assertEquals(0x1B.toByte(), bytes[0])
        assertEquals(0x40.toByte(), bytes[1])
        val text = String(bytes, Charsets.ISO_8859_1)
        assertTrue(text.contains("RPP02N"))
        assertEquals(0x1D.toByte(), bytes[bytes.size - 4])
        assertEquals(0x56.toByte(), bytes[bytes.size - 3])
    }
}
