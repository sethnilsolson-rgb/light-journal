package com.setholson.journal.data

import com.setholson.journal.model.ImportReport
import com.thelightphone.sdk.EntryPoint
import com.thelightphone.sdk.LightAlert
import com.thelightphone.sdk.LightEntryPoint
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.toolmanager.ClientLeafNode
import com.thelightphone.toolmanager.ClientToolManifest
import com.thelightphone.toolmanager.FileBrowserSpec
import com.thelightphone.toolmanager.JobSpec
import com.thelightphone.toolmanager.LightFileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale

const val JOURNAL_EXPORT_JOB_KEY = "export-backup"
const val JOURNAL_REPAIR_JOB_KEY = "repair-journal"

data class JournalDashboardStatus(
    val entryCount: Int = 0,
    val photoCount: Int = 0,
    val audioCount: Int = 0,
    val totalMediaBytes: Long = 0L,
    val lastSyncedEpochMs: Long? = null,
    val hasPendingImport: Boolean = false,
)

data class UsbImportSummary(
    val entriesImported: Int = 0,
    val entriesRepaired: Int = 0,
    val photosImported: Int = 0,
    val audioImported: Int = 0,
    val photosQueuedForOcr: Int = 0,
    val filesProcessed: Int = 0,
) {
    val anythingImported: Boolean
        get() = entriesImported > 0 || entriesRepaired > 0 || photosQueuedForOcr > 0 || filesProcessed > 0

    operator fun plus(other: UsbImportSummary): UsbImportSummary = UsbImportSummary(
        entriesImported = entriesImported + other.entriesImported,
        entriesRepaired = entriesRepaired + other.entriesRepaired,
        photosImported = photosImported + other.photosImported,
        audioImported = audioImported + other.audioImported,
        photosQueuedForOcr = photosQueuedForOcr + other.photosQueuedForOcr,
        filesProcessed = filesProcessed + other.filesProcessed,
    )
}

/**
 * Coordinates Light Phone Dashboard (`tool-manager-provider`) import, backup mirroring,
 * and LightOS Cloud Backup exposure under `files/shared/`.
 *
 * Shared directory layout:
 * - `files/shared/import/`  — Drop Light Journal `.zip` backups, unzipped backup folders,
 *                             Day One `.zip`/`.json`, `.md`/`.txt` notes, voice memos, or notebook photos.
 * - `files/shared/entries/` — Auto-mirrored lossless `LightJournal-Backup.json`, human-readable
 *                             `Journal.md`, `photos/`, and `audio/` (`canBeBackedUp = true`).
 */
object JournalUsbSync {
    const val BACKUP_JSON_NAME = "LightJournal-Backup.json"
    const val BACKUP_MD_NAME = "Journal.md"
    internal const val MIRROR_META_NAME = "journal_backup_mirror.meta"

    private val importMutex = Mutex()
    private val mirrorMutex = Mutex()

    fun sharedRoot(filesDir: File): File =
        File(filesDir, LightFileProvider.SHARED_DIR).apply { if (!exists()) mkdirs() }

    fun importDir(filesDir: File): File =
        File(sharedRoot(filesDir), "import").apply { if (!exists()) mkdirs() }

    fun entriesBackupDir(filesDir: File): File =
        File(sharedRoot(filesDir), "entries").apply { if (!exists()) mkdirs() }

    fun mirrorMetaFile(filesDir: File): File = File(filesDir, MIRROR_META_NAME)

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun hasExternalMirrorUpdate(filesDir: File): Boolean {
        val mirrorJson = File(entriesBackupDir(filesDir), BACKUP_JSON_NAME)
        if (!mirrorJson.isFile || mirrorJson.length() == 0L) return false
        val expectedHash = runCatching {
            mirrorMetaFile(filesDir).takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()
        }.getOrNull()
        val actualHash = runCatching { sha256Hex(mirrorJson.readBytes()) }.getOrNull() ?: return false
        return expectedHash == null || expectedHash != actualHash
    }

