package com.peno.recapmm

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class LocalVideoServer(
    private val context: Context,
    private val uriLookup: (String) -> Uri?
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var pool: ExecutorService? = null

    @Volatile
    var port: Int = -1
        private set

    fun start(): Int {
        if (running.get() && port > 0) return port
        return try {
            val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            port = socket.localPort
            running.set(true)
            val exec = Executors.newCachedThreadPool { r ->
                Thread(r, "peno-local-video").apply { isDaemon = true }
            }
            pool = exec
            acceptThread = Thread({
                while (running.get()) {
                    try {
                        val client = socket.accept()
                        exec.execute { handleClient(client) }
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }, "peno-local-video-accept").apply {
                isDaemon = true
                start()
            }
            port
        } catch (_: Exception) {
            port = -1
            running.set(false)
            -1
        }
    }

    fun getStreamUrl(projectId: String): String {
        val p = if (port > 0) port else start()
        if (p <= 0 || projectId.isBlank()) return ""
        return "http://127.0.0.1:$p/video?pid=${Uri.encode(projectId)}"
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { pool?.shutdownNow() } catch (_: Exception) {}
        pool = null
        port = -1
    }

    private fun handleClient(socket: Socket) {
        var pfd: ParcelFileDescriptor? = null
        try {
            socket.soTimeout = 15000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val out = BufferedOutputStream(socket.getOutputStream())

            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawPath = parts[1]

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    if (key == "range") rangeHeader = value
                }
            }

            if (method == "OPTIONS") {
                val resp = "HTTP/1.1 204 No Content\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                    "Access-Control-Allow-Headers: Range\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(resp.toByteArray())
                out.flush()
                return
            }

            if (method != "GET" && method != "HEAD") {
                writeSimple(out, "405 Method Not Allowed", "Method Not Allowed")
                return
            }

            val pid = extractQueryParam(rawPath, "pid")
            if (pid.isNullOrBlank()) {
                writeSimple(out, "400 Bad Request", "Missing pid")
                return
            }

            val uri = uriLookup(pid)
            if (uri == null) {
                writeSimple(out, "404 Not Found", "Local video not found")
                return
            }

            val resolver = context.contentResolver
            val mime = try { resolver.getType(uri) ?: "video/mp4" } catch (_: Exception) { "video/mp4" }
            pfd = try { resolver.openFileDescriptor(uri, "r") } catch (_: Exception) { null }
            if (pfd == null) {
                writeSimple(out, "404 Not Found", "Cannot open local video")
                return
            }

            val totalLen = pfd.statSize
            if (totalLen <= 0L) {
                // Unknown size fallback: stream as 200 OK without Content-Length
                val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: $mime\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.flush()
                if (method == "GET") {
                    FileInputStream(pfd.fileDescriptor).use { fis ->
                        val buf = ByteArray(64 * 1024)
                        while (running.get()) {
                            val r = fis.read(buf)
                            if (r <= 0) break
                            out.write(buf, 0, r)
                        }
                        out.flush()
                    }
                }
                return
            }

            var start = 0L
            var end = totalLen - 1L
            var isPartial = false

            if (!rangeHeader.isNullOrBlank() && rangeHeader.lowercase().startsWith("bytes=")) {
                val spec = rangeHeader.substring(6).split(",")[0].trim()
                val dash = spec.indexOf('-')
                if (dash >= 0) {
                    val sStr = spec.substring(0, dash).trim()
                    val eStr = spec.substring(dash + 1).trim()
                    if (sStr.isEmpty() && eStr.isNotEmpty()) {
                        val suffix = eStr.toLongOrNull() ?: 0L
                        start = (totalLen - suffix).coerceAtLeast(0L)
                        end = totalLen - 1L
                        isPartial = true
                    } else if (sStr.isNotEmpty()) {
                        start = sStr.toLongOrNull() ?: 0L
                        end = if (eStr.isNotEmpty()) (eStr.toLongOrNull() ?: (totalLen - 1L)) else (totalLen - 1L)
                        isPartial = true
                    }
                }
            }

            if (start >= totalLen || start > end) {
                val resp = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                    "Content-Range: bytes */$totalLen\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(resp.toByteArray())
                out.flush()
                return
            }

            end = end.coerceAtMost(totalLen - 1L)
            val contentLen = end - start + 1L

            val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
            val sb = StringBuilder()
            sb.append(statusLine).append("\r\n")
            sb.append("Content-Type: ").append(mime).append("\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Content-Length: ").append(contentLen).append("\r\n")
            if (isPartial) {
                sb.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(totalLen).append("\r\n")
            }
            sb.append("Access-Control-Allow-Origin: *\r\n")
            sb.append("Cache-Control: no-store\r\n")
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray())
            out.flush()

            if (method == "GET") {
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    val channel = fis.channel
                    channel.position(start)
                    val buf = ByteArray(64 * 1024)
                    var remaining = contentLen
                    while (remaining > 0L && running.get()) {
                        val toRead = if (remaining > buf.size) buf.size else remaining.toInt()
                        val r = fis.read(buf, 0, toRead)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                        remaining -= r
                    }
                    out.flush()
                }
            }
        } catch (_: Exception) {
            // Client aborted/seeked away — expected for <video> Range streaming
        } finally {
            try { pfd?.close() } catch (_: Exception) {}
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun extractQueryParam(rawPath: String, key: String): String? {
        val qIdx = rawPath.indexOf('?')
        if (qIdx < 0 || qIdx >= rawPath.length - 1) return null
        val query = rawPath.substring(qIdx + 1)
        for (pair in query.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == key) {
                return try { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") } catch (_: Exception) { pair.substring(eq + 1) }
            }
        }
        return null
    }

    private fun writeSimple(out: BufferedOutputStream, status: String, body: String) {
        val bytes = body.toByteArray()
        val resp = "HTTP/1.1 $status\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(resp.toByteArray())
        out.write(bytes)
        out.flush()
    }
}
