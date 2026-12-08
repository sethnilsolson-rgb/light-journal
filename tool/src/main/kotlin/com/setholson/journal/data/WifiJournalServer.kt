package com.setholson.journal.data

import com.setholson.journal.model.ImportReport
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.setholson.journal.model.TranscriptionProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.UUID

private data class MultipartPart(
    val fieldName: String,
    val fileName: String?,
    val bytes: ByteArray,
)

@Serializable
private data class WebEntrySummaryDto(
    val id: Long,
    val title: String,
    val date: String,
    val mood: String,
    val tags: List<String>,
    val location: String,
    val starred: Boolean,
    val snippet: String,
    val photoCount: Int,
    val audioCount: Int,
    val updatedAt: Long,
)

@Serializable
private data class WebEntryDetailDto(
    val id: Long,
    val title: String,
    val date: String,
    val body: String,
    val mood: String,
    val tags: List<String>,
    val location: String,
    val weather: String,
    val circumstances: String,
    val starred: Boolean,
)

@Serializable
private data class WebSaveEntryRequest(
    val id: Long? = null,
    val title: String = "",
    val date: String = "",
    val body: String = "",
    val mood: String = "NONE",
    val tags: List<String> = emptyList(),
    val location: String = "",
    val starred: Boolean = false,
)

/**
 * Local Wi-Fi HTTP server for:
 * 1. Live Laptop Browser Journal Editor (create, read, search, edit, delete entries over Wi-Fi)
 * 2. Easy GitHub Cloud Sync setup (paste repo + token from laptop so phone syncs over cellular too!)
 * 3. Importing Day One exports (.zip / .json), notes (.md / .txt), voice memos, physical journal photos,
 *    setting an optional transcription API key, and downloading Complete Backups (.zip).
 */
