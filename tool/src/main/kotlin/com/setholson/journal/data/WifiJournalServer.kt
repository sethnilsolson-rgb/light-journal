package com.setholson.journal.data

import com.setholson.journal.model.ImportReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale

private data class MultipartPart(
    val fieldName: String,
    val fileName: String?,
    val bytes: ByteArray,
)

/**
 * Local Wi-Fi HTTP server for seamlessly importing Day One exports (.zip / .json),
 * plain notes (.md / .txt), physical journal page photos, and downloading full backups.
 * Automatically stops whenever the user leaves the Import screen or locks the phone.
 */
class WifiJournalServer(
    private val repository: JournalRepository,
    private val onImportComplete: (ImportReport) -> Unit,
) {
    private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null

    val isRunning: Boolean
        get() = serverSocket != null && !(serverSocket?.isClosed ?: true)

    var boundPort: Int = 0
        private set

    fun start(): Result<String> = runCatching {
        stop()
        val socket = bindFirstAvailablePort(listOf(8080, 8765, 8888, 0))
        serverSocket = socket
        boundPort = socket.localPort

        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = serverScope
        acceptJob = serverScope.launch {
            while (isActive && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    launch { handleClient(client) }
                } catch (_: Throwable) {
                    if (socket.isClosed) break
                }
            }
        }

        val ip = findLocalIpv4Address()
            ?: throw IllegalStateException("No Wi-Fi IP found. Connect your Light Phone to Wi-Fi and try again.")
        "http://$ip:$boundPort"
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        scope?.cancel()
        scope = null
        boundPort = 0
    }

    private fun bindFirstAvailablePort(ports: List<Int>): ServerSocket {
        var lastError: Throwable? = null
        for (port in ports) {
            try {
                return ServerSocket(port).apply { reuseAddress = true }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("Could not open local Wi-Fi port.")
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 90_000
            val input = BufferedInputStream(client.getInputStream(), 64 * 1024)
            val output = client.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val path = parts[1].substringBefore('?')

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                        line.substring(colon + 1).trim()
                }
            }

            val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
            val contentType = headers["content-type"].orEmpty()

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    sendResponse(output, 200, "text/html; charset=utf-8", PAGE_HTML.toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/export/json" -> {
                    val entries = repository.getAllEntries()
                    val payload = JournalImportParser.exportBackupJson(entries).toByteArray(Charsets.UTF_8)
                    sendDownload(output, "LightJournal-Backup.json", "application/json; charset=utf-8", payload)
                }
                method == "GET" && path == "/export/markdown" -> {
                    val entries = repository.getAllEntries()
                    val payload = JournalImportParser.exportMarkdown(entries).toByteArray(Charsets.UTF_8)
                    sendDownload(output, "LightJournal-Export.md", "text/markdown; charset=utf-8", payload)
                }
                method == "POST" && path == "/import/journal" -> {
                    handleJournalImport(input, output, contentType, contentLength)
                }
                method == "POST" && path == "/import/photos" -> {
                    handlePhysicalPhotoUpload(input, output, contentType, contentLength)
                }
                else -> {
                    sendResponse(output, 404, "text/plain; charset=utf-8", "Not found".toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    private suspend fun handleJournalImport(
        input: BufferedInputStream,
        output: OutputStream,
        contentType: String,
        contentLength: Long,
    ) {
        val boundary = extractBoundary(contentType)
        if (boundary == null || contentLength <= 0L || contentLength > MAX_UPLOAD_BYTES) {
            sendResponse(output, 400, "text/plain; charset=utf-8", "Invalid or oversized upload (max 150 MB).".toByteArray())
            return
        }
        val bodyBytes = readExactBytes(input, contentLength.toInt())
        val mpParts = parseMultipart(bodyBytes, boundary)
        val fileParts = mpParts.filter { !it.fileName.isNullOrBlank() && it.bytes.isNotEmpty() }
        if (fileParts.isEmpty()) {
            sendResponse(output, 400, "text/plain; charset=utf-8", "No files selected.".toByteArray())
            return
        }

        val settings = repository.getSettings()
        var totalEntries = 0
        var totalPhotos = 0
        var totalSkipped = 0
        val labels = mutableSetOf<String>()

        for (filePart in fileParts) {
            val fileName = filePart.fileName!!
            val lower = fileName.lowercase(Locale.US)
            val batch = runCatching {
                when {
                    lower.endsWith(".zip") -> {
                        JournalImportParser.parseZipExport(filePart.bytes, repository.photosDir, settings.useCelsius)
                    }
                    lower.endsWith(".json") -> {
                        JournalImportParser.parseDayOneJson(
                            rawJson = filePart.bytes.toString(Charsets.UTF_8),
                            useCelsius = settings.useCelsius,
                        )
                    }
                    lower.endsWith(".md") || lower.endsWith(".txt") -> {
                        val note = JournalImportParser.parseNoteFile(fileName, filePart.bytes.toString(Charsets.UTF_8))
                        ParsedImportBatch(listOf(note), 0, "Notes")
                    }
                    else -> null
                }
            }.getOrNull()

            if (batch != null) {
                val report = repository.importBatch(batch)
                totalEntries += report.entriesImported
                totalPhotos += report.photosImported
                totalSkipped += report.skippedDuplicates
                labels += report.sourceLabel
            }
        }

        val combined = ImportReport(
            entriesImported = totalEntries,
            photosImported = totalPhotos,
            skippedDuplicates = totalSkipped,
            sourceLabel = labels.joinToString(" + ").ifBlank { "Import" },
        )
        onImportComplete(combined)

        val msg = "Imported $totalEntries entries and $totalPhotos photos ($totalSkipped duplicates skipped)."
        sendResponse(output, 200, "text/plain; charset=utf-8", msg.toByteArray(Charsets.UTF_8))
    }

    private suspend fun handlePhysicalPhotoUpload(
        input: BufferedInputStream,
        output: OutputStream,
        contentType: String,
        contentLength: Long,
    ) {
        val boundary = extractBoundary(contentType)
        if (boundary == null || contentLength <= 0L || contentLength > MAX_UPLOAD_BYTES) {
            sendResponse(output, 400, "text/plain; charset=utf-8", "Invalid or oversized upload.".toByteArray())
            return
        }
        val bodyBytes = readExactBytes(input, contentLength.toInt())
        val mpParts = parseMultipart(bodyBytes, boundary)

        val title = mpParts.firstOrNull { it.fieldName == "title" }?.bytes?.toString(Charsets.UTF_8)?.trim().orEmpty()
        val dateIso = mpParts.firstOrNull { it.fieldName == "date" }?.bytes?.toString(Charsets.UTF_8)?.trim().orEmpty()
        val location = mpParts.firstOrNull { it.fieldName == "location" }?.bytes?.toString(Charsets.UTF_8)?.trim().orEmpty()
        val notes = mpParts.firstOrNull { it.fieldName == "notes" }?.bytes?.toString(Charsets.UTF_8)?.trim().orEmpty()

        val savedFiles = mutableListOf<String>()
        mpParts.filter { !it.fileName.isNullOrBlank() && it.bytes.isNotEmpty() }.forEach { part ->
            val ext = part.fileName!!.substringAfterLast('.', "jpg")
            savedFiles += repository.savePhotoBytes(part.bytes, ext)
        }

        if (savedFiles.isEmpty()) {
            sendResponse(output, 400, "text/plain; charset=utf-8", "Select at least one journal page image.".toByteArray())
            return
        }

        repository.createPhysicalJournalEntry(
            title = title,
            notes = notes,
            dateIso = dateIso.ifBlank { null },
            location = location,
            photoFileNames = savedFiles,
        )

        val report = ImportReport(
            entriesImported = 1,
            photosImported = savedFiles.size,
            skippedDuplicates = 0,
            sourceLabel = "Physical Journal Photos",
        )
        onImportComplete(report)

        val msg = "Created journal entry with ${savedFiles.size} physical journal page photo(s)!"
        sendResponse(output, 200, "text/plain; charset=utf-8", msg.toByteArray(Charsets.UTF_8))
    }

    private fun extractBoundary(contentType: String): String? {
        val idx = contentType.indexOf("boundary=", ignoreCase = true)
        if (idx < 0) return null
        return contentType.substring(idx + 9).trim().trim('"').substringBefore(';')
    }

    private fun parseMultipart(body: ByteArray, boundary: String): List<MultipartPart> {
        val results = mutableListOf<MultipartPart>()
        val delimiter = "--$boundary".toByteArray(Charsets.ISO_8859_1)
        val headerSep = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

        var pos = indexOfBytes(body, delimiter, 0)
        while (pos >= 0) {
            val partStart = pos + delimiter.size
            if (partStart + 1 < body.size && body[partStart] == '-'.code.toByte() && body[partStart + 1] == '-'.code.toByte()) {
                break // closing boundary
            }
            val nextBoundary = indexOfBytes(body, delimiter, partStart)
            if (nextBoundary < 0) break

            val headerEnd = indexOfBytes(body, headerSep, partStart)
            if (headerEnd in partStart until nextBoundary) {
                val headersRaw = String(body, partStart, headerEnd - partStart, Charsets.UTF_8)
                val dataStart = headerEnd + 4
                var dataEnd = nextBoundary
                if (dataEnd >= 2 && body[dataEnd - 2] == '\r'.code.toByte() && body[dataEnd - 1] == '\n'.code.toByte()) {
                    dataEnd -= 2
                }
                val contentDisposition = headersRaw.lines()
                    .firstOrNull { it.lowercase(Locale.US).contains("content-disposition") }
                    .orEmpty()
                val fieldName = Regex("""name="([^"]+)"""").find(contentDisposition)?.groupValues?.get(1).orEmpty()
                val fileName = Regex("""filename="([^"]*)"""").find(contentDisposition)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                val payload = if (dataEnd > dataStart) body.copyOfRange(dataStart, dataEnd) else ByteArray(0)
                results += MultipartPart(fieldName, fileName, payload)
            }
            pos = nextBoundary
        }
        return results
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, start: Int): Int {
        if (needle.isEmpty() || start + needle.size > haystack.size) return -1
        outer@ for (i in start..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        val out = ByteArrayOutputStream(length.coerceAtMost(1024 * 1024))
        val buf = ByteArray(16 * 1024)
        var remaining = length
        while (remaining > 0) {
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (prev == '\r'.code && sb.isNotEmpty()) sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            prev = b
        }
    }

    private fun sendResponse(output: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val statusText = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            else -> "Not Found"
        }
        val header = "HTTP/1.1 $status $statusText\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun sendDownload(output: OutputStream, fileName: String, contentType: String, body: ByteArray) {
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Disposition: attachment; filename=\"$fileName\"\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun findLocalIpv4Address(): String? {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses.toList()) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                    return addr.hostAddress
                }
            }
        }
        return null
    }

    companion object {
        private const val MAX_UPLOAD_BYTES = 150L * 1024L * 1024L

        private val PAGE_HTML = """
<!doctype html>
<html>
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>Light Journal — Import & Backup</title>
  <style>
    body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; background:#000; color:#fff; max-width:680px; margin:0 auto; padding:24px; line-height:1.5; }
    h1 { font-weight:300; letter-spacing:0.5px; margin-bottom:4px; }
    h2 { font-weight:500; font-size:1.1rem; margin-top:0; }
    .sub { color:#aaa; font-size:0.9rem; margin-bottom:24px; }
    .card { border:1px solid #333; border-radius:10px; padding:18px; margin-bottom:18px; background:#0b0b0b; }
    input, textarea { width:100%; box-sizing:border-box; background:#141414; color:#fff; border:1px solid #444; border-radius:6px; padding:9px; margin:6px 0 12px; font-size:0.95rem; }
    button, a.btn { display:inline-block; background:#fff; color:#000; border:none; border-radius:6px; padding:10px 16px; font-weight:600; cursor:pointer; text-decoration:none; font-size:0.95rem; margin-right:8px; }
    a.btn.sec { background:#111; color:#fff; border:1px solid #555; }
    .status { margin-top:10px; color:#ccc; font-size:0.9rem; }
  </style>
</head>
<body>
  <h1>Light Journal</h1>
  <div class="sub">Import Day One journals, notes, or photos of handwritten physical journals directly over Wi-Fi.</div>

  <div class="card">
    <h2>1. Import Day One (.zip / .json) or Notes (.md / .txt)</h2>
    <p class="sub" style="margin-bottom:10px;">Supports Day One JSON/ZIP exports (with embedded photos, dates, location & weather) and Markdown/Text notes.</p>
    <input type="file" id="journalFiles" multiple accept=".zip,.json,.md,.txt" />
    <button onclick="uploadJournal()">Import Entries</button>
    <div id="journalStatus" class="status"></div>
  </div>

  <div class="card">
    <h2>2. Consolidate Physical Journal Photos</h2>
    <p class="sub" style="margin-bottom:10px;">Upload photos or scans of handwritten pages into a dated journal entry.</p>
    <input type="text" id="pTitle" placeholder="Entry title (e.g. Summer 2024 Notebook)" />
    <input type="date" id="pDate" />
    <input type="text" id="pLocation" placeholder="Location (optional)" />
    <textarea id="pNotes" rows="3" placeholder="Summary or transcription notes (optional)"></textarea>
    <input type="file" id="photoFiles" multiple accept="image/*" />
    <button onclick="uploadPhotos()">Save Physical Journal Entry</button>
    <div id="photoStatus" class="status"></div>
  </div>

  <div class="card">
    <h2>3. Export Backup</h2>
    <a class="btn sec" href="/export/json">Download JSON Backup</a>
    <a class="btn sec" href="/export/markdown">Download Markdown</a>
  </div>

<script>
async function uploadJournal() {
  const files = document.getElementById('journalFiles').files;
  const st = document.getElementById('journalStatus');
  if (!files.length) { st.textContent = 'Select one or more files first.'; return; }
  st.textContent = 'Uploading & importing...';
  const fd = new FormData();
  for (const f of files) fd.append('file', f, f.name);
  try {
    const res = await fetch('/import/journal', { method: 'POST', body: fd });
    st.textContent = await res.text();
  } catch (e) { st.textContent = 'Error: ' + e; }
}
async function uploadPhotos() {
  const files = document.getElementById('photoFiles').files;
  const st = document.getElementById('photoStatus');
  if (!files.length) { st.textContent = 'Select at least one image.'; return; }
  st.textContent = 'Uploading journal photos...';
  const fd = new FormData();
  fd.append('title', document.getElementById('pTitle').value);
  fd.append('date', document.getElementById('pDate').value);
  fd.append('location', document.getElementById('pLocation').value);
  fd.append('notes', document.getElementById('pNotes').value);
  for (const f of files) fd.append('photo', f, f.name);
  try {
    const res = await fetch('/import/photos', { method: 'POST', body: fd });
    st.textContent = await res.text();
  } catch (e) { st.textContent = 'Error: ' + e; }
}
</script>
</body>
</html>
        """.trimIndent()
    }
}
