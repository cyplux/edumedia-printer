package com.edumedia.printer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice

/**
 * Filters paired Bluetooth devices so headsets, car audio, phones, and watches
 * do not clutter Android's Print dialog.
 */
object BluetoothDeviceFilter {

    private val PRINTER_KEYWORDS = listOf(
        "print", "rpp", "mtp", "pos", "pt-", "gp-", "xp-", "xprinter", "gprinter",
        "eppos", "panda", "zj-", "zjiang", "thermal", "bt-58", "bt-80", "bt58", "bt80",
        "blueprint", "bellav", "kassen", "rongta", "hprt", "bixolon", "epson",
        "caysn", "vsc", "innerprinter", "mini58", "mini80"
    )

    private val NON_PRINTER_KEYWORDS = listOf(
        "soundcore", "airpods", "earbud", "earpod", "buds", "headset", "headphone",
        "speaker", "jbl", "sony wh", "sony wf", "bose", "beats", "tws", "mi band",
        "watch", "car", "audio", "suzuki", "toyota", "honda", "daihatsu", "mitsubishi"
    )

    @SuppressLint("MissingPermission")
    fun isLikelyThermalPrinter(device: BluetoothDevice): Boolean {
        val name = device.name.orEmpty()
        val majorClass = device.bluetoothClass?.majorDeviceClass
        return isLikelyThermalPrinter(name, majorClass)
    }

    /** Pure function for unit testing without Android BluetoothDevice mocks. */
    fun isLikelyThermalPrinter(deviceName: String, majorDeviceClass: Int?): Boolean {
        val lower = deviceName.lowercase()

        // Explicit printer keyword always wins
        if (PRINTER_KEYWORDS.any { lower.contains(it) }) {
            return true
        }

        // Bluetooth Imaging class (includes printers)
        if (majorDeviceClass == BluetoothClass.Device.Major.IMAGING) {
            return true
        }

        // Reject known non-printer Bluetooth device classes
        if (majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO ||
            majorDeviceClass == BluetoothClass.Device.Major.PHONE ||
            majorDeviceClass == BluetoothClass.Device.Major.WEARABLE ||
            majorDeviceClass == BluetoothClass.Device.Major.COMPUTER ||
            majorDeviceClass == BluetoothClass.Device.Major.HEALTH ||
            majorDeviceClass == BluetoothClass.Device.Major.TOY
        ) {
            return false
        }

        // Reject known audio/car keywords
        if (NON_PRINTER_KEYWORDS.any { lower.contains(it) }) {
            return false
        }

        return false
    }
}
