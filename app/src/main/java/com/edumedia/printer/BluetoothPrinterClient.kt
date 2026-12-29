package com.edumedia.printer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/**
 * Handles Classic Bluetooth (SPP / RFCOMM) connections to ESC/POS thermal printers.
 * Uses chunked writes + optional inter-band pacing to prevent buffer overflows on
 * budget 58mm/80mm mini thermal printers.
 */
object BluetoothPrinterClient {

    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private const val WRITE_CHUNK_SIZE = 512

    fun getAdapter(context: Context): BluetoothAdapter? {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }

    @SuppressLint("MissingPermission")
    fun sendBands(
        context: Context,
        deviceAddress: String,
        bands: List<ByteArray>,
        feedLines: Int,
        autoCut: Boolean,
        bandDelayMs: Int,
        isCancelled: () -> Boolean = { false }
    ) {
        val adapter = getAdapter(context)
            ?: throw IOException("Bluetooth tidak tersedia di perangkat ini.")
        if (!adapter.isEnabled) {
            throw IOException("Bluetooth belum aktif. Nyalakan Bluetooth terlebih dahulu.")
        }

        val device = adapter.getRemoteDevice(deviceAddress)
        connectSocket(adapter, device).use { socket ->
            val out = socket.outputStream
            writeChunked(out, EscPosEncoder.initCommand(), isCancelled)

            for (band in bands) {
                if (isCancelled()) return
                writeChunked(out, band, isCancelled)
                if (bandDelayMs > 0) {
                    Thread.sleep(bandDelayMs.toLong())
                }
            }

            if (isCancelled()) return
            if (feedLines > 0) {
                writeChunked(out, EscPosEncoder.feedLinesCommand(feedLines), isCancelled)
            }
            if (autoCut) {
                writeChunked(out, EscPosEncoder.cutCommand(), isCancelled)
            }

            out.flush()
            // Allow printer Bluetooth radio to drain final bytes before disconnecting
            Thread.sleep(350)
        }
    }

    @SuppressLint("MissingPermission")
    fun sendRawBytes(
        context: Context,
        deviceAddress: String,
        data: ByteArray
    ) {
        val adapter = getAdapter(context)
            ?: throw IOException("Bluetooth tidak tersedia di perangkat ini.")
        if (!adapter.isEnabled) {
            throw IOException("Bluetooth belum aktif. Nyalakan Bluetooth terlebih dahulu.")
        }

        val device = adapter.getRemoteDevice(deviceAddress)
        connectSocket(adapter, device).use { socket ->
            val out = socket.outputStream
            writeChunked(out, data) { false }
            out.flush()
            Thread.sleep(350)
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectSocket(
        adapter: BluetoothAdapter,
        device: BluetoothDevice
    ): BluetoothSocket {
        runCatching { adapter.cancelDiscovery() }

        // First try standard secure RFCOMM SPP socket
        var primarySocket: BluetoothSocket? = null
        try {
            primarySocket = device.createRfcommSocketToServiceRecord(SPP_UUID)
            primarySocket.connect()
            return primarySocket
        } catch (secureEx: IOException) {
            runCatching { primarySocket?.close() }
            // Fallback to insecure RFCOMM (needed by many budget thermal printers)
            val fallbackSocket = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            try {
                fallbackSocket.connect()
                return fallbackSocket
            } catch (insecureEx: IOException) {
                runCatching { fallbackSocket.close() }
                throw IOException(
                    "Gagal terhubung ke printer (${device.name ?: device.address}). " +
                        "Pastikan printer menyala dan dalam jangkauan.",
                    insecureEx
                )
            }
        }
    }

    private fun writeChunked(
        out: OutputStream,
        data: ByteArray,
        isCancelled: () -> Boolean
    ) {
        var offset = 0
        while (offset < data.size) {
            if (isCancelled()) return
            val len = minOf(WRITE_CHUNK_SIZE, data.size - offset)
            out.write(data, offset, len)
            out.flush()
            offset += len
        }
    }
}