class WifiJournalServer(
    private val repository: JournalRepository,
    private val onImportComplete: (ImportReport) -> Unit,
    private val onConfigSaved: (String) -> Unit = {},
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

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
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore('?')
            val queryString = rawTarget.substringAfter('?', "")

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
                    val ghConfigured = JournalGitHubSync.isConfigured(settings)
                    val cleanTokenLen = JournalGitHubSync.sanitizeToken(settings.githubToken).length
                    val ghStatusLine = if (ghConfigured) {
                        val lastPart = settings.githubLastSyncStatus.takeIf { it.isNotBlank() }?.let { " · Last: $it" } ?: ""
                        "Connected to ${JournalGitHubSync.normalizeRepoSlug(settings.githubRepo)} (${settings.githubBranch.ifBlank { "main" }}/${settings.githubFolder.ifBlank { "entries" }}, token ${JournalGitHubSync.maskToken(settings.githubToken)} [$cleanTokenLen chars])$lastPart"
                    } else {
                        "Not configured"
                    }
                    val sizeMb = String.format(Locale.US, "%.1f MB", summary.totalMediaBytes / (1024.0 * 1024.0))
                    val backupSummaryLine = "${summary.entryCount} entries &middot; ${summary.photoCount} photos &middot; ${summary.audioCount} voice memos ($sizeMb media)"
                    val html = PAGE_HTML
                        .replace("__BACKUP_SUMMARY__", backupSummaryLine)
                        .replace("__TRANSCRIPTION_STATUS__", htmlEscape(statusLine))
                        .replace("__SELECTED_PROVIDER__", TranscriptionProvider.fromId(settings.transcriptionProvider).id)
                        .replace("__AUTO_TRANSCRIBE_CHECKED__", if (hasKey) "checked" else "")
                        .replace("__GH_STATUS__", htmlEscape(ghStatusLine))
                        .replace("__GH_REPO__", htmlEscape(settings.githubRepo))
                        .replace("__GH_BRANCH__", htmlEscape(settings.githubBranch.ifBlank { "main" }))
                        .replace("__GH_FOLDER__", htmlEscape(settings.githubFolder.ifBlank { "entries" }))
                        .replace("__GH_AUTOSYNC_CHECKED__", if (settings.githubAutoSync) "checked" else "")
                    sendResponse(output, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/api/entries" -> {
                    val entries = repository.getAllEntries().map { e ->
                        val snippet = e.body.replace(Regex("\\s+"), " ").trim().take(120)
                        WebEntrySummaryDto(
                            id = e.id,
                            title = e.title,
                            date = String.format(Locale.US, "%04d-%02d-%02d", e.year, e.month, e.dayOfMonth),
                            mood = e.mood.name,
                            tags = e.tags,
                            location = e.locationName,
                            starred = e.starred,
                            snippet = snippet,
                            photoCount = e.photoFiles.size,
                            audioCount = e.audioFiles.size,
                            updatedAt = e.updatedAtEpochMs,
                        )
                    }
                    sendResponse(
                        output,
                        200,
                        "application/json; charset=utf-8",
                        json.encodeToString(entries).toByteArray(Charsets.UTF_8),
                    )
                }
                method == "GET" && path == "/api/entry" -> {
                    val id = parseQueryParams(queryString)["id"]?.toLongOrNull()
                    val entry = id?.let { repository.getEntryById(it) }
                    if (entry == null) {
                        sendResponse(output, 404, "application/json; charset=utf-8", """{"error":"Entry not found"}""".toByteArray())
                    } else {
                        val dto = WebEntryDetailDto(
                            id = entry.id,
                            title = entry.title,
                            date = String.format(Locale.US, "%04d-%02d-%02d", entry.year, entry.month, entry.dayOfMonth),
                            body = entry.body,
                            mood = entry.mood.name,
                            tags = entry.tags,
                            location = entry.locationName,
                            weather = entry.weatherSummary,
                            circumstances = entry.circumstances,
                            starred = entry.starred,
                        )
                        sendResponse(
                            output,
                            200,
                            "application/json; charset=utf-8",
                            json.encodeToString(dto).toByteArray(Charsets.UTF_8),
                        )
                    }
                }
                method == "POST" && path == "/api/entry" -> {
                    handleSaveWebEntry(input, output, contentLength)
                }
                method == "DELETE" && path == "/api/entry" -> {
                    val id = parseQueryParams(queryString)["id"]?.toLongOrNull()
                    if (id == null) {
                        sendResponse(output, 400, "application/json; charset=utf-8", """{"error":"Missing id"}""".toByteArray())
                    } else {
                        repository.deleteEntry(id)
                        onConfigSaved("Deleted entry from browser.")
                        sendResponse(output, 200, "application/json; charset=utf-8", """{"ok":true}""".toByteArray())
                    }
                }
                method == "POST" && path == "/config/github" -> {
                    handleGitHubConfig(input, output, contentType, contentLength)
                }
                method == "POST" && path == "/api/github/sync" -> {
                    handleGitHubSyncNow(output)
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
                method == "POST" && path == "/api/repair" -> {
                    JournalUsbSync.processUsbImportFolder(repository)
                    val report = repository.repairAndCleanImportedJournal()
                    val summary = report.toSummaryLine()
                    onConfigSaved(summary)
                    sendResponse(output, 200, "text/plain; charset=utf-8", summary.toByteArray(Charsets.UTF_8))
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

    private suspend fun handleSaveWebEntry(
        input: BufferedInputStream,
        output: OutputStream,
        contentLength: Long,
    ) {
        if (contentLength <= 0L || contentLength > 5L * 1024L * 1024L) {
            sendResponse(output, 400, "application/json; charset=utf-8", """{"error":"Invalid payload"}""".toByteArray())
            return
        }
        val rawBody = readExactBytes(input, contentLength.toInt()).toString(Charsets.UTF_8)
        val req = runCatching { json.decodeFromString<WebSaveEntryRequest>(rawBody) }.getOrNull()
        if (req == null) {
            sendResponse(output, 400, "application/json; charset=utf-8", """{"error":"Malformed JSON"}""".toByteArray())
            return
        }

        val existing = req.id?.takeIf { it > 0L }?.let { repository.getEntryById(it) }
        val now = System.currentTimeMillis()
        val parsedDateEpoch = req.date.trim().takeIf { it.isNotEmpty() }?.let {
            JournalImportParser.parseDateIsoToEpoch(it)
        }
        val createdEpoch = when {
            existing != null && parsedDateEpoch != null -> {
                val oldDate = String.format(Locale.US, "%04d-%02d-%02d", existing.year, existing.month, existing.dayOfMonth)
                if (oldDate == req.date.trim()) existing.createdAtEpochMs else parsedDateEpoch
            }
            existing != null -> existing.createdAtEpochMs
            parsedDateEpoch != null -> parsedDateEpoch
            else -> now
        }
        val cal = Calendar.getInstance().apply { timeInMillis = createdEpoch }
        val mood = JournalMood.entries.firstOrNull {
            it.name.equals(req.mood, ignoreCase = true) || it.label.equals(req.mood, ignoreCase = true)
        } ?: JournalMood.NONE
        val cleanTags = req.tags.map { it.trim() }.filter { it.isNotBlank() }.distinct()

        val toSave = if (existing != null) {
            existing.copy(
                createdAtEpochMs = createdEpoch,
                updatedAtEpochMs = now,
                year = cal.get(Calendar.YEAR),
                month = cal.get(Calendar.MONTH) + 1,
                dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
                title = req.title.trim(),
                body = req.body,
                mood = mood,
                tags = cleanTags,
                locationName = req.location.trim(),
                starred = req.starred,
            )
        } else {
            JournalEntry(
                externalId = JournalGitHubSync.stableExternalId(""),
                createdAtEpochMs = createdEpoch,
                updatedAtEpochMs = now,
                year = cal.get(Calendar.YEAR),
                month = cal.get(Calendar.MONTH) + 1,
                dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
                title = req.title.trim(),
                body = req.body,
                mood = mood,
                tags = cleanTags,
                locationName = req.location.trim(),
                starred = req.starred,
                sourceApp = "Light Journal",
            )
        }

        val savedId = repository.saveEntry(toSave)
        val saved = repository.getEntryById(savedId) ?: toSave.copy(id = savedId)
        onConfigSaved(if (existing == null) "Saved new entry from browser." else "Updated entry from browser.")
        val dto = WebEntryDetailDto(
            id = saved.id,
            title = saved.title,
            date = String.format(Locale.US, "%04d-%02d-%02d", saved.year, saved.month, saved.dayOfMonth),
            body = saved.body,
            mood = saved.mood.name,
            tags = saved.tags,
            location = saved.locationName,
            weather = saved.weatherSummary,
            circumstances = saved.circumstances,
            starred = saved.starred,
        )
        sendResponse(
            output,
            200,
            "application/json; charset=utf-8",
            json.encodeToString(dto).toByteArray(Charsets.UTF_8),
        )
    }

    private suspend fun handleGitHubConfig(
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
        val repoRaw = mpParts.firstOrNull { it.fieldName == "repo" }?.bytes?.toString(Charsets.UTF_8)?.trim().orEmpty()
        val branchRaw = mpParts.firstOrNull { it.fieldName == "branch" }?.bytes?.toString(Charsets.UTF_8)?.trim().orEmpty()
        val folderRaw = mpParts.firstOrNull { it.fieldName == "folder" }?.bytes?.toString(Charsets.UTF_8)?.trim().orEmpty()
        val tokenRaw = mpParts.firstOrNull { it.fieldName == "token" }?.bytes?.toString(Charsets.UTF_8)?.trim().orEmpty()
        val clearToken = mpParts.firstOrNull { it.fieldName == "clearToken" }?.bytes?.toString(Charsets.UTF_8)?.trim()
            ?.equals("true", ignoreCase = true) == true
        val autoSync = mpParts.firstOrNull { it.fieldName == "autoSync" }?.bytes?.toString(Charsets.UTF_8)?.trim()
            ?.equals("true", ignoreCase = true) ?: true

        val current = repository.getSettings()
        val normalizedRepo = JournalGitHubSync.normalizeRepoSlug(repoRaw)
        val cleanTokenRaw = JournalGitHubSync.sanitizeToken(tokenRaw)
        val newToken = when {
            clearToken -> ""
            cleanTokenRaw.isNotEmpty() -> cleanTokenRaw
            else -> JournalGitHubSync.sanitizeToken(current.githubToken)
        }
        val updated = current.copy(
            githubRepo = normalizedRepo,
            githubBranch = branchRaw.ifBlank { "main" },
            githubFolder = folderRaw.trim('/').ifBlank { "entries" },
            githubToken = newToken,
            githubAutoSync = autoSync,
        )
        repository.saveSettings(updated)

        val summary = if (JournalGitHubSync.isConfigured(updated)) {
            val syncRes = JournalGitHubSync.sync(repository, updated)
            val masked = "${JournalGitHubSync.maskToken(updated.githubToken)} (${updated.githubToken.length} chars)"
            syncRes.fold(
                onSuccess = { s ->
                    "Saved & Synced (${updated.githubRepo}, token $masked) — ${s.toShortLine()}!"
                },
                onFailure = { err ->
                    "Saved (${updated.githubRepo}, token $masked), but sync failed: ${err.message ?: "Check connection"}"
                },
            )
        } else if (clearToken || (normalizedRepo.isEmpty() && newToken.isEmpty())) {
            "Cleared GitHub Sync settings."
        } else {
            "Saved partial GitHub settings — add both owner/repo and Personal Access Token to enable sync."
        }
        onConfigSaved(summary)
        sendResponse(output, 200, "text/plain; charset=utf-8", summary.toByteArray(Charsets.UTF_8))
    }

    private suspend fun handleGitHubSyncNow(output: OutputStream) {
        val current = repository.getSettings()
        if (!JournalGitHubSync.isConfigured(current)) {
            sendResponse(output, 400, "text/plain; charset=utf-8", "Save a GitHub repo and token first.".toByteArray(Charsets.UTF_8))
            return
        }
        val res = JournalGitHubSync.sync(repository, current)
        val msg = res.fold(
            onSuccess = { s -> "GitHub Sync complete (${current.githubRepo}): ${s.toShortLine()}" },
            onFailure = { err -> "GitHub Sync failed: ${err.message ?: "Check connection"}" },
        )
        onConfigSaved(msg)
        sendResponse(output, if (res.isSuccess) 200 else 502, "text/plain; charset=utf-8", msg.toByteArray(Charsets.UTF_8))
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
        var totalRepaired = 0
        var totalPhotos = 0
        var totalAudio = 0
        var totalSkipped = 0
        val labels = mutableSetOf<String>()

        val zipParts = fileParts.filter { it.fileName!!.lowercase(Locale.US).endsWith(".zip") }
        val jsonParts = fileParts.filter { it.fileName!!.lowercase(Locale.US).endsWith(".json") }
        val textParts = fileParts.filter {
            val l = it.fileName!!.lowercase(Locale.US)
            l.endsWith(".md") || l.endsWith(".txt")
        }
        val photoParts = fileParts.filter { JournalImportParser.isPhotoFileName(it.fileName!!.lowercase(Locale.US)) }
        val audioParts = fileParts.filter { JournalImportParser.isAudioFileName(it.fileName!!.lowercase(Locale.US)) }

        for (zipPart in zipParts) {
            val batch = runCatching {
                JournalImportParser.parseZipExport(
                    zipBytes = zipPart.bytes,
                    photosDir = repository.photosDir,
                    useCelsius = settings.useCelsius,
                    audioDir = repository.audioDir,
                )
            }.getOrNull()
            if (batch != null) {
                val report = repository.importBatch(batch)
                totalEntries += report.entriesImported
                totalRepaired += report.entriesRepaired
                totalPhotos += report.photosImported
                totalAudio += report.audioImported
                totalSkipped += report.skippedDuplicates
                labels += report.sourceLabel
            }
        }

        if (jsonParts.isNotEmpty()) {
            val availablePhotoMap = mutableMapOf<String, String>()
            val availableAudioMap = mutableMapOf<String, String>()
            for (photo in photoParts) {
                val name = photo.fileName!!
                val lower = name.substringAfterLast('/').lowercase(Locale.US)
                val saved = JournalImportParser.writeOrReuseMediaBytes(
                    bytes = photo.bytes,
                    originalFileName = name,
                    targetDir = repository.photosDir,
                    fallbackPrefix = "imp",
                    defaultExt = lower.substringAfterLast('.', "jpg"),
                )
                availablePhotoMap[name.lowercase(Locale.US)] = saved
                availablePhotoMap[lower] = saved
                availablePhotoMap[lower.substringBeforeLast('.')] = saved
                totalPhotos++
            }
            for (audio in audioParts) {
                val name = audio.fileName!!
                val lower = name.substringAfterLast('/').lowercase(Locale.US)
                val saved = JournalImportParser.writeOrReuseMediaBytes(
                    bytes = audio.bytes,
                    originalFileName = name,
                    targetDir = repository.audioDir,
                    fallbackPrefix = "imp_audio",
                    defaultExt = lower.substringAfterLast('.', "m4a"),
                )
                availableAudioMap[name.lowercase(Locale.US)] = saved
                availableAudioMap[lower] = saved
                availableAudioMap[lower.substringBeforeLast('.')] = saved
                totalAudio++
            }
            var isLightJournalBackup = false
            for (jsonPart in jsonParts) {
                val batch = runCatching {
                    JournalImportParser.parseDayOneJson(
                        rawJson = jsonPart.bytes.toString(Charsets.UTF_8),
                        availablePhotoMap = availablePhotoMap,
                        useCelsius = settings.useCelsius,
                        availableAudioMap = availableAudioMap,
                        existingPhotosDir = repository.photosDir,
                        existingAudioDir = repository.audioDir,
                    )
                }.getOrNull()
                if (batch != null) {
                    if (batch.sourceLabel == "Light Journal Backup") isLightJournalBackup = true
                    val report = repository.importBatch(batch)
                    totalEntries += report.entriesImported
                    totalRepaired += report.entriesRepaired
                    totalSkipped += report.skippedDuplicates
                    labels += report.sourceLabel
                }
            }
            if (!isLightJournalBackup) {
                for (textPart in textParts) {
                    val fileName = textPart.fileName!!
                    val raw = textPart.bytes.toString(Charsets.UTF_8)
                    if (JournalImportParser.isBackupReadmeFile(fileName, raw)) continue
                    val entries = if (JournalImportParser.isCombinedJournalExportMarkdown(raw)) {
                        JournalImportParser.parseCombinedJournalMarkdown(
                            raw, availablePhotoMap, availableAudioMap, repository.photosDir, repository.audioDir,
                        )
                    } else {
                        listOf(
                            JournalImportParser.parseNoteFile(
                                fileName, raw, availablePhotoMap, availableAudioMap, repository.photosDir, repository.audioDir,
                            ),
                        )
                    }
                    val report = repository.importBatch(ParsedImportBatch(entries, 0, "Notes"))
                    totalEntries += report.entriesImported
                    totalRepaired += report.entriesRepaired
                    totalSkipped += report.skippedDuplicates
                    labels += report.sourceLabel
                }
            }
        } else {
            for (textPart in textParts) {
                val fileName = textPart.fileName!!
                val raw = textPart.bytes.toString(Charsets.UTF_8)
                if (JournalImportParser.isBackupReadmeFile(fileName, raw)) continue
                val entries = if (JournalImportParser.isCombinedJournalExportMarkdown(raw)) {
                    JournalImportParser.parseCombinedJournalMarkdown(
                        raw, existingPhotosDir = repository.photosDir, existingAudioDir = repository.audioDir,
                    )
                } else {
                    listOf(
                        JournalImportParser.parseNoteFile(
                            fileName, raw, existingPhotosDir = repository.photosDir, existingAudioDir = repository.audioDir,
                        ),
                    )
                }
                val report = repository.importBatch(ParsedImportBatch(entries, 0, "Notes"))
                totalEntries += report.entriesImported
                totalRepaired += report.entriesRepaired
                totalSkipped += report.skippedDuplicates
                labels += report.sourceLabel
            }
            for (audioPart in audioParts) {
                val fileName = audioPart.fileName!!
                if (repository.attachIncomingAudioFile(fileName, audioPart.bytes)) {
                    totalAudio++
                    totalRepaired++
                    labels += "Relinked Voice Memos"
                } else {
                    val ext = fileName.substringAfterLast('.', "m4a")
                    val saved = repository.saveAudioBytes(audioPart.bytes, ext)
                    val entry = JournalImportParser.parseStandaloneAudioEntry(fileName, saved)
                    val report = repository.importBatch(
                        ParsedImportBatch(listOf(entry), 0, "Voice Memos", extractedAudioCount = 1),
                    )
                    totalEntries += report.entriesImported
                    totalAudio += report.audioImported
                    totalSkipped += report.skippedDuplicates
                    labels += report.sourceLabel
                }
            }
            for (photoPart in photoParts) {
                val fileName = photoPart.fileName!!
                if (repository.attachIncomingPhotoFile(fileName, photoPart.bytes)) {
                    totalPhotos++
                    totalRepaired++
                    labels += "Relinked Photos"
                }
            }
        }

        val combined = ImportReport(
            entriesImported = totalEntries,
            photosImported = totalPhotos,
            skippedDuplicates = totalSkipped,
            sourceLabel = labels.joinToString(" + ").ifBlank { "Import" },
            audioImported = totalAudio,
            entriesRepaired = totalRepaired,
        )
        onImportComplete(combined)

        val msg = buildString {
            append("Imported $totalEntries entries")
            if (totalRepaired > 0) append(", repaired/relinked $totalRepaired")
            if (totalPhotos > 0) append(", $totalPhotos photos")
            if (totalAudio > 0) append(", $totalAudio voice memos")
            append(" ($totalSkipped duplicates skipped).")
        }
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

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val out = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = runCatching { URLDecoder.decode(pair.substring(0, eq), "UTF-8") }.getOrDefault(pair.substring(0, eq))
                val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault(pair.substring(eq + 1))
                out[k] = v
            }
        }
        return out
    }

    private fun htmlEscape(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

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
    * { box-sizing: border-box; }
    body { font-family: -apple-system, BlinkMacSystemFont, "Inter", sans-serif; background:#000; color:#fff; max-width:980px; margin:0 auto; padding:22px; line-height:1.5; }
    header { display:flex; flex-wrap:wrap; align-items:center; justify-content:space-between; gap:12px; border-bottom:1px solid #262626; padding-bottom:14px; margin-bottom:18px; }
    h1 { font-weight:300; letter-spacing:0.5px; margin:0; font-size:1.55rem; }
    h2 { font-weight:500; font-size:1.02rem; margin-top:0; }
    .sub { color:#9c9c9c; font-size:0.86rem; }
    .tabs { display:flex; gap:8px; }
    .tab { background:#0d0d0d; color:#bbb; border:1px solid #333; border-radius:999px; padding:7px 14px; font-size:0.86rem; cursor:pointer; }
    .tab.active { background:#fff; color:#000; border-color:#fff; font-weight:600; }
    .pane { display:none; }
    .pane.active { display:block; }
    .card { border:1px solid #2b2b2b; border-radius:10px; padding:18px; margin-bottom:16px; background:#0a0a0a; }
    input, textarea, select { width:100%; background:#121212; color:#fff; border:1px solid #3a3a3a; border-radius:6px; padding:9px 10px; margin:4px 0 10px; font-size:0.93rem; font-family:inherit; }
    textarea { resize:vertical; }
    button, a.btn { display:inline-block; background:#fff; color:#000; border:none; border-radius:6px; padding:9px 15px; font-weight:600; cursor:pointer; text-decoration:none; font-size:0.9rem; margin-right:6px; }
    a.btn.sec, button.sec { background:#111; color:#fff; border:1px solid #4a4a4a; }
    button.danger { background:#180909; color:#ff8080; border:1px solid #662a2a; }
    .status { margin-top:8px; color:#cfcfcf; font-size:0.88rem; }
    .editor-grid { display:grid; grid-template-columns:280px 1fr; gap:16px; min-height:560px; }
    @media (max-width:740px) { .editor-grid { grid-template-columns:1fr; } }
    .entry-list { border:1px solid #262626; border-radius:10px; background:#080808; display:flex; flex-direction:column; max-height:680px; }
    .list-head { padding:10px; border-bottom:1px solid #222; display:flex; gap:6px; }
    .list-head input { margin:0; padding:7px 9px; font-size:0.86rem; }
    .list-body { overflow-y:auto; flex:1; }
    .entry-item { padding:11px 12px; border-bottom:1px solid #1b1b1b; cursor:pointer; }
    .entry-item:hover { background:#141414; }
    .entry-item.active { background:#1f1f1f; border-left:3px solid #fff; }
    .entry-date { font-size:0.76rem; color:#8f8f8f; display:flex; justify-content:space-between; }
    .entry-title { font-size:0.92rem; font-weight:500; margin:2px 0; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }
    .entry-snip { font-size:0.8rem; color:#9a9a9a; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }
    .editor-box { border:1px solid #262626; border-radius:10px; background:#080808; padding:16px; display:flex; flex-direction:column; }
    .row { display:grid; grid-template-columns:1fr 1fr; gap:10px; }
    .row3 { display:grid; grid-template-columns:145px 155px 1fr; gap:10px; }
    @media (max-width:600px) { .row, .row3 { grid-template-columns:1fr; } }
    #edBody { flex:1; min-height:330px; line-height:1.65; font-size:0.98rem; }
    .ed-actions { display:flex; flex-wrap:wrap; align-items:center; justify-content:space-between; gap:8px; margin-top:6px; }
  </style>
</head>
<body>
  <header>
    <div>
      <h1>Light Journal</h1>
      <div class="sub">__BACKUP_SUMMARY__</div>
    </div>
    <div class="tabs">
      <button class="tab active" onclick="switchTab('write', this)">Write &amp; Edit</button>
      <button class="tab" onclick="switchTab('cloud', this)">Cloud Sync</button>
      <button class="tab" onclick="switchTab('backup', this)">Backup &amp; Import</button>
    </div>
  </header>

  <section id="tab-write" class="pane active">
    <div class="editor-grid">
      <div class="entry-list">
        <div class="list-head">
          <input id="searchBox" type="text" placeholder="Search entries…" oninput="renderList()" />
          <button onclick="newEntry()" style="margin:0;white-space:nowrap;">+ New</button>
        </div>
        <div id="entryList" class="list-body"></div>
      </div>
      <div class="editor-box">
        <input id="edTitle" type="text" placeholder="Entry title (optional)" />
        <div class="row3">
          <input id="edDate" type="date" />
          <select id="edMood">
            <option value="NONE">Mood: None</option>
            <option value="GRATEFUL">Grateful</option>
            <option value="PEACEFUL">Peaceful</option>
            <option value="JOYFUL">Joyful</option>
            <option value="REFLECTIVE">Reflective</option>
            <option value="DETERMINED">Determined</option>
            <option value="TIRED">Tired</option>
            <option value="ANXIOUS">Anxious</option>
          </select>
          <input id="edTags" type="text" placeholder="Tags (comma-separated, e.g. family, gratitude)" />
        </div>
        <div class="row">
          <input id="edLocation" type="text" placeholder="Location (optional)" />
          <label style="display:flex;align-items:center;gap:8px;padding:6px 4px;cursor:pointer;font-size:0.9rem;">
            <input id="edStarred" type="checkbox" style="width:auto;margin:0;" />
            <span>★ Starred entry</span>
          </label>
        </div>
        <textarea id="edBody" placeholder="Start writing… (Cmd/Ctrl + S saves directly to your Light Phone)"></textarea>
        <div class="ed-actions">
          <div>
            <button onclick="saveEntry()">Save to Phone</button>
            <button class="sec" onclick="loadEntries()">Refresh</button>
            <button id="delBtn" class="danger" onclick="deleteEntry()" style="display:none;">Delete</button>
          </div>
          <div id="edStatus" class="sub">Ready · Cmd/Ctrl+S to save</div>
        </div>
      </div>
    </div>
  </section>

  <section id="tab-cloud" class="pane">
    <div class="card">
      <h2>2-Way Private GitHub Sync (Write Anywhere — Even Over Cellular!)</h2>
      <p class="sub" style="margin-bottom:12px;">
        Status: <strong id="ghCurrent">__GH_STATUS__</strong><br/>
        Connect a <strong>private GitHub repository</strong> so your Light Phone III syncs entries automatically over <strong>cellular data or Wi-Fi</strong>. Then open the <strong>Light Web Editor</strong> in any laptop or tablet browser tab anytime — even when your Light Phone isn't plugged in and isn't on Wi-Fi!
      </p>
      <div class="row">
        <div>
          <label class="sub">Repository (owner/repo)</label>
          <input type="text" id="ghRepo" value="__GH_REPO__" placeholder="e.g. yourname/my-light-journal" autocomplete="off" spellcheck="false" />
        </div>
        <div>
          <label class="sub">Branch</label>
          <input type="text" id="ghBranch" value="__GH_BRANCH__" placeholder="main" autocomplete="off" spellcheck="false" />
        </div>
      </div>
      <div class="row">
        <div>
          <label class="sub">Folder inside repo</label>
          <input type="text" id="ghFolder" value="__GH_FOLDER__" placeholder="entries" autocomplete="off" spellcheck="false" />
        </div>
        <div>
          <label class="sub">GitHub Personal Access Token (Fine-grained: Contents Read &amp; Write)</label>
          <input type="password" id="ghToken" placeholder="github_pat_… (leave blank to keep existing)" autocomplete="new-password" spellcheck="false" />
        </div>
      </div>
      <label style="display:flex;align-items:center;gap:8px;margin:4px 0 14px;cursor:pointer;font-size:0.9rem;">
        <input type="checkbox" id="ghAutoSync" __GH_AUTOSYNC_CHECKED__ style="width:auto;margin:0;" />
        <span>Auto-sync quietly when opening Journal or saving entries on Light Phone</span>
      </label>
      <button onclick="saveGitHub(false)">Save &amp; Sync All Entries Now</button>
      <button class="sec" onclick="syncGitHubNow()">Sync Now</button>
      <button class="sec" onclick="saveGitHub(true)">Disconnect / Clear Token</button>
      <div id="ghStatus" class="status"></div>
    </div>
  </section>

  <section id="tab-backup" class="pane">
    <div class="card">
      <h2>1. Export Complete Backup (Recommended)</h2>
      <p class="sub" style="margin-bottom:10px;">Downloads one clean <code>.zip</code> containing formatted Markdown (<code>Journal.md</code> + per-entry <code>entries/*.md</code>), all <code>photos/</code>, all <code>audio/</code> voice memos, and a lossless <code>LightJournal-Backup.json</code> that can be re-imported right back into Journal.</p>
      <a class="btn" href="/export/zip">Download Complete Backup (.zip)</a>
      <a class="btn sec" href="/export/json">Text JSON Only</a>
      <a class="btn sec" href="/export/markdown">Markdown Only</a>
    </div>

    <div class="card">
      <h2>2. Import Backup, Day One (.zip / .json), or Notes (.md / .txt)</h2>
      <p class="sub" style="margin-bottom:10px;">Restores Light Journal Full Backup <code>.zip</code> archives (or unzipped backup files) with all entries, photos &amp; voice memos, and automatically heals missing audio/photo links.</p>
      <input type="file" id="journalFiles" multiple accept=".zip,.json,.md,.txt,.m4a,.mp3,.wav,.aac,.ogg,.jpg,.jpeg,.png" />
      <button onclick="uploadJournal()">Import Files</button>
      <button class="sec" onclick="repairJournal()">Clean Up &amp; Repair Imports</button>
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
        <option value="GEMINI">Google Gemini</option>
        <option value="OPENAI">OpenAI (Whisper + GPT-4o-mini)</option>
      </select>
      <input type="password" id="tKey" placeholder="Paste API key (leave blank + Save to clear)" />
      <button onclick="saveTranscription()">Save Key to Phone</button>
      <div id="tStatus" class="status"></div>
    </div>
  </section>

<script>
document.getElementById('tProvider').value = '__SELECTED_PROVIDER__';
let entriesCache = [];
let activeId = null;

function todayIso() {
  const d = new Date();
  const y = d.getFullYear();
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return y + '-' + m + '-' + day;
}

function switchTab(id, btn) {
  document.querySelectorAll('.pane').forEach(p => p.classList.remove('active'));
  document.querySelectorAll('.tab').forEach(t => t.classList.remove('active'));
  document.getElementById('tab-' + id).classList.add('active');
  if (btn) btn.classList.add('active');
}

function esc(s) {
  return String(s || '').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');
}

async function loadEntries() {
  try {
    const res = await fetch('/api/entries');
    entriesCache = await res.json();
    renderList();
  } catch (e) {
    document.getElementById('edStatus').textContent = 'Error loading entries: ' + e;
  }
}

function renderList() {
  const q = (document.getElementById('searchBox').value || '').toLowerCase().trim();
  const box = document.getElementById('entryList');
  const filtered = entriesCache.filter(e => {
    if (!q) return true;
    return (e.title + ' ' + e.date + ' ' + e.snippet + ' ' + (e.tags || []).join(' ')).toLowerCase().includes(q);
  });
  if (!filtered.length) {
    box.innerHTML = '<div style="padding:16px;color:#888;font-size:0.86rem;">No entries yet. Click + New to write.</div>';
    return;
  }
  box.innerHTML = filtered.map(e => {
    const cls = e.id === activeId ? 'entry-item active' : 'entry-item';
    const star = e.starred ? '★ ' : '';
    const title = e.title || '(Untitled)';
    const badges = (e.photoCount ? ' · ' + e.photoCount + 'p' : '') + (e.audioCount ? ' · ' + e.audioCount + 'a' : '');
    return '<div class="' + cls + '" onclick="openEntry(' + e.id + ')">' +
      '<div class="entry-date"><span>' + esc(e.date) + esc(badges) + '</span><span>' + (e.mood !== 'NONE' ? esc(e.mood.toLowerCase()) : '') + '</span></div>' +
      '<div class="entry-title">' + star + esc(title) + '</div>' +
      '<div class="entry-snip">' + esc(e.snippet) + '</div>' +
    '</div>';
  }).join('');
}

function newEntry() {
  activeId = null;
  document.getElementById('edTitle').value = '';
  document.getElementById('edDate').value = todayIso();
  document.getElementById('edMood').value = 'NONE';
  document.getElementById('edTags').value = '';
  document.getElementById('edLocation').value = '';
  document.getElementById('edStarred').checked = false;
  document.getElementById('edBody').value = '';
  document.getElementById('delBtn').style.display = 'none';
  document.getElementById('edStatus').textContent = 'New entry · Cmd/Ctrl+S to save';
  renderList();
  document.getElementById('edBody').focus();
}

async function openEntry(id) {
  document.getElementById('edStatus').textContent = 'Loading…';
  try {
    const res = await fetch('/api/entry?id=' + id);
    if (!res.ok) throw new Error('Not found');
    const e = await res.json();
    activeId = e.id;
    document.getElementById('edTitle').value = e.title || '';
    document.getElementById('edDate').value = e.date || todayIso();
    document.getElementById('edMood').value = e.mood || 'NONE';
    document.getElementById('edTags').value = (e.tags || []).join(', ');
    document.getElementById('edLocation').value = e.location || '';
    document.getElementById('edStarred').checked = !!e.starred;
    document.getElementById('edBody').value = e.body || '';
    document.getElementById('delBtn').style.display = 'inline-block';
    document.getElementById('edStatus').textContent = 'Loaded · Cmd/Ctrl+S to save';
    renderList();
  } catch (err) {
    document.getElementById('edStatus').textContent = 'Error: ' + err;
  }
}

async function saveEntry() {
  const st = document.getElementById('edStatus');
  st.textContent = 'Saving to phone…';
  const tags = (document.getElementById('edTags').value || '')
    .split(',').map(s => s.trim()).filter(Boolean);
  const payload = {
    id: activeId,
    title: document.getElementById('edTitle').value,
    date: document.getElementById('edDate').value || todayIso(),
    mood: document.getElementById('edMood').value,
    tags: tags,
    location: document.getElementById('edLocation').value,
    starred: document.getElementById('edStarred').checked,
    body: document.getElementById('edBody').value
  };
  try {
    const res = await fetch('/api/entry', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload)
    });
    if (!res.ok) throw new Error(await res.text());
    const saved = await res.json();
    activeId = saved.id;
    document.getElementById('delBtn').style.display = 'inline-block';
    st.textContent = 'Saved to Light Phone at ' + new Date().toLocaleTimeString();
    await loadEntries();
  } catch (err) {
    st.textContent = 'Save error: ' + err;
  }
}

async function deleteEntry() {
  if (!activeId) return;
  if (!confirm('Delete this journal entry from your Light Phone?')) return;
  try {
    await fetch('/api/entry?id=' + activeId, { method: 'DELETE' });
    newEntry();
    await loadEntries();
    document.getElementById('edStatus').textContent = 'Entry deleted.';
  } catch (err) {
    document.getElementById('edStatus').textContent = 'Delete error: ' + err;
  }
}

document.addEventListener('keydown', e => {
  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 's') {
    if (document.getElementById('tab-write').classList.contains('active')) {
      e.preventDefault();
      saveEntry();
    }
  }
});

async function saveGitHub(clearToken) {
  const st = document.getElementById('ghStatus');
  st.textContent = clearToken ? 'Clearing GitHub config…' : 'Saving config & syncing all entries with GitHub…';
  const fd = new FormData();
  fd.append('repo', clearToken ? '' : document.getElementById('ghRepo').value);
  fd.append('branch', document.getElementById('ghBranch').value || 'main');
  fd.append('folder', document.getElementById('ghFolder').value || 'entries');
  fd.append('token', clearToken ? '' : document.getElementById('ghToken').value);
  fd.append('clearToken', clearToken ? 'true' : 'false');
  fd.append('autoSync', document.getElementById('ghAutoSync').checked ? 'true' : 'false');
  try {
    const res = await fetch('/config/github', { method: 'POST', body: fd });
    const txt = await res.text();
    st.textContent = txt;
    document.getElementById('ghCurrent').textContent = txt;
    document.getElementById('ghToken').value = '';
    if (clearToken) document.getElementById('ghRepo').value = '';
    else await loadEntries();
  } catch (e) { st.textContent = 'Error: ' + e; }
}

async function syncGitHubNow() {
  const st = document.getElementById('ghStatus');
  st.textContent = 'Syncing all journal entries with GitHub…';
  try {
    const res = await fetch('/api/github/sync', { method: 'POST' });
    const txt = await res.text();
    st.textContent = txt;
    document.getElementById('ghCurrent').textContent = txt;
    await loadEntries();
  } catch (e) { st.textContent = 'Sync error: ' + e; }
}

function toggleManualPhotoFields() {
  const auto = document.getElementById('pAutoTranscribe').checked;
  document.getElementById('pManualFields').style.display = auto ? 'none' : 'block';
}
toggleManualPhotoFields();
newEntry();
loadEntries();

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
    loadEntries();
  } catch (e) { st.textContent = 'Error: ' + e; }
}
async function repairJournal() {
  const st = document.getElementById('journalStatus');
  st.textContent = 'Cleaning up duplicates & relinking voice memos…';
  try {
    const res = await fetch('/api/repair', { method: 'POST' });
    st.textContent = await res.text();
    loadEntries();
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
    loadEntries();
  } catch (e) { st.textContent = 'Error: ' + e; }
}
async function uploadPhotos() {
  const files = Array.from(document.getElementById('photoFiles').files);
  const st = document.getElementById('photoStatus');
  if (!files.length) { st.textContent = 'Select at least one image.'; return; }
  const autoTranscribe = document.getElementById('pAutoTranscribe').checked;
  try {
    if (autoTranscribe) {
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
      loadEntries();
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
