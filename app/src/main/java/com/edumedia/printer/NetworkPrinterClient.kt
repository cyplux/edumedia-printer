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
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt

data class DiscoveredPcServer(
    val host: String,
    val port: Int,
    val hostname: String,
    val printers: List<String>
)

/**
 * Client for Edumedia Print Server running on a Windows PC over local WiFi/LAN.
 * Renders PDF print jobs to crisp 200 DPI PNG pages on Android and sends them
 * directly to the Windows printer (e.g. Epson L120) with zero watermarks.
 */
object NetworkPrinterClient {

    const val DEFAULT_PORT = 9191
    private const val DISCOVERY_PORT = 9192
    private const val DISCOVER_MAGIC = "EDUMEDIA_DISCOVER"
    private const val RENDER_DPI = 200f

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

    fun fetchPrinters(host: String, port: Int = DEFAULT_PORT): DiscoveredPcServer {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) {
            throw IOException("Alamat IP PC belum diisi.")
        }
        val url = URL("http://$cleanHost:$port/printers")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 8000
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Gagal terhubung ke PC ($code): $body")
            }
            val obj = JSONObject(body)
            val hostname = obj.optString("hostname", cleanHost)
            val printers = parseStringArray(obj.optJSONArray("printers"))
            return DiscoveredPcServer(
                host = cleanHost,
                port = port,
                hostname = hostname,
                printers = printers
            )
        } finally {
            conn.disconnect()
        }
    }

    fun sendTestPrint(host: String, port: Int, printerName: String) {
        val payload = JSONObject().apply {
            put("printer", printerName)
        }
        postJson(host, port, "/test", payload.toString(), readTimeoutMs = 20_000)
    }

    fun printPdfToPc(
        pdfFile: File,
        host: String,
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
                        // PDF points are 1/72 inch; scale to 200 DPI for crisp A4/A5 inkjet output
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

        val payload = JSONObject().apply {
            put("printer", printerName)
            put("paper", paper)
            put("landscape", landscape)
            put("copies", copies.coerceAtLeast(1))
            put("pages", pagesArray)
        }

        postJson(host, port, "/print", payload.toString(), readTimeoutMs = 60_000)
    }

    private fun postJson(
        host: String,
        port: Int,
        path: String,
        jsonBody: String,
        readTimeoutMs: Int
    ) {
        val url = URL("http://${host.trim()}:$port$path")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 6000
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
