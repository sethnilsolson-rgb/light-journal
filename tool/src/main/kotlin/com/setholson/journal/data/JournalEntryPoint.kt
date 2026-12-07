package com.setholson.journal.data

import com.setholson.journal.model.ImportReport
import com.thelightphone.sdk.EntryPoint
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
import java.text.SimpleDateFormat
import java.util.Locale

const val JOURNAL_EXPORT_JOB_KEY = "export-backup"

data class UsbImportSummary(
    val entriesImported: Int = 0,
    val photosImported: Int = 0,
    val audioImported: Int = 0,
    val photosQueuedForOcr: Int = 0,
    val filesProcessed: Int = 0,
) {
    val anythingImported: Boolean
        get() = entriesImported > 0 || photosQueuedForOcr > 0 || filesProcessed > 0
}

/**
 * Coordinates LightOS USB Dashboard (`tool-manager-provider`) import, backup mirroring,
 * and LightOS Cloud Backup exposure under `files/shared/`.
 *
 * Shared directory layout:
 * - `files/shared/import/`  — Drop Day One `.zip`/`.json`, Light Journal Backup `.zip`/`.json`,
 *                             `.md`/`.txt` notes, voice memos, or notebook photos (auto-OCR).
 * - `files/shared/entries/` — Auto-mirrored lossless `LightJournal-Backup.json`, human-readable
 *                             `Journal.md`, `photos/`, and `audio/` (`canBeBackedUp = true`).
 */
object JournalUsbSync {
    private val importMutex = Mutex()
    private val mirrorMutex = Mutex()

    private val PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

    fun sharedRoot(filesDir: File): File =
        File(filesDir, LightFileProvider.SHARED_DIR).apply { if (!exists()) mkdirs() }

    fun importDir(filesDir: File): File =
        File(sharedRoot(filesDir), "import").apply { if (!exists()) mkdirs() }

    fun entriesBackupDir(filesDir: File): File =
        File(sharedRoot(filesDir), "entries").apply { if (!exists()) mkdirs() }

    /**
     * Mirrors all journal entries (`LightJournal-Backup.json` + `Journal.md`) plus referenced
     * photos and voice memos into `files/shared/entries/` so they are browsable via USB
     * Dashboard and automatically included in LightOS Cloud Backups.
     */
    suspend fun syncSharedBackupMirror(repository: JournalRepository) = withContext(Dispatchers.IO) {
        mirrorMutex.withLock {
            runCatching {
                val backupDir = entriesBackupDir(repository.rootFilesDir)
                val entries = repository.getAllEntries()

                writeAtomically(
                    File(backupDir, "LightJournal-Backup.json"),
                    JournalImportParser.exportBackupJson(entries).toByteArray(Charsets.UTF_8),
                )
                writeAtomically(
                    File(backupDir, "Journal.md"),
                    JournalImportParser.exportMarkdown(entries).toByteArray(Charsets.UTF_8),
                )

                syncMediaDirectory(repository.photosDir, File(backupDir, "photos"))
                syncMediaDirectory(repository.audioDir, File(backupDir, "audio"))
            }
        }
    }

