package jp.skb58.audipo2

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class LocalBridgeServer(
    private val context: Context,
    private val onShareLocalFile: (File, String, String) -> Unit
) {
    private data class UploadSession(
        val id: String,
        val mode: String,
        val fileName: String,
        val mimeType: String,
        val treeUri: String,
        val tempFile: File
    )

    val authToken: String = ByteArray(16).apply { SecureRandom().nextBytes(this) }
        .joinToString("") { "%02x".format(it) }

    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    private val uploads = ConcurrentHashMap<String, UploadSession>()
    @Volatile private var running = false

    val port: Int
        get() = serverSocket?.localPort ?: 0

    fun start() {
        if (running) return
        val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        running = true
        executor.execute {
            while (running) {
                try {
                    val sock = ss.accept()
                    executor.execute { handleClient(sock) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        uploads.values.forEach { try { it.tempFile.delete() } catch (_: Exception) {} }
        uploads.clear()
    }

    private fun corsHeaders(): String = buildString {
        append("Access-Control-Allow-Origin: https://skb58.github.io\r\n")
        append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
        append("Access-Control-Allow-Headers: X-Audipo-Token, Content-Type, Range\r\n")
        append("Access-Control-Expose-Headers: Content-Range, Accept-Ranges, Content-Length\r\n")
        append("Access-Control-Allow-Private-Network: true\r\n")
        append("Connection: close\r\n")
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 30000
                val input = BufferedInputStream(s.getInputStream(), 65536)
                val out = s.getOutputStream()

                val headerBytes = readHeaderBlock(input) ?: return
                val headerText = String(headerBytes, Charsets.ISO_8859_1)
                val lines = headerText.split("\r\n")
                if (lines.isEmpty()) return

                val reqParts = lines[0].split(" ")
                if (reqParts.size < 2) return
                val method = reqParts[0].uppercase()
                val rawTarget = reqParts[1]
                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val query = parseQuery(if (qIdx >= 0) rawTarget.substring(qIdx + 1) else "")

                val headers = HashMap<String, String>()
                for (i in 1 until lines.size) {
                    val colon = lines[i].indexOf(':')
                    if (colon > 0) {
                        val k = lines[i].substring(0, colon).trim().lowercase()
                        val v = lines[i].substring(colon + 1).trim()
                        headers[k] = v
                    }
                }

                if (method == "OPTIONS") {
                    out.write(("HTTP/1.1 204 No Content\r\n" + corsHeaders() + "\r\n").toByteArray())
                    out.flush()
                    return
                }

                val reqToken = headers["x-audipo-token"] ?: query["token"] ?: ""
                if (reqToken != authToken) {
                    sendJson(out, 403, JSONObject().put("ok", false).put("error", "forbidden"))
                    return
                }

                when {
                    method == "GET" && path == "/file" -> handleGetFile(query, headers, out)
                    method == "POST" && path == "/upload/start" -> handleUploadStart(query, out)
                    method == "POST" && path == "/upload/chunk" -> handleUploadChunk(query, headers, input, out)
                    method == "POST" && path == "/upload/commit" -> handleUploadCommit(query, out)
                    method == "POST" && path == "/upload/abort" -> handleUploadAbort(query, out)
                    else -> sendJson(out, 404, JSONObject().put("ok", false).put("error", "not_found"))
                }
            } catch (_: Exception) {
                // Broken pipe on seek/abort is normal for streaming audio
            }
        }
    }

    private fun handleGetFile(query: Map<String, String>, headers: Map<String, String>, out: OutputStream) {
        val uriStr = query["uri"] ?: run {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "missing_uri"))
            return
        }
        val uri = Uri.parse(uriStr)
        val cr = context.contentResolver
        val mime = cr.getType(uri) ?: "application/octet-stream"

        val pfd = try {
            cr.openFileDescriptor(uri, "r")
        } catch (_: Exception) {
            null
        } ?: run {
            sendJson(out, 404, JSONObject().put("ok", false).put("error", "cannot_open"))
            return
        }

        pfd.use { fd ->
            var totalSize = fd.statSize
            if (totalSize < 0) {
                totalSize = queryUriSize(uri)
            }
            if (totalSize <= 0) {
                sendJson(out, 404, JSONObject().put("ok", false).put("error", "empty_file"))
                return
            }

            val rangeHdr = headers["range"]
            var start = 0L
            var end = totalSize - 1L
            var isPartial = false

            if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
                val spec = rangeHdr.removePrefix("bytes=").substringBefore(",").trim()
                val dash = spec.indexOf('-')
                if (dash >= 0) {
                    val sPart = spec.substring(0, dash).trim()
                    val ePart = spec.substring(dash + 1).trim()
                    if (sPart.isNotEmpty()) {
                        start = sPart.toLongOrNull()?.coerceIn(0L, totalSize - 1L) ?: 0L
                        end = if (ePart.isNotEmpty()) {
                            ePart.toLongOrNull()?.coerceIn(start, totalSize - 1L) ?: (totalSize - 1L)
                        } else {
                            totalSize - 1L
                        }
                        isPartial = true
                    } else if (ePart.isNotEmpty()) {
                        val suffix = ePart.toLongOrNull() ?: 0L
                        start = (totalSize - suffix).coerceAtLeast(0L)
                        end = totalSize - 1L
                        isPartial = true
                    }
                }
            }

            val length = (end - start + 1L).coerceAtLeast(0L)
            val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n"
            val respHdr = buildString {
                append(statusLine)
                append(corsHeaders())
                append("Content-Type: $mime\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Length: $length\r\n")
                if (isPartial) {
                    append("Content-Range: bytes $start-$end/$totalSize\r\n")
                }
                append("\r\n")
            }
            out.write(respHdr.toByteArray(Charsets.ISO_8859_1))

            FileInputStream(fd.fileDescriptor).use { fis ->
                if (start > 0L) {
                    try {
                        fis.channel.position(start)
                    } catch (_: Exception) {
                        var remSkip = start
                        while (remSkip > 0) {
                            val skipped = fis.skip(remSkip)
                            if (skipped <= 0) break
                            remSkip -= skipped
                        }
                    }
                }
                val buf = ByteArray(65536)
                var remaining = length
                while (remaining > 0) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = fis.read(buf, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
                out.flush()
            }
        }
    }

    private fun handleUploadStart(query: Map<String, String>, out: OutputStream) {
        val mode = query["mode"] ?: "share"
        val rawName = sanitizeName(query["name"] ?: "audio.wav")
        val mime = query["mime"] ?: "application/octet-stream"
        val treeUri = query["treeUri"] ?: ""
        val id = UUID.randomUUID().toString().replace("-", "")

        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
        val tempFile = File(dir, "${id}_$rawName")
        if (tempFile.exists()) tempFile.delete()
        tempFile.createNewFile()

        uploads[id] = UploadSession(id, mode, rawName, mime, treeUri, tempFile)
        sendJson(out, 200, JSONObject().put("ok", true).put("uploadId", id))
    }

    private fun handleUploadChunk(
        query: Map<String, String>,
        headers: Map<String, String>,
        input: BufferedInputStream,
        out: OutputStream
    ) {
        val id = query["id"] ?: ""
        val session = uploads[id] ?: run {
            sendJson(out, 404, JSONObject().put("ok", false).put("error", "upload_not_found"))
            return
        }
        val offset = query["offset"]?.toLongOrNull() ?: 0L
        val contentLen = headers["content-length"]?.toLongOrNull() ?: 0L

        var written = 0L
        RandomAccessFile(session.tempFile, "rw").use { raf ->
            raf.seek(offset)
            val buf = ByteArray(65536)
            var remaining = contentLen
            while (remaining > 0) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n <= 0) break
                raf.write(buf, 0, n)
                remaining -= n
                written += n
            }
        }
        sendJson(out, 200, JSONObject().put("ok", true).put("written", written))
    }

    private fun handleUploadCommit(query: Map<String, String>, out: OutputStream) {
        val id = query["id"] ?: ""
        val session = uploads.remove(id) ?: run {
            sendJson(out, 404, JSONObject().put("ok", false).put("error", "upload_not_found"))
            return
        }

        try {
            when (session.mode) {
                "share" -> {
                    val shareDir = File(context.cacheDir, "shared").apply { mkdirs() }
                    val cleanTarget = File(shareDir, session.fileName)
                    if (cleanTarget.exists()) cleanTarget.delete()
                    val finalFile = if (session.tempFile.renameTo(cleanTarget)) cleanTarget else session.tempFile
                    onShareLocalFile(finalFile, session.fileName, session.mimeType)
                    sendJson(out, 200, JSONObject().put("ok", true).put("savedName", session.fileName))
                }
                "download" -> {
                    val savedName = saveFileToDownloads(session.tempFile, session.fileName, session.mimeType)
                    session.tempFile.delete()
                    sendJson(out, 200, JSONObject().put("ok", true).put("savedName", savedName))
                }
                "saf" -> {
                    val savedName = saveFileToSafDir(session.tempFile, session.treeUri, session.fileName, session.mimeType)
                    session.tempFile.delete()
                    sendJson(out, 200, JSONObject().put("ok", true).put("savedName", savedName))
                }
                else -> {
                    session.tempFile.delete()
                    sendJson(out, 400, JSONObject().put("ok", false).put("error", "unknown_mode"))
                }
            }
        } catch (e: Exception) {
            try { session.tempFile.delete() } catch (_: Exception) {}
            sendJson(out, 500, JSONObject().put("ok", false).put("error", e.message ?: "commit_error"))
        }
    }

    private fun handleUploadAbort(query: Map<String, String>, out: OutputStream) {
        val id = query["id"] ?: ""
        uploads.remove(id)?.tempFile?.delete()
        sendJson(out, 200, JSONObject().put("ok", true))
    }

    private fun saveFileToDownloads(src: File, fileName: String, mimeType: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val cr = context.contentResolver
            val itemUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            cr.openOutputStream(itemUri)?.use { dst ->
                FileInputStream(src).use { it.copyTo(dst, 65536) }
            } ?: throw IllegalStateException("MediaStore openOutputStream failed")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            cr.update(itemUri, values, null, null)
            return fileName
        } else {
            @Suppress("DEPRECATION")
            val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dlDir.mkdirs()
            val dst = File(dlDir, fileName)
            FileInputStream(src).use { i -> FileOutputStream(dst).use { o -> i.copyTo(o, 65536) } }
            return dst.name
        }
    }

    private fun saveFileToSafDir(src: File, treeOrDocUriStr: String, fileName: String, mimeType: String): String {
        val uri = Uri.parse(treeOrDocUriStr)
        val dir = DocumentFile.fromTreeUri(context, uri)
            ?: throw IllegalStateException("Invalid SAF directory URI")
        val created = dir.createFile(mimeType, fileName)
            ?: throw IllegalStateException("SAF createFile failed")
        context.contentResolver.openOutputStream(created.uri)?.use { dst ->
            FileInputStream(src).use { it.copyTo(dst, 65536) }
        } ?: throw IllegalStateException("SAF openOutputStream failed")
        return created.name ?: fileName
    }

    private fun queryUriSize(uri: Uri): Long {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0) return c.getLong(idx)
            }
        }
        return -1L
    }

    private fun readHeaderBlock(input: BufferedInputStream): ByteArray? {
        val baos = ByteArrayOutputStream(1024)
        var state = 0
        while (baos.size() < 65536) {
            val b = input.read()
            if (b < 0) return null
            baos.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) return baos.toByteArray()
        }
        return null
    }

    private fun parseQuery(qs: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        if (qs.isEmpty()) return map
        for (pair in qs.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun sanitizeName(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().ifEmpty { "audio.wav" }

    private fun sendJson(out: OutputStream, status: Int, obj: JSONObject) {
        val body = obj.toString().toByteArray(Charsets.UTF_8)
        val statusText = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }
        val hdr = "HTTP/1.1 $status $statusText\r\n" +
            corsHeaders() +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }
}