    fun cleanOldExportZips(filesDir: File, exportSubdir: String) {
        val dir = File(sharedRoot(filesDir), exportSubdir)
        if (!dir.isDirectory) return
        dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }
            ?.forEach { runCatching { it.delete() } }
    }

    /**
     * Restores `files/shared/entries/LightJournal-Backup.json` (plus any restored `photos/` and
     * `audio/`) when it differs from our internal SHA-256 baseline — for example after a LightOS
     * Cloud Backup restore on a fresh device or a direct replacement via Light Phone Dashboard.
     */
    suspend fun restoreFromEntriesMirrorIfNeeded(repository: JournalRepository): UsbImportSummary =
        withContext(Dispatchers.IO) {
            importMutex.withLock {
                val filesDir = repository.rootFilesDir
                if (!hasExternalMirrorUpdate(filesDir)) return@withLock UsbImportSummary()
                val backupDir = entriesBackupDir(filesDir)
                val mirrorJson = File(backupDir, BACKUP_JSON_NAME)
                val raw = runCatching { mirrorJson.readText(Charsets.UTF_8) }.getOrNull()
                    ?: return@withLock UsbImportSummary()

                val availablePhotoMap = mutableMapOf<String, String>()
                val availableAudioMap = mutableMapOf<String, String>()
                var photosRestored = 0
                var audioRestored = 0

                File(backupDir, "photos").takeIf { it.isDirectory }
                    ?.listFiles()
                    ?.filter { it.isFile && !it.name.startsWith(".") }
                    ?.forEach { photo ->
                        runCatching {
                            val lower = photo.name.lowercase(Locale.US)
                            val savedName = JournalImportParser.writeOrReuseMediaBytes(
                                bytes = photo.readBytes(),
                                originalFileName = photo.name,
                                targetDir = repository.photosDir,
                                fallbackPrefix = "cloud_photo",
                                defaultExt = lower.substringAfterLast('.', "jpg"),
                            )
                            availablePhotoMap[lower] = savedName
                            availablePhotoMap["photos/$lower"] = savedName
                            availablePhotoMap[lower.substringBeforeLast('.')] = savedName
                            photosRestored++
                        }
                    }

                File(backupDir, "audio").takeIf { it.isDirectory }
                    ?.listFiles()
                    ?.filter { it.isFile && !it.name.startsWith(".") }
                    ?.forEach { audio ->
                        runCatching {
                            val lower = audio.name.lowercase(Locale.US)
                            val savedName = JournalImportParser.writeOrReuseMediaBytes(
                                bytes = audio.readBytes(),
                                originalFileName = audio.name,
                                targetDir = repository.audioDir,
                                fallbackPrefix = "cloud_audio",
                                defaultExt = lower.substringAfterLast('.', "m4a"),
                            )
                            availableAudioMap[lower] = savedName
                            availableAudioMap["audio/$lower"] = savedName
                            availableAudioMap[lower.substringBeforeLast('.')] = savedName
                            audioRestored++
                        }
                    }

                val useCelsius = runCatching { repository.getSettings().useCelsius }.getOrDefault(false)
                val report = runCatching {
                    val batch = JournalImportParser.parseDayOneJson(
                        rawJson = raw,
                        availablePhotoMap = availablePhotoMap,
                        useCelsius = useCelsius,
                        availableAudioMap = availableAudioMap,
                        existingPhotosDir = repository.photosDir,
                        existingAudioDir = repository.audioDir,
                    )
                    repository.importBatch(batch)
                }.getOrNull() ?: return@withLock UsbImportSummary()

                UsbImportSummary(
                    entriesImported = report.entriesImported,
                    entriesRepaired = report.entriesRepaired,
                    photosImported = photosRestored,
                    audioImported = audioRestored,
                    filesProcessed = if (report.entriesImported > 0 || report.entriesRepaired > 0) 1 else 0,
                )
            }
        }

    /**
     * Mirrors all journal entries (`LightJournal-Backup.json` + `Journal.md`) plus referenced
     * photos and voice memos into `files/shared/entries/` so they are browsable via Light Phone
     * Dashboard and automatically included in LightOS Cloud Backups.
     */
    suspend fun syncSharedBackupMirror(repository: JournalRepository) = withContext(Dispatchers.IO) {
        if (hasExternalMirrorUpdate(repository.rootFilesDir)) {
            restoreFromEntriesMirrorIfNeeded(repository)
        }
        writeMirrorFilesInternal(repository)
    }

    private suspend fun writeMirrorFilesInternal(repository: JournalRepository) {
        mirrorMutex.withLock {
            runCatching {
                val backupDir = entriesBackupDir(repository.rootFilesDir)
                val entries = repository.getAllEntries()
                val jsonBytes = JournalImportParser.exportBackupJson(entries).toByteArray(Charsets.UTF_8)

                writeAtomically(File(backupDir, BACKUP_JSON_NAME), jsonBytes)
                writeAtomically(
                    File(backupDir, BACKUP_MD_NAME),
                    JournalImportParser.exportMarkdown(entries).toByteArray(Charsets.UTF_8),
                )

                syncMediaDirectory(repository.photosDir, File(backupDir, "photos"))
                syncMediaDirectory(repository.audioDir, File(backupDir, "audio"))
                writeAtomically(
                    mirrorMetaFile(repository.rootFilesDir),
                    sha256Hex(jsonBytes).toByteArray(Charsets.UTF_8),
                )
            }
        }
    }

    suspend fun syncWithDashboard(repository: JournalRepository): UsbImportSummary =
        withContext(Dispatchers.IO) {
            val mirrorRestored = restoreFromEntriesMirrorIfNeeded(repository)
            val importRestored = processUsbImportFolder(repository)
            writeMirrorFilesInternal(repository)
            mirrorRestored + importRestored
        }

    suspend fun getDashboardStatus(repository: JournalRepository): JournalDashboardStatus =
        withContext(Dispatchers.IO) {
            val summary = repository.getBackupSummary()
            val filesDir = repository.rootFilesDir
            val mirrorFile = File(entriesBackupDir(filesDir), BACKUP_JSON_NAME)
            val lastSynced = mirrorFile.takeIf { it.isFile && it.length() > 0L }?.lastModified()
            val hasDropFiles = importDir(filesDir).walkTopDown()
                .any { it.isFile && !it.name.startsWith(".") && !it.path.contains("__MACOSX") }
            JournalDashboardStatus(
                entryCount = summary.entryCount,
                photoCount = summary.photoCount,
                audioCount = summary.audioCount,
                totalMediaBytes = summary.totalMediaBytes,
                lastSyncedEpochMs = lastSynced,
                hasPendingImport = hasDropFiles || hasExternalMirrorUpdate(filesDir),
            )
        }

    /**
     * Processes any files dropped into `files/shared/import/` over USB Dashboard.
     * Supports BOTH single `.zip` backups AND unzipped backup folders (arriving all at once
     * or one file at a time in any order) without creating duplicates, giant combined entries,
     * README entries, or unlinked voice memos.
     */
    suspend fun processUsbImportFolder(repository: JournalRepository): UsbImportSummary =
        withContext(Dispatchers.IO) {
            importMutex.withLock {
                val dropDir = importDir(repository.rootFilesDir)
                val allFiles = dropDir.walkTopDown()
                    .filter { file ->
                        file.isFile &&
                            !file.name.startsWith(".") &&
                            !file.relativeTo(dropDir).path.replace('\\', '/').contains("__MACOSX")
                    }
                    .sortedBy { it.lastModified() }
                    .toList()
                if (allFiles.isEmpty()) return@withLock UsbImportSummary()

                val useCelsius = runCatching { repository.getSettings().useCelsius }.getOrDefault(false)
                var totalEntries = 0
                var totalRepaired = 0
                var totalPhotos = 0
                var totalAudio = 0
                var processedFiles = 0
                val queuedPhotoPairs = mutableListOf<Pair<String, String>>()

                val zipFiles = mutableListOf<File>()
                val jsonFiles = mutableListOf<File>()
                val textFiles = mutableListOf<File>()
                val photoFiles = mutableListOf<File>()
                val audioFiles = mutableListOf<File>()

                for (file in allFiles) {
                    val lower = file.name.lowercase(Locale.US)
                    val ext = lower.substringAfterLast('.', "")
                    when {
                        ext == "zip" -> zipFiles += file
                        ext == "json" -> jsonFiles += file
                        ext == "md" || ext == "txt" -> textFiles += file
                        JournalImportParser.isPhotoFileName(lower) -> photoFiles += file
                        JournalImportParser.isAudioFileName(lower) -> audioFiles += file
                    }
                }

                // Phase 1: Process `.zip` archives first
                for (zip in zipFiles) {
                    var consumed = false
                    runCatching {
                        val batch = JournalImportParser.parseZipExport(
                            zipBytes = zip.readBytes(),
                            photosDir = repository.photosDir,
                            useCelsius = useCelsius,
                            audioDir = repository.audioDir,
                        )
                        val report: ImportReport = repository.importBatch(batch)
                        totalEntries += report.entriesImported
                        totalRepaired += report.entriesRepaired
                        totalPhotos += report.photosImported
                        totalAudio += report.audioImported
                        consumed = true
                    }
                    if (consumed) {
                        processedFiles++
                        runCatching { zip.delete() }
                    }
                }

                // Phase 2: Folder-aware import when a structured JSON backup is present alongside loose media/notes
                if (jsonFiles.isNotEmpty()) {
                    val availablePhotoMap = mutableMapOf<String, String>()
                    val availableAudioMap = mutableMapOf<String, String>()
                    val savedAudioNames = mutableListOf<Pair<File, String>>()

                    for (photo in photoFiles) {
                        runCatching {
                            val relPath = photo.relativeTo(dropDir).path.replace('\\', '/').lowercase(Locale.US)
                            val lower = photo.name.lowercase(Locale.US)
                            val baseKey = lower.substringBeforeLast('.')
                            val savedName = JournalImportParser.writeOrReuseMediaBytes(
                                bytes = photo.readBytes(),
                                originalFileName = photo.name,
                                targetDir = repository.photosDir,
                                fallbackPrefix = "imp",
                                defaultExt = lower.substringAfterLast('.', "jpg"),
                            )
                            availablePhotoMap[relPath] = savedName
                            availablePhotoMap[lower] = savedName
                            availablePhotoMap[baseKey] = savedName
                            totalPhotos++
                            processedFiles++
                            runCatching { photo.delete() }
                        }
                    }

                    for (audio in audioFiles) {
                        runCatching {
                            val relPath = audio.relativeTo(dropDir).path.replace('\\', '/').lowercase(Locale.US)
                            val lower = audio.name.lowercase(Locale.US)
                            val baseKey = lower.substringBeforeLast('.')
                            val savedName = JournalImportParser.writeOrReuseMediaBytes(
                                bytes = audio.readBytes(),
                                originalFileName = audio.name,
                                targetDir = repository.audioDir,
                                fallbackPrefix = "imp_audio",
                                defaultExt = lower.substringAfterLast('.', "m4a"),
                            )
                            availableAudioMap[relPath] = savedName
                            availableAudioMap[lower] = savedName
                            availableAudioMap[baseKey] = savedName
                            savedAudioNames += audio to savedName
                            totalAudio++
                            processedFiles++
                            runCatching { audio.delete() }
                        }
                    }

                    var isLightJournalBackupFolder = false
                    val referencedAudios = mutableSetOf<String>()
                    for (jsonFile in jsonFiles) {
                        var consumed = false
                        runCatching {
                            val raw = jsonFile.readText(Charsets.UTF_8)
                            val batch = JournalImportParser.parseDayOneJson(
                                rawJson = raw,
                                availablePhotoMap = availablePhotoMap,
                                useCelsius = useCelsius,
                                availableAudioMap = availableAudioMap,
                                existingPhotosDir = repository.photosDir,
                                existingAudioDir = repository.audioDir,
                            )
                            if (batch.sourceLabel == "Light Journal Backup") {
                                isLightJournalBackupFolder = true
                            }
                            batch.entries.forEach { e -> referencedAudios += e.audioFiles }
                            val report = repository.importBatch(batch)
                            totalEntries += report.entriesImported
                            totalRepaired += report.entriesRepaired
                            consumed = true
                        }
                        if (consumed) {
                            processedFiles++
                            runCatching { jsonFile.delete() }
                        }
                    }

                    // For text/markdown files in the same folder: skip README.txt, and when LightJournal-Backup.json
                    // was present skip Journal.md and entries/*.md mirror copies so they never create duplicates.
                    for (txt in textFiles) {
                        var consumed = false
                        runCatching {
                            val relPath = txt.relativeTo(dropDir).path.replace('\\', '/').lowercase(Locale.US)
                            val raw = txt.readText(Charsets.UTF_8)
                            val isBackupMirrorMd = isLightJournalBackupFolder && (
                                txt.name.equals("Journal.md", ignoreCase = true) ||
                                    JournalImportParser.isCombinedJournalExportMarkdown(raw) ||
                                    relPath.startsWith("entries/") ||
                                    relPath.contains("/entries/")
                                )
                            when {
                                JournalImportParser.isBackupReadmeFile(txt.name, raw) -> consumed = true
                                isBackupMirrorMd -> consumed = true
                                JournalImportParser.isCombinedJournalExportMarkdown(raw) -> {
                                    val split = JournalImportParser.parseCombinedJournalMarkdown(
                                        rawMarkdown = raw,
                                        availablePhotoMap = availablePhotoMap,
                                        availableAudioMap = availableAudioMap,
                                        existingPhotosDir = repository.photosDir,
                                        existingAudioDir = repository.audioDir,
                                    )
                                    val report = repository.importBatch(
                                        ParsedImportBatch(split, 0, "Light Journal Markdown"),
                                    )
                                    totalEntries += report.entriesImported
                                    totalRepaired += report.entriesRepaired
                                    consumed = true
                                }
                                else -> {
                                    val entry = JournalImportParser.parseNoteFile(
                                        fileName = txt.name,
                                        rawText = raw,
                                        availablePhotoMap = availablePhotoMap,
                                        availableAudioMap = availableAudioMap,
                                        existingPhotosDir = repository.photosDir,
                                        existingAudioDir = repository.audioDir,
                                    )
                                    val report = repository.importBatch(
                                        ParsedImportBatch(listOf(entry), 0, "USB Dashboard Note"),
                                    )
                                    totalEntries += report.entriesImported
                                    totalRepaired += report.entriesRepaired
                                    consumed = true
                                }
                            }
                        }
                        if (consumed) {
                            processedFiles++
                            runCatching { txt.delete() }
                        }
                    }

                    // Never create standalone Voice Memo entries for audio files in a backup folder
                    // that were already linked to JSON entries or came from a backup `audio/` folder.
                    if (!isLightJournalBackupFolder) {
                        for ((origFile, savedName) in savedAudioNames) {
                            val relPath = origFile.relativeTo(dropDir).path.replace('\\', '/').lowercase(Locale.US)
                            val isBackupAudio = relPath.startsWith("audio/") || relPath.contains("/audio/") ||
                                JournalImportParser.isBackupMediaFileName(origFile.name)
                            if (savedName !in referencedAudios && !isBackupAudio) {
                                runCatching {
                                    val entry = JournalImportParser.parseStandaloneAudioEntry(origFile.name, savedName)
                                    val report = repository.importBatch(
                                        ParsedImportBatch(listOf(entry), 0, "USB Voice Memo", extractedAudioCount = 1),
                                    )
                                    totalEntries += report.entriesImported
                                }
                            }
                        }
                    }
                } else {
                    // Phase 3: Loose files without a JSON in this batch (either standalone user files OR
                    // files arriving one-by-one from Light Dash during an unzipped folder upload!)
                    for (txt in textFiles) {
                        var consumed = false
                        runCatching {
                            val raw = txt.readText(Charsets.UTF_8)
                            when {
                                JournalImportParser.isBackupReadmeFile(txt.name, raw) -> consumed = true
                                JournalImportParser.isCombinedJournalExportMarkdown(raw) -> {
                                    val split = JournalImportParser.parseCombinedJournalMarkdown(
                                        rawMarkdown = raw,
                                        existingPhotosDir = repository.photosDir,
                                        existingAudioDir = repository.audioDir,
                                    )
                                    val report = repository.importBatch(
                                        ParsedImportBatch(split, 0, "Light Journal Markdown"),
                                    )
                                    totalEntries += report.entriesImported
                                    totalRepaired += report.entriesRepaired
                                    consumed = true
                                }
                                else -> {
                                    val entry = JournalImportParser.parseNoteFile(
                                        fileName = txt.name,
                                        rawText = raw,
                                        existingPhotosDir = repository.photosDir,
                                        existingAudioDir = repository.audioDir,
                                    )
                                    val report = repository.importBatch(
                                        ParsedImportBatch(listOf(entry), 0, "USB Dashboard Note"),
                                    )
                                    totalEntries += report.entriesImported
                                    totalRepaired += report.entriesRepaired
                                    consumed = true
                                }
                            }
                        }
                        if (consumed) {
                            processedFiles++
                            runCatching { txt.delete() }
                        }
                    }

                    for (audio in audioFiles) {
                        var consumed = false
                        runCatching {
                            val bytes = audio.readBytes()
                            val relPath = audio.relativeTo(dropDir).path.replace('\\', '/').lowercase(Locale.US)
                            val attachedToExisting = repository.attachIncomingAudioFile(audio.name, bytes)
                            if (attachedToExisting) {
                                totalAudio++
                                totalRepaired++
                                consumed = true
                            } else if (relPath.startsWith("audio/") || relPath.contains("/audio/") ||
                                JournalImportParser.isBackupMediaFileName(audio.name)
                            ) {
                                // Backup audio file arrived before LightJournal-Backup.json:
                                // stage directly into audioDir with its clean filename so JSON links it immediately!
                                JournalImportParser.writeOrReuseMediaBytes(
                                    bytes = bytes,
                                    originalFileName = audio.name,
                                    targetDir = repository.audioDir,
                                    fallbackPrefix = "memo",
                                    defaultExt = audio.name.substringAfterLast('.', "m4a"),
                                )
                                totalAudio++
                                consumed = true
                            } else {
                                val ext = audio.name.substringAfterLast('.', "m4a")
                                val savedName = repository.saveAudioBytes(bytes, ext)
                                val entry = JournalImportParser.parseStandaloneAudioEntry(audio.name, savedName)
                                val report = repository.importBatch(
                                    ParsedImportBatch(
                                        entries = listOf(entry),
                                        extractedPhotoCount = 0,
                                        sourceLabel = "USB Voice Memo",
                                        extractedAudioCount = 1,
                                    ),
                                )
                                totalEntries += report.entriesImported
                                totalAudio++
                                consumed = true
                            }
                        }
                        if (consumed) {
                            processedFiles++
                            runCatching { audio.delete() }
                        }
                    }

                    for (photo in photoFiles) {
                        var consumed = false
                        runCatching {
                            val bytes = photo.readBytes()
                            val relPath = photo.relativeTo(dropDir).path.replace('\\', '/').lowercase(Locale.US)
                            val attachedToExisting = repository.attachIncomingPhotoFile(photo.name, bytes)
                            if (attachedToExisting) {
                                totalPhotos++
                                totalRepaired++
                                consumed = true
                            } else if (relPath.startsWith("photos/") || relPath.contains("/photos/") ||
                                JournalImportParser.isBackupMediaFileName(photo.name)
                            ) {
                                // Backup photo arrived before LightJournal-Backup.json: stage cleanly (do NOT OCR!)
                                JournalImportParser.writeOrReuseMediaBytes(
                                    bytes = bytes,
                                    originalFileName = photo.name,
                                    targetDir = repository.photosDir,
                                    fallbackPrefix = "photo",
                                    defaultExt = photo.name.substringAfterLast('.', "jpg"),
                                )
                                totalPhotos++
                                consumed = true
                            } else {
                                val ext = photo.name.substringAfterLast('.', "jpg")
                                val savedName = repository.savePhotoBytes(bytes, ext)
                                queuedPhotoPairs += savedName to photo.name
                                consumed = true
                            }
                        }
                        if (consumed) {
                            processedFiles++
                            runCatching { photo.delete() }
                        }
                    }
                }

                if (queuedPhotoPairs.isNotEmpty()) {
                    PhotoTranscriptionQueue.enqueuePhotos(repository, queuedPhotoPairs)
                }

                // Clean up any empty subdirectories (and macOS junk like __MACOSX/.DS_Store) left behind in import/
                dropDir.listFiles()?.filter { it.isDirectory }?.forEach { sub ->
                    val hasRealFile = sub.walkTopDown().any { f ->
                        f.isFile && !f.name.startsWith(".") && !f.path.contains("__MACOSX")
                    }
                    if (!hasRealFile) {
                        runCatching { sub.deleteRecursively() }
                    }
                }

                if (totalEntries > 0 || totalRepaired > 0 || totalPhotos > 0 || totalAudio > 0) {
                    syncSharedBackupMirror(repository)
                }

                UsbImportSummary(
                    entriesImported = totalEntries,
                    entriesRepaired = totalRepaired,
                    photosImported = totalPhotos,
                    audioImported = totalAudio,
                    photosQueuedForOcr = queuedPhotoPairs.size,
                    filesProcessed = processedFiles,
                )
            }
        }

    private fun syncMediaDirectory(sourceDir: File, destDir: File) {
        if (!destDir.exists()) destDir.mkdirs()
        val sourceFiles = sourceDir.listFiles()?.filter { it.isFile }.orEmpty()
        val sourceNames = sourceFiles.map { it.name }.toSet()

        destDir.listFiles()?.filter { it.isFile && !it.name.startsWith(".") }?.forEach { existing ->
            if (existing.name !in sourceNames) {
                runCatching { existing.delete() }
            }
        }

        for (src in sourceFiles) {
            val dst = File(destDir, src.name)
            if (!dst.exists() || dst.length() != src.length()) {
                val tmp = File(destDir, ".${src.name}.tmp")
                runCatching {
                    src.copyTo(tmp, overwrite = true)
                    if (!tmp.renameTo(dst)) {
                        tmp.copyTo(dst, overwrite = true)
                        tmp.delete()
                    }
                }.onFailure { tmp.delete() }
            }
        }
    }

    private fun writeAtomically(dest: File, bytes: ByteArray) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, ".${dest.name}.tmp")
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}

