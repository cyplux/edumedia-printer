package com.edumedia.printer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt

data class DiscoveredPcServer(
    val host: String,
    val port: Int,
    val hostname: String,
    val printers: List<String>
)

/**
 * Client for Edumedia Print Server running on a Windows PC.
 * Supports BOTH:
 * 1. Cloud Relay mode (using Kode PC like "EDU-4829") — works across ZTE LAN Isolation and 4G/5G!
 * 2. Local LAN mode (using local IP like "192.168.1.7:9191")
 */
object NetworkPrinterClient {

    const val DEFAULT_PORT = 9191
    const val DEFAULT_RELAY_URL = "https://edumedia-print-relay-844943267140.asia-south1.run.app"
    private const val DISCOVERY_PORT = 9192
    private const val DISCOVER_MAGIC = "EDUMEDIA_DISCOVER"
    private const val RENDER_DPI = 200f

    /** Returns true if the input is a Cloud Relay Pair Code (e.g. "EDU-4829") rather than an IP/domain. */
    fun isCloudCode(hostOrCode: String): Boolean {
        val trimmed = hostOrCode.trim()
        return trimmed.isNotEmpty() && !trimmed.contains(".") && !trimmed.equals("localhost", ignoreCase = true)
    }

    fun normalizeCode(code: String): String =
        code.trim().uppercase().replace(" ", "")

    fun discoverServerOnLan(timeoutMs: Int = 2500): DiscoveredPcServer? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = timeoutMs
            }
            val payload = DISCOVER_MAGIC.toByteArray(StandardCharsets.UTF_8)
            val broadcastAddr = InetAddress.getByName("255.255.255.255")
            val packet = DatagramPacket(payload, payload.size, broadcastAddr, DISCOVERY_PORT)
            socket.send(packet)

            val buf = ByteArray(4096)
            val respPacket = DatagramPacket(buf, buf.size)
            socket.receive(respPacket)

            val jsonStr = String(respPacket.data, 0, respPacket.length, StandardCharsets.UTF_8)
            val obj = JSONObject(jsonStr)
            val host = respPacket.address.hostAddress ?: return null
            val port = obj.optInt("port", DEFAULT_PORT)
            val hostname = obj.optString("hostname", host)
            val printers = parseStringArray(obj.optJSONArray("printers"))
            DiscoveredPcServer(host = host, port = port, hostname = hostname, printers = printers)
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    fun fetchPrinters(hostOrCode: String, port: Int = DEFAULT_PORT): DiscoveredPcServer {
        val clean = hostOrCode.trim()
        if (clean.isEmpty()) {
            throw IOException("Kode PC atau IP PC belum diisi.")
        }

        val useCloud = isCloudCode(clean)
        val normalized = if (useCloud) normalizeCode(clean) else clean
        val url = if (useCloud) {
            val encoded = URLEncoder.encode(normalized, "UTF-8")
            URL("$DEFAULT_RELAY_URL/api/client/printers?code=$encoded")
        } else {
            URL("http://$normalized:$port/printers")
        }

        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 12000
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val errMsg = runCatching { JSONObject(body).optString("error") }.getOrNull()
                throw IOException(errMsg?.takeIf { it.isNotBlank() } ?: "Gagal terhubung ke PC (HTTP $code)")
            }
            val obj = JSONObject(body)
            val hostname = obj.optString("hostname", normalized)
            val printers = parseStringArray(obj.optJSONArray("printers"))
            return DiscoveredPcServer(
                host = normalized,
                port = if (useCloud) DEFAULT_PORT else port,
                hostname = hostname,
                printers = printers
            )
        } finally {
            conn.disconnect()
        }
    }

    fun sendTestPrint(hostOrCode: String, port: Int, printerName: String) {
        val clean = hostOrCode.trim()
        if (isCloudCode(clean)) {
            val payload = JSONObject().apply {
                put("code", normalizeCode(clean))
                put("printer", printerName)
            }
            postJsonUrl("$DEFAULT_RELAY_URL/api/client/test", payload.toString(), readTimeoutMs = 30_000)
        } else {
            val payload = JSONObject().apply {
                put("printer", printerName)
            }
            postJsonUrl("http://$clean:$port/test", payload.toString(), readTimeoutMs = 20_000)
        }
    }

    fun printPdfToPc(
        pdfFile: File,
        hostOrCode: String,
        port: Int,
        printerName: String,
        paper: String,
        landscape: Boolean,
        copies: Int,
        isCancelled: () -> Boolean = { false }
    ) {
        val pagesArray = JSONArray()
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                for (i in 0 until renderer.pageCount) {
                    if (isCancelled()) return
                    renderer.openPage(i).use { page ->
                        val scale = RENDER_DPI / 72f
                        val widthPx = (page.width * scale).roundToInt().coerceIn(100, 3500)
                        val heightPx = (page.height * scale).roundToInt().coerceIn(100, 3500)

                        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                        try {
                            Canvas(bitmap).drawColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                            val baos = ByteArrayOutputStream()
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
                            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                            pagesArray.put(b64)
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            }
        }

        if (isCancelled()) return
        if (pagesArray.length() == 0) {
            throw IOException("Halaman cetak kosong.")
        }

        val clean = hostOrCode.trim()
        val useCloud = isCloudCode(clean)
        val payload = JSONObject().apply {
            if (useCloud) {
                put("code", normalizeCode(clean))
            }
            put("printer", printerName)
            put("paper", paper)
            put("landscape", landscape)
            put("copies", copies.coerceAtLeast(1))
            put("pages", pagesArray)
        }

        val targetUrl = if (useCloud) {
            "$DEFAULT_RELAY_URL/api/client/print"
        } else {
            "http://$clean:$port/print"
        }
        postJsonUrl(targetUrl, payload.toString(), readTimeoutMs = 60_000)
    }

    private fun postJsonUrl(
        targetUrl: String,
        jsonBody: String,
        readTimeoutMs: Int
    ) {
        val url = URL(targetUrl)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val errMsg = runCatching { JSONObject(body).optString("error") }.getOrNull()
                throw IOException(errMsg?.takeIf { it.isNotBlank() } ?: "Gagal cetak ke PC (HTTP $code)")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun parseStringArray(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optString(i).trim()
            if (item.isNotEmpty()) list.add(item)
        }
        return list
    }
}
