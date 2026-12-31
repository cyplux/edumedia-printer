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
import android.widget.CheckBox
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
    private var showAllBluetoothDevices = false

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
        setupPcPrinterControls()
        setupSettingsControls()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        renderCachedPcPrinters()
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

        binding.switchShowAllBluetooth.setOnCheckedChangeListener { _, isChecked ->
            showAllBluetoothDevices = isChecked
            loadPairedPrinters()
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

        binding.chkPaper58Short.isChecked = prefs.showPaper58Short
        binding.chkPaper58Long.isChecked = prefs.showPaper58Long
        binding.chkPaper80Roll.isChecked = prefs.showPaper80Roll

        fun updatePaperCheck(box: CheckBox, save: (Boolean) -> Unit) {
            box.setOnCheckedChangeListener { _, isChecked ->
                if (!isChecked &&
                    !binding.chkPaper58Short.isChecked &&
                    !binding.chkPaper58Long.isChecked &&
                    !binding.chkPaper80Roll.isChecked
                ) {
                    box.isChecked = true
                    Toast.makeText(this, "Minimal 1 ukuran kertas harus dicentang", Toast.LENGTH_SHORT).show()
                    return@setOnCheckedChangeListener
                }
                save(isChecked)
            }
        }
        updatePaperCheck(binding.chkPaper58Short) { prefs.showPaper58Short = it }
        updatePaperCheck(binding.chkPaper58Long) { prefs.showPaper58Long = it }
        updatePaperCheck(binding.chkPaper80Roll) { prefs.showPaper80Roll = it }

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
            text = "Bluetooth aktif dan siap. Hanya printer yang dicentang di bawah yang akan muncul di Chrome."
        )
        loadPairedPrinters()
    }

    @SuppressLint("MissingPermission")
    private fun loadPairedPrinters() {
        if (!hasBluetoothPermissions()) return
        val adapter = BluetoothPrinterClient.getAdapter(this) ?: return
        if (!adapter.isEnabled) return

        val allBonded = adapter.bondedDevices.orEmpty()
        val autoSelectedAddresses = allBonded
            .filter { BluetoothDeviceFilter.isLikelyThermalPrinter(it) }
            .map { it.address }
            .toSet()

        val visibleDevices = allBonded
            .filter { device ->
                showAllBluetoothDevices ||
                    prefs.isAddressSelected(
                        address = device.address,
                        fallbackLikelyPrinter = BluetoothDeviceFilter.isLikelyThermalPrinter(device)
                    ) ||
                    BluetoothDeviceFilter.isLikelyThermalPrinter(device)
            }
            .sortedWith(
                compareByDescending<BluetoothDevice> {
                    prefs.isAddressSelected(
                        it.address,
                        BluetoothDeviceFilter.isLikelyThermalPrinter(it)
                    )
                }.thenByDescending {
                    BluetoothDeviceFilter.isLikelyThermalPrinter(it)
                }.thenBy {
                    it.name.orEmpty().lowercase()
                }
            )

        binding.layoutPrintersContainer.removeAllViews()
        if (visibleDevices.isEmpty()) {
            showEmptyPrinters(
                if (allBonded.isEmpty()) {
                    "Belum ada perangkat Bluetooth terpasang. Klik 'Pair Bluetooth' untuk memasangkan mini printer."
                } else {
                    "Belum ada printer termal terdeteksi otomatis. Aktifkan 'Tampilkan perangkat Bluetooth lain' di bawah untuk memilih printer secara manual."
                }
            )
            return
        }

        binding.txtEmptyPrinters.visibility = View.GONE
        val inflater = LayoutInflater.from(this)

        for (device in visibleDevices) {
            val row = inflater.inflate(R.layout.item_printer, binding.layoutPrintersContainer, false)
            val chkUse = row.findViewById<CheckBox>(R.id.chkUsePrinter)
            val txtName = row.findViewById<TextView>(R.id.txtPrinterName)
            val txtAddress = row.findViewById<TextView>(R.id.txtPrinterAddress)
            val btnTest = row.findViewById<MaterialButton>(R.id.btnTestPrint)

            val displayName = device.name?.takeIf { it.isNotBlank() } ?: "Perangkat Bluetooth"
            val isLikely = BluetoothDeviceFilter.isLikelyThermalPrinter(device)
            val isSelected = prefs.isAddressSelected(device.address, isLikely)

            txtName.text = displayName
            txtAddress.text = device.address
            chkUse.isChecked = isSelected

            chkUse.setOnCheckedChangeListener { _, isChecked ->
                prefs.setAddressSelected(device.address, isChecked, autoSelectedAddresses)
                val statusMsg = if (isChecked) {
                    "$displayName ditambahkan ke menu Cetak Chrome"
                } else {
                    "$displayName disembunyikan dari menu Cetak Chrome"
                }
                Toast.makeText(this, statusMsg, Toast.LENGTH_SHORT).show()
            }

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

    private fun setupPcPrinterControls() {
        val savedHost = prefs.pcServerHost
        if (savedHost.isNotEmpty()) {
            binding.edtPcHost.setText(savedHost)
        }

        binding.btnDiscoverPc.setOnClickListener {
            binding.btnDiscoverPc.isEnabled = false
            binding.txtPcStatus.text = "Mencari EdumediaPrintServer di WiFi..."
            ioExecutor.execute {
                val found = NetworkPrinterClient.discoverServerOnLan()
                runOnUiThread {
                    binding.btnDiscoverPc.isEnabled = true
                    if (found != null) {
                        applyDiscoveredPcServer(found)
                    } else {
                        binding.txtPcStatus.text =
                            "PC tidak terdeteksi otomatis. Pastikan EdumediaPrintServer-win64.exe aktif di PC & WiFi sama, atau ketik IP PC lalu klik Hubungkan."
                    }
                }
            }
        }

        binding.btnConnectPc.setOnClickListener {
            val rawInput = binding.edtPcHost.text?.toString()?.trim().orEmpty()
            if (rawInput.isEmpty()) {
                Toast.makeText(this, "Masukkan Kode PC (misal EDU-4829) atau IP PC", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val (host, port) = parseHostPort(rawInput)
            binding.btnConnectPc.isEnabled = false
            binding.txtPcStatus.text = if (NetworkPrinterClient.isCloudCode(host)) {
                "Menghubungkan ke Cloud Relay (${NetworkPrinterClient.normalizeCode(host)})..."
            } else {
                "Menghubungkan ke $host:$port..."
            }
            ioExecutor.execute {
                try {
                    val server = NetworkPrinterClient.fetchPrinters(host, port)
                    runOnUiThread {
                        binding.btnConnectPc.isEnabled = true
                        applyDiscoveredPcServer(server)
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        binding.btnConnectPc.isEnabled = true
                        binding.txtPcStatus.text = "Gagal terhubung: ${e.message}"
                    }
                }
            }
        }
    }

    private fun parseHostPort(input: String): Pair<String, Int> {
        val cleaned = input.removePrefix("http://").removePrefix("https://").trimEnd('/')
        if (NetworkPrinterClient.isCloudCode(cleaned)) {
            return NetworkPrinterClient.normalizeCode(cleaned) to NetworkPrinterClient.DEFAULT_PORT
        }
        val parts = cleaned.split(":")
        val host = parts[0].trim()
        val port = parts.getOrNull(1)?.toIntOrNull() ?: NetworkPrinterClient.DEFAULT_PORT
        return host to port
    }

    private fun applyDiscoveredPcServer(server: DiscoveredPcServer) {
        prefs.pcServerHost = server.host
        prefs.pcServerPort = server.port
        prefs.cachedPcPrinters = server.printers.toSet()

        // Auto-select real physical printers (like Epson L120) if nothing selected yet
        if (prefs.selectedPcPrinters.isEmpty()) {
            val physical = server.printers.filter { !isVirtualWindowsPrinter(it) }.toSet()
            if (physical.isNotEmpty()) {
                prefs.selectedPcPrinters = physical
            }
        }

        val isCloud = NetworkPrinterClient.isCloudCode(server.host)
        binding.edtPcHost.setText(
            if (isCloud || server.port == NetworkPrinterClient.DEFAULT_PORT) server.host
            else "${server.host}:${server.port}"
        )
        binding.txtPcStatus.text = if (isCloud) {
            "Terhubung via Cloud ke ${server.hostname} (${server.host}) • ${server.printers.size} printer ditemukan."
        } else {
            "Terhubung ke ${server.hostname} (${server.host}:${server.port}) • ${server.printers.size} printer ditemukan."
        }
        renderCachedPcPrinters()
    }

    private fun renderCachedPcPrinters() {
        val host = prefs.pcServerHost
        val port = prefs.pcServerPort
        val printers = prefs.cachedPcPrinters.sortedBy { it.lowercase() }
        binding.layoutPcPrintersContainer.removeAllViews()

        if (host.isBlank() || printers.isEmpty()) {
            if (host.isBlank()) {
                binding.txtPcStatus.text = "Belum terhubung ke PC Windows."
            }
            return
        }

        val inflater = LayoutInflater.from(this)
        val selected = prefs.selectedPcPrinters
        for (printerName in printers) {
            val row = inflater.inflate(R.layout.item_printer, binding.layoutPcPrintersContainer, false)
            val chkUse = row.findViewById<CheckBox>(R.id.chkUsePrinter)
            val txtName = row.findViewById<TextView>(R.id.txtPrinterName)
            val txtSub = row.findViewById<TextView>(R.id.txtPrinterAddress)
            val btnTest = row.findViewById<MaterialButton>(R.id.btnTestPrint)

            txtName.text = printerName
            txtSub.text = "PC Windows ($host)"
            chkUse.isChecked = selected.contains(printerName)

            chkUse.setOnCheckedChangeListener { _, isChecked ->
                prefs.setPcPrinterSelected(printerName, isChecked)
                val msg = if (isChecked) {
                    "$printerName ditambahkan ke menu Cetak Chrome"
                } else {
                    "$printerName disembunyikan dari menu Cetak Chrome"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }

            btnTest.setOnClickListener {
                runPcTestPrint(host, port, printerName, btnTest)
            }

            binding.layoutPcPrintersContainer.addView(row)
        }
    }

    private fun runPcTestPrint(host: String, port: Int, printerName: String, button: MaterialButton) {
        button.isEnabled = false
        button.text = "Mencetak..."
        ioExecutor.execute {
            try {
                NetworkPrinterClient.sendTestPrint(host, port, printerName)
                runOnUiThread {
                    button.isEnabled = true
                    button.text = "Tes Cetak"
                    Toast.makeText(this, "Tes cetak terkirim ke $printerName", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    button.isEnabled = true
                    button.text = "Tes Cetak"
                    Toast.makeText(
                        this,
                        e.message ?: "Gagal cetak ke $printerName",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun isVirtualWindowsPrinter(name: String): Boolean {
        val lower = name.lowercase()
        return listOf("microsoft print to pdf", "microsoft xps", "onenote", "fax", "anydesk", "adobe pdf")
            .any { lower.contains(it) }
    }
}