@LightJob(JOURNAL_EXPORT_JOB_KEY)
val journalExportBackupJob: LightJobHandler = { ctx, _ ->
    val repo = JournalRepository.open(ctx)
    JournalUsbSync.syncWithDashboard(repo)
    val entries = repo.getAllEntries()
    val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(System.currentTimeMillis())
    val fileName = "LightJournal-FullBackup-$dateStamp.zip"
    val tempZip = File(ctx.filesDir, ".tmp_journal_export_${System.currentTimeMillis()}.zip")
    try {
        JournalImportParser.exportFullBackupZip(
            entries = entries,
            photosDir = repo.photosDir,
            audioDir = repo.audioDir,
            outputFile = tempZip,
        )
        JournalUsbSync.cleanOldExportZips(ctx.filesDir, JOURNAL_EXPORT_JOB_KEY)
        ctx.fileShare.writeStream("$JOURNAL_EXPORT_JOB_KEY/$fileName") { out ->
            FileInputStream(tempZip).use { it.copyTo(out) }
        }
        LightJobResult.Success(
            outputFilePath = fileName,
            message = "Exported ${entries.size} entries with photos and voice memos.",
        )
    } finally {
        tempZip.delete()
    }
}

@LightJob(JOURNAL_REPAIR_JOB_KEY)
val journalRepairJob: LightJobHandler = { ctx, _ ->
    val repo = JournalRepository.open(ctx)
    JournalUsbSync.syncWithDashboard(repo)
    val report = repo.repairAndCleanImportedJournal()
    JournalUsbSync.syncSharedBackupMirror(repo)
    LightJobResult.Success(
        outputFilePath = null,
        message = report.toSummaryLine(),
    )
}

