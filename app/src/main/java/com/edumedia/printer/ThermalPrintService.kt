package com.edumedia.printer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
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
 * Android PrintService that exposes paired Bluetooth thermal printers directly
 * inside Chrome's native Print dialog (window.print()) with zero watermarks.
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
        val printerId = printJob.info.printerId
        val deviceAddress = printerId?.localId

        if (deviceAddress.isNullOrBlank()) {
            printJob.fail("Alamat Bluetooth printer tidak valid.")
            return
        }

        if (!hasBluetoothConnectPermission()) {
            printJob.fail("Izin Bluetooth belum diberikan. Buka aplikasi Edumedia Printer terlebih dahulu.")
            return
        }

        val sourcePfd = printJob.document.data
        if (sourcePfd == null) {
            printJob.fail("Dokumen cetak kosong.")
            return
        }

        // Duplicate FD so we can safely read it off the main thread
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
        val mediaWidthMils = printJob.info.attributes.mediaSize?.widthMils ?: 2283
        val targetWidthDots = when (prefs.paperWidthMode) {
            PaperWidthMode.MM_58 -> PrintPrefs.DOTS_58MM
            PaperWidthMode.MM_80 -> PrintPrefs.DOTS_80MM
            PaperWidthMode.AUTO -> {
                // 2600 mils ~= 66 mm; anything wider is treated as 80mm paper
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
            val tempPdf = File(cacheDir, "job_${System.currentTimeMillis()}.pdf")
            try {
                dupPfd.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { input ->
                        FileOutputStream(tempPdf).use { output ->
                            input.copyTo(output)
                        }
                    }
                }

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
                Log.e(TAG, "Print job failed", e)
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
            if (!hasBluetoothConnectPermission()) {
                return
            }

            val adapter = BluetoothPrinterClient.getAdapter(this@ThermalPrintService) ?: return
            if (!adapter.isEnabled) {
                return
            }

            val prefs = PrintPrefs(this@ThermalPrintService)
            val bonded = adapter.bondedDevices.orEmpty()
                .filter { device ->
                    prefs.isAddressSelected(
                        address = device.address,
                        fallbackLikelyPrinter = BluetoothDeviceFilter.isLikelyThermalPrinter(device)
                    )
                }
                .sortedBy { it.name.orEmpty().lowercase() }

            val list = mutableListOf<PrinterInfo>()
            for (device in bonded) {
                val printerId = generatePrinterId(device.address)
                val displayName = device.name?.takeIf { it.isNotBlank() } ?: device.address
                val info = PrinterInfo.Builder(
                    printerId,
                    displayName,
                    PrinterInfo.STATUS_IDLE
                )
                    .setDescription("Edumedia Printer (${device.address})")
                    .setCapabilities(buildCapabilities(printerId))
                    .build()

                discoveredPrinters[printerId] = info
                list.add(info)
            }

            if (list.isNotEmpty()) {
                addPrinters(list)
            }
        }

        override fun onStopPrinterDiscovery() {
            // No continuous radio scan needed; we read paired Bluetooth devices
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

            // Reconstruct printer info if Android kept a cached PrinterId from earlier
            if (!hasBluetoothConnectPermission()) return
            val adapter = BluetoothPrinterClient.getAdapter(this@ThermalPrintService) ?: return
            val address = printerId.localId
            val device = adapter.bondedDevices.orEmpty().firstOrNull { it.address == address }
            val prefs = PrintPrefs(this@ThermalPrintService)
            val isEnabled = device != null && prefs.isAddressSelected(
                address = device.address,
                fallbackLikelyPrinter = BluetoothDeviceFilter.isLikelyThermalPrinter(device)
            )
            if (!isEnabled) {
                removePrinters(listOf(printerId))
                return
            }

            val name = device?.name?.takeIf { it.isNotBlank() } ?: address
            val status = if (adapter.isEnabled) {
                PrinterInfo.STATUS_IDLE
            } else {
                PrinterInfo.STATUS_UNAVAILABLE
            }

            val info = PrinterInfo.Builder(printerId, name, status)
                .setDescription("Edumedia Printer ($address)")
                .setCapabilities(buildCapabilities(printerId))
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

        private fun buildCapabilities(printerId: PrinterId): PrinterCapabilitiesInfo {
            val resolution203 = PrintAttributes.Resolution(
                "203dpi",
                "203 dpi (Termal)",
                203,
                203
            )

            // 58 mm = 2283 mils; 80 mm = 3150 mils; 297 mm = 11693 mils; 150 mm = 5906 mils
            val media58Roll = PrintAttributes.MediaSize(
                "THERMAL_58MM_ROLL",
                "58 mm Struk (Otomatis Potong Kosong)",
                2283,
                11693
            )
            val media58Short = PrintAttributes.MediaSize(
                "THERMAL_58MM_SHORT",
                "58 mm Pendek (150 mm)",
                2283,
                5906
            )
            val media80Roll = PrintAttributes.MediaSize(
                "THERMAL_80MM_ROLL",
                "80 mm Struk",
                3150,
                11693
            )

            val prefs = PrintPrefs(this@ThermalPrintService)
            val defaultIs80 = prefs.paperWidthMode == PaperWidthMode.MM_80

            return PrinterCapabilitiesInfo.Builder(printerId)
                .addMediaSize(media58Roll, !defaultIs80)
                .addMediaSize(media58Short, false)
                .addMediaSize(media80Roll, defaultIs80)
                .addResolution(resolution203, true)
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .setColorModes(
                    PrintAttributes.COLOR_MODE_MONOCHROME or PrintAttributes.COLOR_MODE_COLOR,
                    PrintAttributes.COLOR_MODE_MONOCHROME
                )
                .build()
        }
    }

    companion object {
        private const val TAG = "ThermalPrintService"
    }
}
