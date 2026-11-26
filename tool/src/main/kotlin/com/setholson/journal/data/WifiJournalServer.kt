package com.setholson.journal.data

import com.setholson.journal.model.ImportReport
import com.setholson.journal.model.TranscriptionProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID

private data class MultipartPart(
    val fieldName: String,
    val fileName: String?,
    val bytes: ByteArray,
)

/**
 * Local Wi-Fi HTTP server for importing Day One exports (.zip / .json),
 * notes (.md / .txt), previous voice memos (.m4a / .mp3 / .wav), physical journal photos,
 * setting an optional transcription API key, and downloading backups.
 */
class WifiJournalServer(
    private val repository: JournalRepository,
    private val onImportComplete: (ImportReport) -> Unit,
    private val onConfigSaved: (String) -> Unit = {},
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
            ?: throw IllegalStateException("Connect to Wi-Fi and try again.")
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
                    val settings = repository.getSettings()
                    val summary = repository.getBackupSummary()
                    val hasKey = TranscriptionService.isConfigured(settings)
                    val statusLine = if (hasKey) {
                        "Configured (${TranscriptionProvider.fromId(settings.transcriptionProvider).label}: ${TranscriptionService.maskApiKey(settings.transcriptionApiKey)})"
                    } else {
                        "Not configured"
                    }
                    val sizeMb = String.format(Locale.US, "%.1f MB", summary.totalMediaBytes / (1024.0 * 1024.0))
                    val backupSummaryLine = "${summary.entryCount} entries &middot; ${summary.photoCount} photos &middot; ${summary.audioCount} voice memos ($sizeMb media)"
                    val html = PAGE_HTML
                        .replace("__BACKUP_SUMMARY__", backupSummaryLine)
                        .replace("__TRANSCRIPTION_STATUS__", statusLine)
                        .replace("__SELECTED_PROVIDER__", TranscriptionProvider.fromId(settings.transcriptionProvider).id)
                        .replace("__AUTO_TRANSCRIBE_CHECKED__", if (hasKey) "checked" else "")
                    sendResponse(output, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/export/zip" -> {
                    val entries = repository.getAllEntries()
                    val dateTag = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(System.currentTimeMillis())
                    val tmpZip = File(repository.rootFilesDir, "tmp_backup_${UUID.randomUUID().toString().take(8)}.zip")
                    try {
                        JournalImportParser.exportFullBackupZip(
                            entries = entries,
                            photosDir = repository.photosDir,
                            audioDir = repository.audioDir,
                            outputFile = tmpZip,
                        )
                        sendFileDownload(
                            output = output,
                            fileName = "LightJournal-FullBackup-$dateTag.zip",
                            contentType = "application/zip",
                            file = tmpZip,
                        )
                    } finally {
                        runCatching { tmpZip.delete() }
                    }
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
                method == "POST" && path == "/import/voice" -> {
                    handleVoiceMemoUpload(input, output, contentType, contentLength)
                }
                method == "POST" && path == "/config/transcription" -> {
                    handleTranscriptionConfig(input, output, contentType, contentLength)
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
        var totalAudio = 0
        var totalSkipped = 0
        val labels = mutableSetOf<String>()

        for (filePart in fileParts) {
            val fileName = filePart.fileName!!
            val lower = fileName.lowercase(Locale.US)
            val batch = runCatching {
                when {
                    lower.endsWith(".zip") -> {
                        JournalImportParser.parseZipExport(
                            zipBytes = filePart.bytes,
                            photosDir = repository.photosDir,
                            useCelsius = settings.useCelsius,
                            audioDir = repository.audioDir,
                        )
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
                    JournalImportParser.isAudioFileName(lower) -> {
                        val ext = fileName.substringAfterLast('.', "m4a")
                        val saved = repository.saveAudioBytes(filePart.bytes, ext)
                        val entry = JournalImportParser.parseStandaloneAudioEntry(fileName, saved)
                        ParsedImportBatch(listOf(entry), 0, "Voice Memos", extractedAudioCount = 1)
                    }
                    else -> null
                }
            }.getOrNull()

            if (batch != null) {
                val report = repository.importBatch(batch)
                totalEntries += report.entriesImported
                totalPhotos += report.photosImported
                totalAudio += report.audioImported
                totalSkipped += report.skippedDuplicates
                labels += report.sourceLabel
            }
        }

        val combined = ImportReport(
            entriesImported = totalEntries,
            photosImported = totalPhotos,
            skippedDuplicates = totalSkipped,
            sourceLabel = labels.joinToString(" + ").ifBlank { "Import" },
            audioImported = totalAudio,
        )
        onImportComplete(combined)

        val msg = "Imported $totalEntries entries, $totalPhotos photos, $totalAudio voice memos ($totalSkipped duplicates skipped)."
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
        val autoTranscribe = mpParts.firstOrNull { it.fieldName == "autoTranscribe" }?.bytes?.toString(Charsets.UTF_8)
            ?.trim()?.equals("true", ignoreCase = true) == true

        val savedPairs = mutableListOf<Pair<String, String>>()
        mpParts.filter { !it.fileName.isNullOrBlank() && it.bytes.isNotEmpty() }.forEach { part ->
            val origName = part.fileName!!
            val ext = origName.substringAfterLast('.', "jpg")
            savedPairs += repository.savePhotoBytes(part.bytes, ext) to origName
        }

        if (savedPairs.isEmpty()) {
            sendResponse(output, 400, "text/plain; charset=utf-8", "Select at least one image.".toByteArray())
            return
        }

        if (autoTranscribe) {
            val queued = PhotoTranscriptionQueue.enqueuePhotos(repository, savedPairs)
            val report = ImportReport(
                entriesImported = 0,
                photosImported = queued,
                skippedDuplicates = 0,
                sourceLabel = "Auto-Transcribe Queue",
            )
            onImportComplete(report)
            val msg = "Queued $queued page(s) for auto-transcription & date detection. Open Review on your Light Phone."
            sendResponse(output, 200, "text/plain; charset=utf-8", msg.toByteArray(Charsets.UTF_8))
            return
        }

        val savedFiles = savedPairs.map { it.first }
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

        val msg = "Saved entry with ${savedFiles.size} journal page photo(s)."
        sendResponse(output, 200, "text/plain; charset=utf-8", msg.toByteArray(Charsets.UTF_8))
    }

    private suspend fun handleVoiceMemoUpload(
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
        val mode = mpParts.firstOrNull { it.fieldName == "mode" }?.bytes?.toString(Charsets.UTF_8)?.trim().orEmpty()

        val audioParts = mpParts.filter { !it.fileName.isNullOrBlank() && it.bytes.isNotEmpty() }
        if (audioParts.isEmpty()) {
            sendResponse(output, 400, "text/plain; charset=utf-8", "Select at least one audio file.".toByteArray())
            return
        }

        var createdEntries = 0
        var savedCount = 0

        if (mode == "separate" || (audioParts.size > 1 && title.isBlank() && dateIso.isBlank() && notes.isBlank())) {
            for (part in audioParts) {
                val orig = part.fileName!!
                val ext = orig.substringAfterLast('.', "m4a")
                val saved = repository.saveAudioBytes(part.bytes, ext)
                val entry = JournalImportParser.parseStandaloneAudioEntry(orig, saved).copy(
                    locationName = location,
                )
                repository.saveEntry(entry)
                createdEntries++
                savedCount++
            }
        } else {
            val savedFiles = mutableListOf<String>()
            for (part in audioParts) {
                val ext = part.fileName!!.substringAfterLast('.', "m4a")
                savedFiles += repository.saveAudioBytes(part.bytes, ext)
            }
            val fallbackTitle = title.ifBlank {
                audioParts.first().fileName!!.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim()
            }
            repository.createVoiceMemoEntry(
                title = fallbackTitle,
                notes = notes,
                dateIso = dateIso.ifBlank { null },
                location = location,
                audioFileNames = savedFiles,
            )
            createdEntries = 1
            savedCount = savedFiles.size
        }

        onImportComplete(
            ImportReport(
                entriesImported = createdEntries,
                photosImported = 0,
                skippedDuplicates = 0,
                sourceLabel = "Voice Memos",
                audioImported = savedCount,
            ),
        )

        val msg = "Imported $savedCount voice memo(s) into $createdEntries journal entry/entries."
        sendResponse(output, 200, "text/plain; charset=utf-8", msg.toByteArray(Charsets.UTF_8))
    }

    private suspend fun handleTranscriptionConfig(
        input: BufferedInputStream,
        output: OutputStream,
        contentType: String,
        contentLength: Long,
    ) {
        val boundary = extractBoundary(contentType)
        if (boundary == null || contentLength <= 0L || contentLength > 64 * 1024) {
            sendResponse(output, 400, "text/plain; charset=utf-8", "Invalid request.".toByteArray())
            return
        }
        val bodyBytes = readExactBytes(input, contentLength.toInt())
        val mpParts = parseMultipart(bodyBytes, boundary)
        val providerRaw = mpParts.firstOrNull { it.fieldName == "provider" }?.bytes?.toString(Charsets.UTF_8)?.trim().orEmpty()
        val apiKey = mpParts.firstOrNull { it.fieldName == "apiKey" }?.bytes?.toString(Charsets.UTF_8)?.trim().orEmpty()
        val provider = TranscriptionProvider.fromId(providerRaw)

        val current = repository.getSettings()
        val updated = current.copy(
            transcriptionProvider = provider.id,
            transcriptionApiKey = apiKey,
        )
        repository.saveSettings(updated)

        val summary = if (apiKey.isEmpty()) {
            "Cleared transcription API key."
        } else {
            "Saved ${provider.label} key (${TranscriptionService.maskApiKey(apiKey)})."
        }
        onConfigSaved(summary)
        sendResponse(output, 200, "text/plain; charset=utf-8", summary.toByteArray(Charsets.UTF_8))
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
                break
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

    private fun sendFileDownload(output: OutputStream, fileName: String, contentType: String, file: File) {
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Disposition: attachment; filename=\"$fileName\"\r\n" +
            "Content-Length: ${file.length()}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        FileInputStream(file).use { fis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                output.write(buf, 0, read)
            }
        }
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
  <title>Light Journal</title>
  <style>
    body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; background:#000; color:#fff; max-width:680px; margin:0 auto; padding:24px; line-height:1.5; }
    h1 { font-weight:300; letter-spacing:0.5px; margin-bottom:4px; }
    h2 { font-weight:500; font-size:1.05rem; margin-top:0; }
    .sub { color:#aaa; font-size:0.88rem; margin-bottom:20px; }
    .card { border:1px solid #333; border-radius:10px; padding:18px; margin-bottom:16px; background:#0b0b0b; }
    input, textarea, select { width:100%; box-sizing:border-box; background:#141414; color:#fff; border:1px solid #444; border-radius:6px; padding:9px; margin:6px 0 12px; font-size:0.95rem; }
    button, a.btn { display:inline-block; background:#fff; color:#000; border:none; border-radius:6px; padding:10px 16px; font-weight:600; cursor:pointer; text-decoration:none; font-size:0.95rem; margin-right:8px; }
    a.btn.sec, button.sec { background:#111; color:#fff; border:1px solid #555; }
    .status { margin-top:10px; color:#ccc; font-size:0.9rem; }
  </style>
</head>
<body>
  <h1>Light Journal</h1>
  <div class="sub">Back up everything (entries + photos + voice memos) or transfer files over local Wi-Fi.</div>

  <div class="card">
    <h2>1. Export Complete Backup (Recommended)</h2>
    <p class="sub" style="margin-bottom:10px;"><strong>__BACKUP_SUMMARY__</strong><br/>Downloads one clean <code>.zip</code> containing formatted Markdown (<code>Journal.md</code> + per-entry <code>entries/*.md</code>), all <code>photos/</code>, all <code>audio/</code> voice memos, and a lossless <code>LightJournal-Backup.json</code> that can be re-imported right back into Journal.</p>
    <a class="btn" href="/export/zip">Download Complete Backup (.zip)</a>
    <div style="margin-top:10px;">
      <a class="btn sec" href="/export/json">Text JSON Only</a>
      <a class="btn sec" href="/export/markdown">Markdown Only</a>
    </div>
  </div>

  <div class="card">
    <h2>2. Import Backup, Day One (.zip / .json), or Notes (.md / .txt)</h2>
    <p class="sub" style="margin-bottom:10px;">Restores Light Journal Full Backup <code>.zip</code> archives (entries, photos &amp; voice memos) as well as Day One exports and Markdown/text notes.</p>
    <input type="file" id="journalFiles" multiple accept=".zip,.json,.md,.txt,.m4a,.mp3,.wav,.aac,.ogg" />
    <button onclick="uploadJournal()">Import Files</button>
    <div id="journalStatus" class="status"></div>
  </div>

  <div class="card">
    <h2>3. Import Previous Voice Memos</h2>
    <p class="sub" style="margin-bottom:10px;">Upload .m4a, .mp3, .wav, .aac, or .ogg memos. Filenames with YYYY-MM-DD auto-date.</p>
    <input type="text" id="vTitle" placeholder="Entry title (optional — blank imports each file separately)" />
    <input type="date" id="vDate" />
    <input type="text" id="vLocation" placeholder="Location (optional)" />
    <textarea id="vNotes" rows="2" placeholder="Notes or transcript (optional)"></textarea>
    <input type="file" id="voiceFiles" multiple accept="audio/*,.m4a,.mp3,.wav,.aac,.ogg,.3gp,.flac" />
    <button onclick="uploadVoice()">Import Voice Memos</button>
    <div id="voiceStatus" class="status"></div>
  </div>

  <div class="card">
    <h2>4. Batch Physical Journal Photos (Auto-Transcribe &amp; Auto-Date)</h2>
    <p class="sub" style="margin-bottom:10px;">Select 1 or 50+ notebook page photos at once. With Auto-Transcribe checked, each page is transcribed immediately, dated from the handwritten date on the page, and added to your phone's Review Queue.</p>
    <label style="display:flex;align-items:center;gap:8px;margin:8px 0 12px;cursor:pointer;">
      <input type="checkbox" id="pAutoTranscribe" __AUTO_TRANSCRIBE_CHECKED__ style="width:auto;margin:0;" onchange="toggleManualPhotoFields()" />
      <span><strong>Auto-transcribe &amp; auto-date each page into Review Queue</strong></span>
    </label>
    <div id="pManualFields">
      <input type="text" id="pTitle" placeholder="Entry title (e.g. Summer 2024 Notebook)" />
      <input type="date" id="pDate" />
      <input type="text" id="pLocation" placeholder="Location (optional)" />
      <textarea id="pNotes" rows="2" placeholder="Notes or transcript (optional)"></textarea>
    </div>
    <input type="file" id="photoFiles" multiple accept="image/*" />
    <button onclick="uploadPhotos()">Upload Journal Photos</button>
    <div id="photoStatus" class="status"></div>
  </div>

  <div class="card">
    <h2>5. Voice &amp; Handwriting Transcription Key</h2>
    <p class="sub" style="margin-bottom:10px;">Status: <strong id="tCurrent">__TRANSCRIPTION_STATUS__</strong><br/>Stored only on your Light Phone. Gemini (aistudio.google.com) offers a free tier and transcribes both voice memos and handwritten notebook photos.</p>
    <select id="tProvider">
      <option value="GEMINI">Google Gemini (3.8 Flash+)</option>
      <option value="OPENAI">OpenAI (Whisper + GPT-4o-mini)</option>
    </select>
    <input type="password" id="tKey" placeholder="Paste API key (leave blank + Save to clear)" />
    <button onclick="saveTranscription()">Save Key to Phone</button>
    <div id="tStatus" class="status"></div>
  </div>

<script>
document.getElementById('tProvider').value = '__SELECTED_PROVIDER__';
function toggleManualPhotoFields() {
  const auto = document.getElementById('pAutoTranscribe').checked;
  document.getElementById('pManualFields').style.display = auto ? 'none' : 'block';
}
toggleManualPhotoFields();
async function uploadJournal() {
  const files = document.getElementById('journalFiles').files;
  const st = document.getElementById('journalStatus');
  if (!files.length) { st.textContent = 'Select one or more files first.'; return; }
  st.textContent = 'Uploading...';
  const fd = new FormData();
  for (const f of files) fd.append('file', f, f.name);
  try {
    const res = await fetch('/import/journal', { method: 'POST', body: fd });
    st.textContent = await res.text();
  } catch (e) { st.textContent = 'Error: ' + e; }
}
async function uploadVoice() {
  const files = document.getElementById('voiceFiles').files;
  const st = document.getElementById('voiceStatus');
  if (!files.length) { st.textContent = 'Select at least one audio file.'; return; }
  st.textContent = 'Uploading voice memos...';
  const fd = new FormData();
  fd.append('title', document.getElementById('vTitle').value);
  fd.append('date', document.getElementById('vDate').value);
  fd.append('location', document.getElementById('vLocation').value);
  fd.append('notes', document.getElementById('vNotes').value);
  for (const f of files) fd.append('audio', f, f.name);
  try {
    const res = await fetch('/import/voice', { method: 'POST', body: fd });
    st.textContent = await res.text();
  } catch (e) { st.textContent = 'Error: ' + e; }
}
async function uploadPhotos() {
  const files = Array.from(document.getElementById('photoFiles').files);
  const st = document.getElementById('photoStatus');
  if (!files.length) { st.textContent = 'Select at least one image.'; return; }
  const autoTranscribe = document.getElementById('pAutoTranscribe').checked;
  try {
    if (autoTranscribe) {
      // Upload in smooth chunks of 4 so even 50+ high-res photos stream cleanly and
      // transcription starts immediately on page 1 while later pages upload.
      const chunkSize = 4;
      let uploaded = 0;
      for (let i = 0; i < files.length; i += chunkSize) {
        const chunk = files.slice(i, i + chunkSize);
        st.textContent = 'Uploading & queuing ' + (uploaded + 1) + '–' + (uploaded + chunk.length) + ' of ' + files.length + '...';
        const fd = new FormData();
        fd.append('autoTranscribe', 'true');
        for (const f of chunk) fd.append('photo', f, f.name);
        const res = await fetch('/import/photos', { method: 'POST', body: fd });
        if (!res.ok) { st.textContent = 'Error: ' + await res.text(); return; }
        uploaded += chunk.length;
      }
      st.textContent = 'Queued ' + uploaded + ' photo(s) for auto-transcription & date detection! Check Review on your Light Phone.';
    } else {
      st.textContent = 'Uploading photos...';
      const fd = new FormData();
      fd.append('autoTranscribe', 'false');
      fd.append('title', document.getElementById('pTitle').value);
      fd.append('date', document.getElementById('pDate').value);
      fd.append('location', document.getElementById('pLocation').value);
      fd.append('notes', document.getElementById('pNotes').value);
      for (const f of files) fd.append('photo', f, f.name);
      const res = await fetch('/import/photos', { method: 'POST', body: fd });
      st.textContent = await res.text();
    }
  } catch (e) { st.textContent = 'Error: ' + e; }
}
async function saveTranscription() {
  const st = document.getElementById('tStatus');
  st.textContent = 'Saving...';
  const fd = new FormData();
  fd.append('provider', document.getElementById('tProvider').value);
  fd.append('apiKey', document.getElementById('tKey').value);
  try {
    const res = await fetch('/config/transcription', { method: 'POST', body: fd });
    const txt = await res.text();
    st.textContent = txt;
    document.getElementById('tCurrent').textContent = txt;
    document.getElementById('tKey').value = '';
  } catch (e) { st.textContent = 'Error: ' + e; }
}
</script>
</body>
</html>
        """.trimIndent()
    }
}