    /**
     * Processes any files dropped into `files/shared/import/` over USB Dashboard.
     * Successfully processed files are deleted from the drop folder so they won't re-import.
     */
    suspend fun processUsbImportFolder(repository: JournalRepository): UsbImportSummary =
        withContext(Dispatchers.IO) {
            importMutex.withLock {
                val dropDir = importDir(repository.rootFilesDir)
                val files = dropDir.walkTopDown()
                    .filter { it.isFile && !it.name.startsWith(".") }
                    .sortedBy { it.lastModified() }
                    .toList()
                if (files.isEmpty()) return@withLock UsbImportSummary()

                val useCelsius = runCatching { repository.getSettings().useCelsius }.getOrDefault(false)
                var totalEntries = 0
                var totalPhotos = 0
                var totalAudio = 0
                var processedFiles = 0
                val queuedPhotoPairs = mutableListOf<Pair<String, String>>()

                for (file in files) {
                    val lower = file.name.lowercase(Locale.US)
                    val ext = lower.substringAfterLast('.', "")
                    var consumed = false
                    runCatching {
                        when {
                            ext == "zip" -> {
                                val batch = JournalImportParser.parseZipExport(
                                    zipBytes = file.readBytes(),
                                    photosDir = repository.photosDir,
                                    useCelsius = useCelsius,
                                    audioDir = repository.audioDir,
                                )
                                val report: ImportReport = repository.importBatch(batch)
                                totalEntries += report.entriesImported
                                totalPhotos += report.photosImported
                                totalAudio += report.audioImported
                                consumed = true
                            }
                            ext == "json" -> {
                                val raw = file.readText(Charsets.UTF_8)
                                val batch = JournalImportParser.parseDayOneJson(
                                    rawJson = raw,
                                    useCelsius = useCelsius,
                                )
                                val report = repository.importBatch(batch)
                                totalEntries += report.entriesImported
                                consumed = true
                            }
                            ext == "md" || ext == "txt" -> {
                                val raw = file.readText(Charsets.UTF_8)
                                val entry = JournalImportParser.parseNoteFile(file.name, raw)
                                val report = repository.importBatch(
                                    ParsedImportBatch(
                                        entries = listOf(entry),
                                        extractedPhotoCount = 0,
                                        sourceLabel = "USB Dashboard Note",
                                    ),
                                )
                                totalEntries += report.entriesImported
                                consumed = true
                            }
                            ext in PHOTO_EXTENSIONS -> {
                                val savedName = repository.savePhotoBytes(file.readBytes(), ext)
                                queuedPhotoPairs += savedName to file.name
                                consumed = true
                            }
                            JournalImportParser.isAudioFileName(lower) -> {
                                val savedName = repository.saveAudioBytes(file.readBytes(), ext)
                                val entry = JournalImportParser.parseStandaloneAudioEntry(file.name, savedName)
                                val report = repository.importBatch(
                                    ParsedImportBatch(
                                        entries = listOf(entry),
                                        extractedPhotoCount = 0,
                                        sourceLabel = "USB Voice Memo",
                                        extractedAudioCount = 1,
                                    ),
                                )
                                totalEntries += report.entriesImported
                                totalAudio += 1
                                consumed = true
                            }
                        }
                    }
                    if (consumed) {
                        processedFiles++
                        runCatching { file.delete() }
                    }
                }

                if (queuedPhotoPairs.isNotEmpty()) {
                    PhotoTranscriptionQueue.enqueuePhotos(repository, queuedPhotoPairs)
                }

                // Clean up any empty subdirectories left behind in import/
                dropDir.listFiles()?.filter { it.isDirectory }?.forEach { sub ->
                    if (sub.walkTopDown().none { it.isFile }) {
                        runCatching { sub.deleteRecursively() }
                    }
                }

                if (totalEntries > 0 || totalPhotos > 0 || totalAudio > 0) {
                    syncSharedBackupMirror(repository)
                }

                UsbImportSummary(
                    entriesImported = totalEntries,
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

@EntryPoint
object JournalEntryPoint : LightEntryPoint {
    private val _usbUpdateCount = MutableStateFlow(0L)
    val usbUpdateCount: StateFlow<Long> = _usbUpdateCount.asStateFlow()

    override fun getToolManagerManifest(): ClientToolManifest = ClientToolManifest(
        title = "Journal",
        roots = listOf(
            ClientLeafNode(
                FileBrowserSpec(
                    label = "Import (Drop Backups, Day One, Notes, Photos, Audio)",
                    path = "import",
                ),
                canBeBackedUp = false,
            ),
            ClientLeafNode(
                FileBrowserSpec(
                    label = "Journal Backup (Entries & Media)",
                    path = "entries",
                ),
                canBeBackedUp = true,
            ),
            ClientLeafNode(
                JobSpec(
                    label = "Export Full Backup (.zip)",
                    path = JOURNAL_EXPORT_JOB_KEY,
                    headerText = "Packages all journal entries (JSON + Markdown), photos, and voice memos into a single .zip file ready to download over USB.",
                    buttonText = "Create Backup ZIP",
                ),
            ),
        ),
    )

    override suspend fun onToolManagerDataUpdate() {
        super.onToolManagerDataUpdate()
        JournalRepository.peekInstance()?.let { repo ->
            JournalUsbSync.processUsbImportFolder(repo)
        }
        _usbUpdateCount.value = System.currentTimeMillis()
    }
}
