package com.edumedia.printer

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PrintAttributes
import android.print.PrintJobId
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android PrintService that exposes:
 * 1. Selected Bluetooth thermal printers (58mm/80mm ESC/POS)
 * 2. Selected Windows PC printers over WiFi/LAN (e.g., Epson L120 for A4/A5)
 * directly inside Chrome's native Print dialog (window.print()) with zero watermarks.
 */
class ThermalPrintService : PrintService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val printExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val activeCancellations = ConcurrentHashMap<PrintJobId, AtomicBoolean>()

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession {
        return ThermalPrinterDiscoverySession()
    }

    override fun onPrintJobQueued(printJob: PrintJob) {
        val jobId = printJob.id
        val localId = printJob.info.printerId?.localId

        if (localId.isNullOrBlank()) {
            printJob.fail("ID printer tidak valid.")
            return
        }

        val isPcPrinter = localId.startsWith(PC_PRINTER_PREFIX)
        if (!isPcPrinter && !hasBluetoothConnectPermission()) {
            printJob.fail("Izin Bluetooth belum diberikan. Buka aplikasi Edumedia Printer terlebih dahulu.")
            return
        }

        val sourcePfd = printJob.document.data
        if (sourcePfd == null) {
            printJob.fail("Dokumen cetak kosong.")
            return
        }

        val dupPfd = try {
            ParcelFileDescriptor.dup(sourcePfd.fileDescriptor)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to dup print document FD", e)
            printJob.fail("Gagal membaca dokumen cetak.")
            return
        }

        if (!printJob.start()) {
            runCatching { dupPfd.close() }
            return
        }

        val cancelFlag = AtomicBoolean(false)
        activeCancellations[jobId] = cancelFlag

        val prefs = PrintPrefs(this)
        val copies = printJob.info.copies.coerceAtLeast(1)
        val mediaSize = printJob.info.attributes.mediaSize

        if (isPcPrinter) {
            val pcPrinterName = localId.removePrefix(PC_PRINTER_PREFIX)
            val host = prefs.pcServerHost
            val port = prefs.pcServerPort
            val paper = detectStandardPaper(mediaSize)
            val landscape = mediaSize != null && !mediaSize.isPortrait

            printExecutor.execute {
                val tempPdf = File(cacheDir, "pc_job_${System.currentTimeMillis()}.pdf")
                try {
                    if (host.isBlank()) {
                        finishFailed(printJob, jobId, "IP PC belum diatur di aplikasi Edumedia Printer.")
                        return@execute
                    }
                    copyPfdToFile(dupPfd, tempPdf)
                    if (cancelFlag.get()) {
                        finishCancelled(printJob, jobId)
                        return@execute
                    }
                    NetworkPrinterClient.printPdfToPc(
                        pdfFile = tempPdf,
                        hostOrCode = host,
                        port = port,
                        printerName = pcPrinterName,
                        paper = paper,
                        landscape = landscape,
                        copies = copies,
                        isCancelled = { cancelFlag.get() }
                    )
                    if (cancelFlag.get()) {
                        finishCancelled(printJob, jobId)
                    } else {
                        finishCompleted(printJob, jobId)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "PC network print job failed", e)
                    finishFailed(
                        printJob,
                        jobId,
                        e.message ?: "Gagal mencetak ke printer PC ($pcPrinterName)."
                    )
                } finally {
                    runCatching { tempPdf.delete() }
                }
            }
            return
        }

        // Bluetooth thermal printer job
        val deviceAddress = localId
        val mediaWidthMils = mediaSize?.widthMils ?: 2283
        val targetWidthDots = when (prefs.paperWidthMode) {
            PaperWidthMode.MM_58 -> PrintPrefs.DOTS_58MM
            PaperWidthMode.MM_80 -> PrintPrefs.DOTS_80MM
            PaperWidthMode.AUTO -> {
                if (mediaWidthMils > 2600) PrintPrefs.DOTS_80MM else PrintPrefs.DOTS_58MM
            }
        }
        val threshold = prefs.threshold
        val useDithering = prefs.useDithering
        val trimWhitespace = prefs.trimWhitespace
        val feedLines = prefs.feedLines
        val autoCut = prefs.autoCut
        val bandDelayMs = prefs.bandDelayMs

        printExecutor.execute {
            val tempPdf = File(cacheDir, "bt_job_${System.currentTimeMillis()}.pdf")
            try {
                copyPfdToFile(dupPfd, tempPdf)
                if (cancelFlag.get()) {
                    finishCancelled(printJob, jobId)
                    return@execute
                }

                val bands = PdfEscPosRenderer.renderPdfToRasterBands(
                    pdfFile = tempPdf,
                    targetWidthDots = targetWidthDots,
                    threshold = threshold,
                    useDithering = useDithering,
                    trimWhitespace = trimWhitespace,
                    isCancelled = { cancelFlag.get() }
                )

                if (cancelFlag.get()) {
                    finishCancelled(printJob, jobId)
                    return@execute
                }

                if (bands.isEmpty()) {
                    finishFailed(printJob, jobId, "Halaman cetak kosong.")
                    return@execute
                }

                for (copyIndex in 0 until copies) {
                    if (cancelFlag.get()) {
                        finishCancelled(printJob, jobId)
                        return@execute
                    }
                    BluetoothPrinterClient.sendBands(
                        context = this,
                        deviceAddress = deviceAddress,
                        bands = bands,
                        feedLines = feedLines,
                        autoCut = autoCut,
                        bandDelayMs = bandDelayMs,
                        isCancelled = { cancelFlag.get() }
                    )
                }

                if (cancelFlag.get()) {
                    finishCancelled(printJob, jobId)
                } else {
                    finishCompleted(printJob, jobId)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Bluetooth print job failed", e)
                finishFailed(
                    printJob,
                    jobId,
                    e.message ?: "Gagal mencetak ke printer Bluetooth."
                )
            } finally {
                runCatching { tempPdf.delete() }
            }
        }
    }

    override fun onRequestCancelPrintJob(printJob: PrintJob) {
        val jobId = printJob.id
        activeCancellations[jobId]?.set(true)
        if (!printJob.isCompleted && !printJob.isFailed && !printJob.isCancelled) {
            printJob.cancel()
        }
        activeCancellations.remove(jobId)
    }

    override fun onDestroy() {
        super.onDestroy()
        printExecutor.shutdownNow()
    }

    private fun copyPfdToFile(dupPfd: ParcelFileDescriptor, target: File) {
        dupPfd.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output)
                }
            }
        }
    }

    private fun detectStandardPaper(mediaSize: PrintAttributes.MediaSize?): String {
        if (mediaSize == null) return "A4"
        val id = mediaSize.id.uppercase()
        if (id.contains("A5")) return "A5"
        if (id.contains("LETTER")) return "LETTER"
        val shortSide = minOf(mediaSize.widthMils, mediaSize.heightMils)
        // A5 short side is ~5827 mils (148mm); A4 short side is ~8268 mils (210mm)
        return if (shortSide in 5000..6500) "A5" else "A4"
    }

    private fun finishCompleted(printJob: PrintJob, jobId: PrintJobId) {
        mainHandler.post {
            activeCancellations.remove(jobId)
            if (printJob.isStarted) {
                printJob.complete()
            }
        }
    }

    private fun finishCancelled(printJob: PrintJob, jobId: PrintJobId) {
        mainHandler.post {
            activeCancellations.remove(jobId)
            if (!printJob.isCompleted && !printJob.isFailed && !printJob.isCancelled) {
                printJob.cancel()
            }
        }
    }

    private fun finishFailed(printJob: PrintJob, jobId: PrintJobId, reason: String) {
        mainHandler.post {
            activeCancellations.remove(jobId)
            if (printJob.isStarted || printJob.isQueued) {
                printJob.fail(reason)
            }
        }
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private inner class ThermalPrinterDiscoverySession : PrinterDiscoverySession() {

        private val discoveredPrinters = LinkedHashMap<PrinterId, PrinterInfo>()

        @SuppressLint("MissingPermission")
        override fun onStartPrinterDiscovery(priorityList: MutableList<PrinterId>) {
            discoveredPrinters.clear()
            val prefs = PrintPrefs(this@ThermalPrintService)
            val list = mutableListOf<PrinterInfo>()

            // 1. Add selected Bluetooth thermal printers
            if (hasBluetoothConnectPermission()) {
                val adapter = BluetoothPrinterClient.getAdapter(this@ThermalPrintService)
                if (adapter != null && adapter.isEnabled) {
                    val bonded = adapter.bondedDevices.orEmpty()
                        .filter { device ->
                            prefs.isAddressSelected(
                                address = device.address,
                                fallbackLikelyPrinter = BluetoothDeviceFilter.isLikelyThermalPrinter(device)
                            )
                        }
                        .sortedBy { it.name.orEmpty().lowercase() }

                    for (device in bonded) {
                        val printerId = generatePrinterId(device.address)
                        val displayName = device.name?.takeIf { it.isNotBlank() } ?: device.address
                        val info = PrinterInfo.Builder(
                            printerId,
                            displayName,
                            PrinterInfo.STATUS_IDLE
                        )
                            .setDescription("Bluetooth Termal (${device.address})")
                            .setCapabilities(buildThermalCapabilities(printerId))
                            .build()

                        discoveredPrinters[printerId] = info
                        list.add(info)
                    }
                }
            }

            // 2. Add selected Windows PC network printers (e.g., Epson L120)
            val pcHost = prefs.pcServerHost
            if (pcHost.isNotBlank()) {
                val pcPrinters = prefs.selectedPcPrinters.sortedBy { it.lowercase() }
                for (pcName in pcPrinters) {
                    val printerId = generatePrinterId("$PC_PRINTER_PREFIX$pcName")
                    val info = PrinterInfo.Builder(
                        printerId,
                        pcName,
                        PrinterInfo.STATUS_IDLE
                    )
                        .setDescription("Printer PC ($pcHost)")
                        .setCapabilities(buildPcDocumentCapabilities(printerId))
                        .build()

                    discoveredPrinters[printerId] = info
                    list.add(info)
                }
            }

            if (list.isNotEmpty()) {
                addPrinters(list)
            }
        }

        override fun onStopPrinterDiscovery() {
            // No continuous scan needed
        }

        override fun onValidatePrinters(printerIds: MutableList<PrinterId>) {
            val valid = printerIds.mapNotNull { discoveredPrinters[it] }
            if (valid.isNotEmpty()) {
                addPrinters(valid)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onStartPrinterStateTracking(printerId: PrinterId) {
            val existing = discoveredPrinters[printerId]
            if (existing != null) {
                addPrinters(listOf(existing))
                return
            }

            val prefs = PrintPrefs(this@ThermalPrintService)
            val localId = printerId.localId

            if (localId.startsWith(PC_PRINTER_PREFIX)) {
                val pcName = localId.removePrefix(PC_PRINTER_PREFIX)
                val pcHost = prefs.pcServerHost
                if (pcHost.isBlank() || !prefs.selectedPcPrinters.contains(pcName)) {
                    removePrinters(listOf(printerId))
                    return
                }
                val info = PrinterInfo.Builder(printerId, pcName, PrinterInfo.STATUS_IDLE)
                    .setDescription("Printer PC ($pcHost)")
                    .setCapabilities(buildPcDocumentCapabilities(printerId))
                    .build()
                discoveredPrinters[printerId] = info
                addPrinters(listOf(info))
                return
            }

            if (!hasBluetoothConnectPermission()) return
            val adapter = BluetoothPrinterClient.getAdapter(this@ThermalPrintService) ?: return
            val device = adapter.bondedDevices.orEmpty().firstOrNull { it.address == localId }
            val isEnabled = device != null && prefs.isAddressSelected(
                address = device.address,
                fallbackLikelyPrinter = BluetoothDeviceFilter.isLikelyThermalPrinter(device)
            )
            if (!isEnabled) {
                removePrinters(listOf(printerId))
                return
            }

            val name = device?.name?.takeIf { it.isNotBlank() } ?: localId
            val status = if (adapter.isEnabled) {
                PrinterInfo.STATUS_IDLE
            } else {
                PrinterInfo.STATUS_UNAVAILABLE
            }

            val info = PrinterInfo.Builder(printerId, name, status)
                .setDescription("Bluetooth Termal ($localId)")
                .setCapabilities(buildThermalCapabilities(printerId))
                .build()
            discoveredPrinters[printerId] = info
            addPrinters(listOf(info))
        }

        override fun onStopPrinterStateTracking(printerId: PrinterId) {
            // Nothing to release
        }

        override fun onDestroy() {
            discoveredPrinters.clear()
        }

        private fun buildThermalCapabilities(printerId: PrinterId): PrinterCapabilitiesInfo {
            val resolution203 = PrintAttributes.Resolution(
                "203dpi",
                "203 dpi (Termal)",
                203,
                203
            )

            val media58Short = PrintAttributes.MediaSize(
                "THERMAL_58MM_SHORT",
                "58 mm Pendek (150 mm)",
                2283,
                5906
            )
            val media58Roll = PrintAttributes.MediaSize(
                "THERMAL_58MM_ROLL",
                "58 mm Struk Panjang (297 mm)",
                2283,
                11693
            )
            val media80Roll = PrintAttributes.MediaSize(
                "THERMAL_80MM_ROLL",
                "80 mm Struk",
                3150,
                11693
            )

            val prefs = PrintPrefs(this@ThermalPrintService)
            val builder = PrinterCapabilitiesInfo.Builder(printerId)
                .addResolution(resolution203, true)
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .setColorModes(
                    PrintAttributes.COLOR_MODE_MONOCHROME or PrintAttributes.COLOR_MODE_COLOR,
                    PrintAttributes.COLOR_MODE_MONOCHROME
                )

            when (prefs.paperWidthMode) {
                PaperWidthMode.MM_58 -> {
                    builder.addMediaSize(media58Short, true)
                }
                PaperWidthMode.MM_80 -> {
                    builder.addMediaSize(media80Roll, true)
                }
                PaperWidthMode.AUTO -> {
                    builder.addMediaSize(media58Short, true)
                    builder.addMediaSize(media58Roll, false)
                    builder.addMediaSize(media80Roll, false)
                }
            }

            return builder.build()
        }

        private fun buildPcDocumentCapabilities(printerId: PrinterId): PrinterCapabilitiesInfo {
            val resolution300 = PrintAttributes.Resolution(
                "300dpi",
                "300 dpi (Faktur/Dokumen)",
                300,
                300
            )

            return PrinterCapabilitiesInfo.Builder(printerId)
                .addMediaSize(PrintAttributes.MediaSize.ISO_A4, true)
                .addMediaSize(PrintAttributes.MediaSize.ISO_A5, false)
                .addMediaSize(PrintAttributes.MediaSize.NA_LETTER, false)
                .addResolution(resolution300, true)
                .setMinMargins(PrintAttributes.Margins(150, 150, 150, 150))
                .setColorModes(
                    PrintAttributes.COLOR_MODE_COLOR or PrintAttributes.COLOR_MODE_MONOCHROME,
                    PrintAttributes.COLOR_MODE_COLOR
                )
                .build()
        }
    }

    companion object {
        private const val TAG = "ThermalPrintService"
        const val PC_PRINTER_PREFIX = "pc:"
    }
}
