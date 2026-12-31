package com.edumedia.printer

import android.content.Context
import android.content.SharedPreferences

enum class PaperWidthMode(val key: String, val dots: Int?) {
    AUTO("auto", null),
    MM_58("58mm", 384),
    MM_80("80mm", 576);

    companion object {
        fun fromKey(key: String?): PaperWidthMode =
            entries.firstOrNull { it.key == key } ?: MM_58
    }
}

class PrintPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var paperWidthMode: PaperWidthMode
        get() = PaperWidthMode.fromKey(prefs.getString(KEY_PAPER_WIDTH, PaperWidthMode.AUTO.key))
        set(value) = prefs.edit().putString(KEY_PAPER_WIDTH, value.key).apply()

    /** Grayscale threshold (0..255). Higher value = darker print. Default 175 for crisp receipts. */
    var threshold: Int
        get() = prefs.getInt(KEY_THRESHOLD, DEFAULT_THRESHOLD).coerceIn(80, 230)
        set(value) = prefs.edit().putInt(KEY_THRESHOLD, value.coerceIn(80, 230)).apply()

    /** When true, uses Floyd-Steinberg dithering; when false, uses crisp binary threshold. */
    var useDithering: Boolean
        get() = prefs.getBoolean(KEY_USE_DITHERING, false)
        set(value) = prefs.edit().putBoolean(KEY_USE_DITHERING, value).apply()

    /** Automatically trims empty white space at the top and bottom of each page. */
    var trimWhitespace: Boolean
        get() = prefs.getBoolean(KEY_TRIM_WHITESPACE, true)
        set(value) = prefs.edit().putBoolean(KEY_TRIM_WHITESPACE, value).apply()

    /** Number of blank line feeds printed after the receipt so it clears the tear bar. */
    var feedLines: Int
        get() = prefs.getInt(KEY_FEED_LINES, DEFAULT_FEED_LINES).coerceIn(0, 10)
        set(value) = prefs.edit().putInt(KEY_FEED_LINES, value.coerceIn(0, 10)).apply()

    /** Sends ESC/POS partial cut command at the end of a print job. */
    var autoCut: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CUT, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CUT, value).apply()

    /** Delay in milliseconds between raster bands to prevent Bluetooth buffer overflow. */
    var bandDelayMs: Int
        get() = prefs.getInt(KEY_BAND_DELAY_MS, DEFAULT_BAND_DELAY_MS).coerceIn(0, 100)
        set(value) = prefs.edit().putInt(KEY_BAND_DELAY_MS, value.coerceIn(0, 100)).apply()

    /** True once the user explicitly checks/unchecks printers in the app. */
    var hasCustomizedPrinters: Boolean
        get() = prefs.getBoolean(KEY_HAS_CUSTOMIZED_PRINTERS, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_CUSTOMIZED_PRINTERS, value).apply()

    /** MAC addresses explicitly enabled by the user to appear in Android's Print dialog. */
    var selectedPrinterAddresses: Set<String>
        get() = prefs.getStringSet(KEY_SELECTED_PRINTERS, emptySet())?.toSet() ?: emptySet()
        set(value) {
            prefs.edit()
                .putStringSet(KEY_SELECTED_PRINTERS, value.toSet())
                .putBoolean(KEY_HAS_CUSTOMIZED_PRINTERS, true)
                .apply()
        }

    fun isAddressSelected(address: String, fallbackLikelyPrinter: Boolean): Boolean {
        return if (hasCustomizedPrinters) {
            selectedPrinterAddresses.contains(address)
        } else {
            fallbackLikelyPrinter
        }
    }

    fun setAddressSelected(
        address: String,
        selected: Boolean,
        currentAutoSelectedAddresses: Set<String>
    ) {
        val base = if (hasCustomizedPrinters) {
            selectedPrinterAddresses.toMutableSet()
        } else {
            currentAutoSelectedAddresses.toMutableSet()
        }
        if (selected) {
            base.add(address)
        } else {
            base.remove(address)
        }
        selectedPrinterAddresses = base
    }

    /** IP address or hostname of the Windows PC running EdumediaPrintServer. */
    var pcServerHost: String
        get() = prefs.getString(KEY_PC_HOST, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_PC_HOST, value.trim()).apply()

    var pcServerPort: Int
        get() = prefs.getInt(KEY_PC_PORT, NetworkPrinterClient.DEFAULT_PORT)
        set(value) = prefs.edit().putInt(KEY_PC_PORT, value).apply()

    /** Cached list of printers fetched from the Windows PC. */
    var cachedPcPrinters: Set<String>
        get() = prefs.getStringSet(KEY_CACHED_PC_PRINTERS, emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_CACHED_PC_PRINTERS, value.toSet()).apply()

    /** Windows PC printer names enabled to appear in Android's Print dialog. */
    var selectedPcPrinters: Set<String>
        get() = prefs.getStringSet(KEY_SELECTED_PC_PRINTERS, emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_SELECTED_PC_PRINTERS, value.toSet()).apply()

    fun setPcPrinterSelected(printerName: String, selected: Boolean) {
        val updated = selectedPcPrinters.toMutableSet()
        if (selected) updated.add(printerName) else updated.remove(printerName)
        selectedPcPrinters = updated
    }

    /** Controls which thermal paper sizes appear in Android/Chrome's Print dialog. */
    var showPaper58Short: Boolean
        get() = prefs.getBoolean(KEY_SHOW_58_SHORT, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_58_SHORT, value).apply()

    var showPaper58Long: Boolean
        get() = prefs.getBoolean(KEY_SHOW_58_LONG, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_58_LONG, value).apply()

    var showPaper80Roll: Boolean
        get() = prefs.getBoolean(KEY_SHOW_80_ROLL, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_80_ROLL, value).apply()

    companion object {
        private const val PREFS_NAME = "edumedia_printer_prefs"
        private const val KEY_PAPER_WIDTH = "paper_width_mode"
        private const val KEY_THRESHOLD = "threshold"
        private const val KEY_USE_DITHERING = "use_dithering"
        private const val KEY_TRIM_WHITESPACE = "trim_whitespace"
        private const val KEY_FEED_LINES = "feed_lines"
        private const val KEY_AUTO_CUT = "auto_cut"
        private const val KEY_BAND_DELAY_MS = "band_delay_ms"
        private const val KEY_HAS_CUSTOMIZED_PRINTERS = "has_customized_printers"
        private const val KEY_SELECTED_PRINTERS = "selected_printer_addresses"
        private const val KEY_PC_HOST = "pc_server_host"
        private const val KEY_PC_PORT = "pc_server_port"
        private const val KEY_CACHED_PC_PRINTERS = "cached_pc_printers"
        private const val KEY_SELECTED_PC_PRINTERS = "selected_pc_printers"
        private const val KEY_SHOW_58_SHORT = "show_paper_58_short"
        private const val KEY_SHOW_58_LONG = "show_paper_58_long"
        private const val KEY_SHOW_80_ROLL = "show_paper_80_roll"

        const val DEFAULT_THRESHOLD = 175
        const val DEFAULT_FEED_LINES = 3
        const val DEFAULT_BAND_DELAY_MS = 20
        const val DOTS_58MM = 384
        const val DOTS_80MM = 576
    }
}
