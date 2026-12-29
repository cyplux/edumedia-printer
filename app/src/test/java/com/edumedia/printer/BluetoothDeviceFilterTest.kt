package com.edumedia.printer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothDeviceFilterTest {

    @Test
    fun detectsRpp02AndCommonThermalPrinters() {
        assertTrue(BluetoothDeviceFilter.isLikelyThermalPrinter("RPP02", null))
        assertTrue(BluetoothDeviceFilter.isLikelyThermalPrinter("RPP02N", null))
        assertTrue(BluetoothDeviceFilter.isLikelyThermalPrinter("BlueTooth Printer", null))
        assertTrue(BluetoothDeviceFilter.isLikelyThermalPrinter("MTP-II", null))
        assertTrue(BluetoothDeviceFilter.isLikelyThermalPrinter("EPPOS-58", null))
        // BluetoothClass.Device.Major.IMAGING = 1536 (0x0600)
        assertTrue(BluetoothDeviceFilter.isLikelyThermalPrinter("CustomDevice", 0x0600))
    }

    @Test
    fun rejectsEarbudsHeadsetsAndCarAudio() {
        // AUDIO_VIDEO = 0x0400
        assertFalse(BluetoothDeviceFilter.isLikelyThermalPrinter("soundcore R50i", 0x0400))
        assertFalse(BluetoothDeviceFilter.isLikelyThermalPrinter("soundcore R50i", null))
        assertFalse(BluetoothDeviceFilter.isLikelyThermalPrinter("SUZUKI AVX", 0x0400))
        assertFalse(BluetoothDeviceFilter.isLikelyThermalPrinter("SUZUKI AVX", null))
        assertFalse(BluetoothDeviceFilter.isLikelyThermalPrinter("SQRS2-3.5", null))
        assertFalse(BluetoothDeviceFilter.isLikelyThermalPrinter("lienuk89", null))
        assertFalse(BluetoothDeviceFilter.isLikelyThermalPrinter("UML-BWS1", null))
        assertFalse(BluetoothDeviceFilter.isLikelyThermalPrinter("USAHA-PERDAGANG", null))
    }
}