@EntryPoint
object JournalEntryPoint : LightEntryPoint {
    private val _usbUpdateCount = MutableStateFlow(0L)
    val usbUpdateCount: StateFlow<Long> = _usbUpdateCount.asStateFlow()

    private val alertLock = Any()
    private val activeAlerts = mutableListOf<LightAlert>()
    private val _incomingAlert = MutableStateFlow<LightAlert?>(null)
    val incomingAlert: StateFlow<LightAlert?> = _incomingAlert.asStateFlow()

    fun consumeIncomingAlert(): LightAlert? = synchronized(alertLock) {
        val current = _incomingAlert.value
        _incomingAlert.value = null
        current
    }

    fun dismissActiveAlerts() {
        val toDismiss = synchronized(alertLock) {
            _incomingAlert.value = null
            activeAlerts.toList().also { activeAlerts.clear() }
        }
        toDismiss.forEach { alert -> runCatching { alert.dismiss() } }
    }

    override suspend fun onAlert(alert: LightAlert): Boolean {
        synchronized(alertLock) {
            activeAlerts.removeAll { it.id == alert.id }
            activeAlerts.add(alert)
            _incomingAlert.value = alert
        }
        return true
    }

    override fun getToolManagerManifest(): ClientToolManifest = ClientToolManifest(
        title = "Journal",
        roots = listOf(
            ClientLeafNode(
                FileBrowserSpec(
                    label = "Journal Backup (Auto-Synced)",
                    path = "entries",
                    headerText = "Automatically updated JSON & Markdown backup of all journal entries, photos, and voice memos. Included in LightOS Cloud Backups — browse or download anytime from the Light Phone Dashboard.",
                ),
                canBeBackedUp = true,
            ),
            ClientLeafNode(
                FileBrowserSpec(
                    label = "Restore / Import Backup",
                    path = "import",
                    headerText = "Upload a Light Journal backup (.zip or unzipped folder), Day One export (.zip/.json), Markdown/text notes, voice memos, or notebook photos from the Light Phone Dashboard (duplicates are skipped automatically).",
                ),
                canBeBackedUp = false,
            ),
            ClientLeafNode(
                JobSpec(
                    label = "Export Full Backup (.zip)",
                    path = JOURNAL_EXPORT_JOB_KEY,
                    headerText = "Packages all journal entries (JSON + Markdown), photos, and voice memos into a single .zip ready to download from the Light Phone Dashboard.",
                    buttonText = "Export Backup ZIP",
                ),
            ),
            ClientLeafNode(
                JobSpec(
                    label = "Clean Up & Repair Journal",
                    path = JOURNAL_REPAIR_JOB_KEY,
                    headerText = "Removes duplicate imports, splits any giant combined export entry, and relinks voice memos and photos to their proper entries.",
                    buttonText = "Repair & Clean Up",
                ),
            ),
        ),
    )

    override suspend fun onToolManagerDataUpdate() {
        super.onToolManagerDataUpdate()
        JournalRepository.peekInstance()?.let { repo ->
            JournalUsbSync.syncWithDashboard(repo)
        }
        _usbUpdateCount.value = System.currentTimeMillis()
    }
}
