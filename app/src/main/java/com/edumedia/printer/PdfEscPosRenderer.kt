package com.edumedia.printer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import kotlin.math.roundToInt

/**
 * Renders PDF pages from Android PrintFramework into scaled Bitmaps
 * and encodes them into ESC/POS raster bands.
 */
object PdfEscPosRenderer {

    fun renderPdfToRasterBands(
        pdfFile: File,
        targetWidthDots: Int,
        threshold: Int,
        useDithering: Boolean,
        trimWhitespace: Boolean,
        isCancelled: () -> Boolean = { false }
    ): List<ByteArray> {
        val allBands = mutableListOf<ByteArray>()
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                for (pageIndex in 0 until renderer.pageCount) {
                    if (isCancelled()) break
                    renderer.openPage(pageIndex).use { page ->
                        val pageWidth = page.width.coerceAtLeast(1)
                        val pageHeight = page.height.coerceAtLeast(1)
                        val scale = targetWidthDots.toFloat() / pageWidth.toFloat()
                        val targetHeight = (pageHeight * scale).roundToInt().coerceAtLeast(1)

                        val bitmap = Bitmap.createBitmap(
                            targetWidthDots,
                            targetHeight,
                            Bitmap.Config.ARGB_8888
                        )
                        try {
                            // PDF background is transparent by default; paint white first
                            Canvas(bitmap).drawColor(Color.WHITE)
                            page.render(
                                bitmap,
                                null,
                                null,
                                PdfRenderer.Page.RENDER_MODE_FOR_PRINT
                            )

                            val pixels = IntArray(targetWidthDots * targetHeight)
                            bitmap.getPixels(
                                pixels,
                                0,
                                targetWidthDots,
                                0,
                                0,
                                targetWidthDots,
                                targetHeight
                            )

                            val pageBands = EscPosEncoder.encodeRasterBands(
                                pixels = pixels,
                                width = targetWidthDots,
                                height = targetHeight,
                                threshold = threshold,
                                useDithering = useDithering,
                                trimWhitespace = trimWhitespace
                            )
                            allBands.addAll(pageBands)
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            }
        }
        return allBands
    }
}
