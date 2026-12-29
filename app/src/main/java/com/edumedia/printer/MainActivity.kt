package com.edumedia.printer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.edumedia.printer.databinding.ActivityMainBinding
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrintPrefs
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PrintPrefs(this)

        setupQuickActions()
        setupSettingsControls()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdownNow()
    }

    private fun setupQuickActions() {
        binding.btnGrantPermission.setOnClickListener {
            requestBluetoothPermissions()
        }

        binding.btnOpenPrintSettings.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_PRINT_SETTINGS))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        binding.btnOpenBluetoothSettings.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        binding.btnRefreshPrinters.setOnClickListener {
            refreshUi()
        }
    }

    private fun setupSettingsControls() {
        when (prefs.paperWidthMode) {
            PaperWidthMode.AUTO -> binding.rbWidthAuto.isChecked = true
            PaperWidthMode.MM_58 -> binding.rbWidth58.isChecked = true
            PaperWidthMode.MM_80 -> binding.rbWidth80.isChecked = true
        }

        binding.rgPaperWidth.setOnCheckedChangeListener { _, checkedId ->
            prefs.paperWidthMode = when (checkedId) {
                R.id.rbWidth58 -> PaperWidthMode.MM_58
                R.id.rbWidth80 -> PaperWidthMode.MM_80
                else -> PaperWidthMode.AUTO
            }
        }

        // Threshold range: 80..230 (seekBar 0..150 -> value = progress + 80)
        val initialThreshold = prefs.threshold
        binding.seekThreshold.progress = (initialThreshold - 80).coerceIn(0, 150)
        binding.txtThresholdLabel.text = "Kepekatan Teks: $initialThreshold"
        binding.seekThreshold.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = progress + 80
                binding.txtThresholdLabel.text = "Kepekatan Teks: $value"
                if (fromUser) prefs.threshold = value
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val initialFeed = prefs.feedLines
        binding.seekFeedLines.progress = initialFeed.coerceIn(0, 8)
        binding.txtFeedLinesLabel.text = "Baris Kosong Akhir (Feed): $initialFeed baris"
        binding.seekFeedLines.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.txtFeedLinesLabel.text = "Baris Kosong Akhir (Feed): $progress baris"
                if (fromUser) prefs.feedLines = progress
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.switchTrimWhitespace.isChecked = prefs.trimWhitespace
        binding.switchTrimWhitespace.setOnCheckedChangeListener { _, isChecked ->
            prefs.trimWhitespace = isChecked
        }

        binding.switchDithering.isChecked = prefs.useDithering
        binding.switchDithering.setOnCheckedChangeListener { _, isChecked ->
            prefs.useDithering = isChecked
        }

        binding.switchAutoCut.isChecked = prefs.autoCut
        binding.switchAutoCut.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoCut = isChecked
        }
    }

    private fun refreshUi() {
        val adapter = BluetoothPrinterClient.getAdapter(this)
        if (adapter == null) {
            setStatusBanner(
                isOk = false,
                text = "Perangkat ini tidak mendukung Bluetooth."
            )
            binding.btnGrantPermission.visibility = View.GONE
            showEmptyPrinters("Bluetooth tidak tersedia.")
            return
        }

        if (!hasBluetoothPermissions()) {
            setStatusBanner(
                isOk = false,
                text = "Izin Bluetooth diperlukan agar Chrome dapat menemukan dan mencetak ke mini printer."
            )
            binding.btnGrantPermission.visibility = View.VISIBLE
            showEmptyPrinters("Berikan izin Bluetooth terlebih dahulu untuk melihat daftar printer.")
            return
        }

        binding.btnGrantPermission.visibility = View.GONE

        if (!adapter.isEnabled) {
            setStatusBanner(
                isOk = false,
                text = "Bluetooth sedang mati. Nyalakan Bluetooth lalu tekan Muat Ulang."
            )
            showEmptyPrinters("Bluetooth belum aktif.")
            return
        }

        setStatusBanner(
            isOk = true,
            text = "Bluetooth aktif dan siap. Pastikan 'Edumedia Printer' sudah ON di Pengaturan Cetak Android."
        )
        loadPairedPrinters()
    }

    @SuppressLint("MissingPermission")
    private fun loadPairedPrinters() {
        val adapter = BluetoothPrinterClient.getAdapter(this) ?: return
        val devices = adapter.bondedDevices.orEmpty()
            .sortedByDescending { isLikelyPrinter(it) }

        binding.layoutPrintersContainer.removeAllViews()
        if (devices.isEmpty()) {
            showEmptyPrinters(
                "Belum ada perangkat Bluetooth terpasang. Klik 'Pair Bluetooth' untuk memasangkan mini printer."
            )
            return
        }

        binding.txtEmptyPrinters.visibility = View.GONE
        val inflater = LayoutInflater.from(this)

        for (device in devices) {
            val row = inflater.inflate(R.layout.item_printer, binding.layoutPrintersContainer, false)
            val txtName = row.findViewById<TextView>(R.id.txtPrinterName)
            val txtAddress = row.findViewById<TextView>(R.id.txtPrinterAddress)
            val btnTest = row.findViewById<MaterialButton>(R.id.btnTestPrint)

            val displayName = device.name?.takeIf { it.isNotBlank() } ?: "Perangkat Bluetooth"
            txtName.text = displayName
            txtAddress.text = device.address

            btnTest.setOnClickListener {
                runTestPrint(device.address, displayName, btnTest)
            }

            binding.layoutPrintersContainer.addView(row)
        }
    }

    private fun runTestPrint(address: String, name: String, button: MaterialButton) {
        button.isEnabled = false
        button.text = "Mencetak..."
        val testData = EscPosEncoder.buildTestPrintBytes(
            printerName = name,
            feedLines = prefs.feedLines,
            autoCut = prefs.autoCut
        )

        ioExecutor.execute {
            try {
                BluetoothPrinterClient.sendRawBytes(this, address, testData)
                runOnUiThread {
                    button.isEnabled = true
                    button.text = "Tes Cetak"
                    Toast.makeText(this, "Tes cetak terkirim ke $name", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    button.isEnabled = true
                    button.text = "Tes Cetak"
                    Toast.makeText(
                        this,
                        e.message ?: "Gagal mencetak ke $name",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showEmptyPrinters(message: String) {
        binding.layoutPrintersContainer.removeAllViews()
        binding.txtEmptyPrinters.text = message
        binding.txtEmptyPrinters.visibility = View.VISIBLE
    }

    private fun setStatusBanner(isOk: Boolean, text: String) {
        binding.txtStatusBanner.text = text
        if (isOk) {
            binding.txtStatusBanner.setBackgroundColor(getColor(R.color.status_ok_bg))
            binding.txtStatusBanner.setTextColor(getColor(R.color.status_ok_text))
        } else {
            binding.txtStatusBanner.setBackgroundColor(getColor(R.color.status_warn_bg))
            binding.txtStatusBanner.setTextColor(getColor(R.color.status_warn_text))
        }
    }

    private fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN
                )
            )
        } else {
            refreshUi()
        }
    }

    @SuppressLint("MissingPermission")
    private fun isLikelyPrinter(device: BluetoothDevice): Boolean {
        if (device.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.IMAGING) {
            return true
        }
        val lower = device.name?.lowercase().orEmpty()
        return listOf("print", "rpp", "mtp", "pos", "pt-", "gp-", "xp", "eppos", "panda", "zj", "thermal")
            .any { lower.contains(it) }
    }
}
