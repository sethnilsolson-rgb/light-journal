package com.setholson.journal.data

import com.setholson.journal.db.JournalDao
import com.setholson.journal.db.JournalDatabase
import com.setholson.journal.db.JournalEntryEntity
import com.setholson.journal.db.JournalSettingEntity
import com.setholson.journal.db.PendingTranscriptionEntity
import com.setholson.journal.db.WellnessSessionEntity
import com.setholson.journal.model.ImportReport
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.setholson.journal.model.JournalRepairReport
import com.setholson.journal.model.JournalSettings
import com.setholson.journal.model.JournalStats
import com.setholson.journal.model.PendingTranscription
import com.setholson.journal.model.PendingTranscriptionStatus
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.buildDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Calendar
import java.util.Locale
import java.util.UUID

data class BackupSummary(
    val entryCount: Int = 0,
    val photoCount: Int = 0,
    val audioCount: Int = 0,
    val totalMediaBytes: Long = 0L,
)

class JournalRepository internal constructor(
    private val dao: JournalDao,
    private val filesDir: File,
) {
    constructor(database: JournalDatabase, filesDir: File) : this(database.journalDao(), filesDir)
    private val json = Json { ignoreUnknownKeys = true }

    val rootFilesDir: File
        get() = filesDir

    val photosDir: File
        get() = File(filesDir, "journal_photos").apply { if (!exists()) mkdirs() }

    val audioDir: File
        get() = File(filesDir, "journal_audio").apply { if (!exists()) mkdirs() }

    suspend fun getBackupSummary(): BackupSummary = withContext(Dispatchers.IO) {
        val entries = dao.getAllEntriesDesc()
        val photoFiles = photosDir.listFiles()?.filter { it.isFile }.orEmpty()
        val audioFiles = audioDir.listFiles()?.filter { it.isFile }.orEmpty()
        val totalBytes = photoFiles.sumOf { it.length() } + audioFiles.sumOf { it.length() }
        BackupSummary(
            entryCount = entries.size,
            photoCount = photoFiles.size,
            audioCount = audioFiles.size,
            totalMediaBytes = totalBytes,
        )
    }

    // -------------------------------------------------------------------------
    // Settings
    // -------------------------------------------------------------------------

    suspend fun getSettings(): JournalSettings = withContext(Dispatchers.IO) {
        val raw = dao.getSetting(KEY_SETTINGS)
        val loaded = if (raw == null) {
            JournalSettings()
        } else {
            runCatching { json.decodeFromString<JournalSettings>(raw) }.getOrDefault(JournalSettings())
        }
        com.setholson.journal.ui.JournalComposerWheelController.setEnabled(loaded.wheelCursorEnabled)
        loaded
    }

    suspend fun saveSettings(settings: JournalSettings) = withContext(Dispatchers.IO) {
        com.setholson.journal.ui.JournalComposerWheelController.setEnabled(settings.wheelCursorEnabled)
        dao.putSetting(
            JournalSettingEntity(KEY_SETTINGS, json.encodeToString(settings))
        )
    }

    // -------------------------------------------------------------------------
    // Entries CRUD & Queries
    // -------------------------------------------------------------------------

    suspend fun getAllEntries(): List<JournalEntry> = withContext(Dispatchers.IO) {
        dao.getAllEntriesDesc().map { it.toModel() }
    }

    suspend fun getEntryById(id: Long): JournalEntry? = withContext(Dispatchers.IO) {
        dao.getEntryById(id)?.toModel()
    }

    suspend fun getEntryByExternalId(externalId: String): JournalEntry? = withContext(Dispatchers.IO) {
        if (externalId.isBlank()) return@withContext null
        dao.getEntryByExternalId(externalId)?.toModel()
    }

    suspend fun getOnThisDayEntries(now: Calendar = Calendar.getInstance()): List<JournalEntry> =
        withContext(Dispatchers.IO) {
            val year = now.get(Calendar.YEAR)
            val month = now.get(Calendar.MONTH) + 1
            val day = now.get(Calendar.DAY_OF_MONTH)
            dao.getOnThisDayEntries(month, day, year).map { it.toModel() }
        }

    suspend fun hasEntryToday(now: Calendar = Calendar.getInstance()): Boolean =
        withContext(Dispatchers.IO) {
            val year = now.get(Calendar.YEAR)
            val month = now.get(Calendar.MONTH) + 1
            val day = now.get(Calendar.DAY_OF_MONTH)
            dao.getEntriesForDate(year, month, day).isNotEmpty()
        }

    suspend fun searchEntries(
        query: String,
        onlyStarred: Boolean = false,
        onlyPhotos: Boolean = false,
        onlyAudio: Boolean = false,
        onlyOnThisDay: Boolean = false,
    ): List<JournalEntry> = withContext(Dispatchers.IO) {
        val base = when {
            onlyOnThisDay -> getOnThisDayEntries()
            onlyStarred -> dao.getStarredEntries().map { it.toModel() }
            onlyPhotos -> dao.getEntriesWithPhotos().map { it.toModel() }
            onlyAudio -> dao.getEntriesWithAudio().map { it.toModel() }
            else -> dao.getAllEntriesDesc().map { it.toModel() }
        }
        val parsed = parseJournalSearchQuery(query)
        if (parsed.isEmpty) return@withContext base
        base.filter { entry -> parsed.matches(entry) }
    }

    suspend fun saveEntry(entry: JournalEntry): Long = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = entry.createdAtEpochMs }
        val normalized = entry.copy(
            externalId = entry.externalId.ifBlank { JournalGitHubSync.stableExternalId("") },
            updatedAtEpochMs = now,
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
        )
        val id = dao.upsertEntry(normalized.toEntity())
        JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        JournalGitHubSync.triggerBackgroundSync(this@JournalRepository)
        id
    }

    suspend fun upsertSyncedEntry(entry: JournalEntry, syncMirror: Boolean = true): Long = withContext(Dispatchers.IO) {
        val cal = Calendar.getInstance().apply { timeInMillis = entry.createdAtEpochMs }
        val normalized = entry.copy(
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
        )
        val id = dao.upsertEntry(normalized.toEntity())
        if (syncMirror) {
            JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        }
        id
    }

    suspend fun toggleStar(entryId: Long): JournalEntry? = withContext(Dispatchers.IO) {
        val existing = dao.getEntryById(entryId) ?: return@withContext null
        val updated = existing.copy(starred = !existing.starred, updatedAtEpochMs = System.currentTimeMillis())
        dao.upsertEntry(updated)
        JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        JournalGitHubSync.triggerBackgroundSync(this@JournalRepository)
        updated.toModel()
    }

    suspend fun deleteEntry(
        entryId: Long,
        triggerCloudSync: Boolean = true,
        syncMirror: Boolean = true,
    ) = withContext(Dispatchers.IO) {
        val existing = dao.getEntryById(entryId)?.toModel()
        dao.deleteEntry(entryId)
        if (existing != null) {
            val remaining = dao.getAllEntriesDesc().map { it.toModel() }
            val stillUsedPhotos = remaining.flatMap { it.photoFiles }.map { it.substringAfterLast('/') }.toSet()
            val stillUsedAudios = remaining.flatMap { it.audioFiles }.map { it.substringAfterLast('/') }.toSet()
            existing.photoFiles.forEach { rel ->
                if (rel.substringAfterLast('/') !in stillUsedPhotos) {
                    runCatching { getPhotoFile(rel).delete() }
                }
            }
            existing.audioFiles.forEach { rel ->
                if (rel.substringAfterLast('/') !in stillUsedAudios) {
                    runCatching { getAudioFile(rel).delete() }
                }
            }
        }
        if (syncMirror) {
            JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        }
        if (triggerCloudSync) {
            JournalGitHubSync.triggerBackgroundSync(this@JournalRepository)
        }
    }

    // -------------------------------------------------------------------------
    // Photos (Phone Album & Physical Journal Uploads)
    // -------------------------------------------------------------------------

    suspend fun savePhotoBytes(bytes: ByteArray, extension: String = "jpg"): String =
        withContext(Dispatchers.IO) {
            val safeExt = extension.lowercase(Locale.US).filter { it.isLetterOrDigit() }.ifBlank { "jpg" }
            val fileName = "photo_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.$safeExt"
            val dest = File(photosDir, fileName)
            FileOutputStream(dest).use { it.write(bytes) }
            fileName
        }

    suspend fun copyPhotoStream(input: InputStream, extension: String = "jpg"): String =
        withContext(Dispatchers.IO) {
            val safeExt = extension.lowercase(Locale.US).filter { it.isLetterOrDigit() }.ifBlank { "jpg" }
            val fileName = "photo_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.$safeExt"
            val dest = File(photosDir, fileName)
            FileOutputStream(dest).use { out -> input.copyTo(out) }
            fileName
        }

    fun getPhotoFile(relativeName: String): File {
        val direct = File(photosDir, relativeName)
        if (direct.isFile) return direct
        val base = relativeName.substringAfterLast('/')
        if (base != relativeName) {
            val flat = File(photosDir, base)
            if (flat.isFile) return flat
        }
        return direct
    }

    // -------------------------------------------------------------------------
    // Voice Memos (Recordings & Audio Imports)
    // -------------------------------------------------------------------------

    fun newRecordingFile(): File {
        val fileName = "memo_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.m4a"
        return File(audioDir, fileName)
    }

    suspend fun saveAudioBytes(bytes: ByteArray, extension: String = "m4a"): String =
        withContext(Dispatchers.IO) {
            val safeExt = extension.lowercase(Locale.US).filter { it.isLetterOrDigit() }.ifBlank { "m4a" }
            val fileName = "memo_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.$safeExt"
            val dest = File(audioDir, fileName)
            FileOutputStream(dest).use { it.write(bytes) }
            fileName
        }

    fun getAudioFile(relativeName: String): File {
        val direct = File(audioDir, relativeName)
        if (direct.isFile) return direct
        val base = relativeName.substringAfterLast('/')
        if (base != relativeName) {
            val flat = File(audioDir, base)
            if (flat.isFile) return flat
        }
        return direct
    }

    // -------------------------------------------------------------------------
    // Imports (Day One JSON/ZIP, Notes MD/TXT, Voice Memos, Physical Journal Photos)
    // -------------------------------------------------------------------------

    suspend fun importBatch(batch: ParsedImportBatch): ImportReport = withContext(Dispatchers.IO) {
        var imported = 0
        var repaired = 0
        var skipped = 0

        val existingList = dao.getAllEntriesDesc().map { it.toModel() }.toMutableList()
        val standaloneStubsToRemove = mutableSetOf<Long>()

        for (rawEntry in batch.entries) {
            if (isBackupReadmeEntry(rawEntry)) {
                skipped++
                continue
            }

            // Resolve any media refs that already exist on disk before matching/saving
            val entry = rawEntry.copy(
                photoFiles = rawEntry.photoFiles.map { ref ->
                    if (getPhotoFile(ref).isFile) getPhotoFile(ref).name
                    else JournalImportParser.findMatchingMediaFileOnDisk(ref, photosDir) ?: ref
                }.distinct(),
                audioFiles = rawEntry.audioFiles.map { ref ->
                    if (getAudioFile(ref).isFile) getAudioFile(ref).name
                    else JournalImportParser.findMatchingMediaFileOnDisk(ref, audioDir) ?: ref
                }.distinct(),
            )

            // Match existing entry by externalId first, then by same-day content match
            val matchIdx = findMatchingEntryIndex(existingList, entry)
            if (matchIdx >= 0) {
                val existing = existingList[matchIdx]
                val merged = mergeEntryPreferringCleanAndWorkingMedia(existing, entry)
                if (merged != existing) {
                    val savedId = dao.upsertEntry(merged.toEntity())
                    existingList[matchIdx] = merged.copy(id = savedId)
                    repaired++
                } else {
                    skipped++
                }
                // Clean up any orphaned standalone Voice Memo stub that matches the newly linked audio
                collectMatchingVoiceStubIds(existingList, merged, standaloneStubsToRemove)
                continue
            }

            val savedId = dao.upsertEntry(entry.toEntity())
            val savedEntry = entry.copy(id = savedId)
            existingList.add(0, savedEntry)
            collectMatchingVoiceStubIds(existingList, savedEntry, standaloneStubsToRemove)
            imported++
        }

        // Remove superseded standalone voice-memo stubs without touching disk audio files
        for (stubId in standaloneStubsToRemove) {
            dao.deleteEntry(stubId)
        }

        if (imported > 0 || repaired > 0 || standaloneStubsToRemove.isNotEmpty()) {
            JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        }
        ImportReport(
            entriesImported = imported,
            photosImported = batch.extractedPhotoCount,
            skippedDuplicates = skipped,
            sourceLabel = batch.sourceLabel,
            audioImported = batch.extractedAudioCount,
            entriesRepaired = repaired,
        )
    }

    /**
     * Checks whether an incoming loose audio file matches an existing journal entry's audio reference
     * (e.g., when Light Dash uploads `LightJournal-Backup.json` first and `audio/` files moments later).
     * If matched, writes the file into [audioDir], updates the matching entry(s), and returns true.
     */
    suspend fun attachIncomingAudioFile(originalFileName: String, bytes: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            val entries = dao.getAllEntriesDesc().map { it.toModel() }
            val matching = entries.filter { e ->
                e.audioFiles.any { ref -> JournalImportParser.mediaReferenceMatches(ref, originalFileName) }
            }
            if (matching.isEmpty()) return@withContext false

            val savedName = JournalImportParser.writeOrReuseMediaBytes(
                bytes = bytes,
                originalFileName = originalFileName,
                targetDir = audioDir,
                fallbackPrefix = "memo",
                defaultExt = originalFileName.substringAfterLast('.', "m4a"),
            )
            for (entry in matching) {
                val updatedAudios = entry.audioFiles.map { ref ->
                    if (JournalImportParser.mediaReferenceMatches(ref, originalFileName)) savedName else ref
                }.distinct()
                if (updatedAudios != entry.audioFiles) {
                    dao.upsertEntry(entry.copy(audioFiles = updatedAudios).toEntity())
                }
            }
            JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
            true
        }

    /**
     * Checks whether an incoming loose photo file matches an existing journal entry's photo reference.
     * If matched, writes the file into [photosDir], updates the matching entry(s), and returns true
     * so it is NOT mistakenly queued for handwriting OCR.
     */
    suspend fun attachIncomingPhotoFile(originalFileName: String, bytes: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            val entries = dao.getAllEntriesDesc().map { it.toModel() }
            val matching = entries.filter { e ->
                e.photoFiles.any { ref -> JournalImportParser.mediaReferenceMatches(ref, originalFileName) }
            }
            if (matching.isEmpty()) return@withContext false

            val savedName = JournalImportParser.writeOrReuseMediaBytes(
                bytes = bytes,
                originalFileName = originalFileName,
                targetDir = photosDir,
                fallbackPrefix = "photo",
                defaultExt = originalFileName.substringAfterLast('.', "jpg"),
            )
            for (entry in matching) {
                val updatedPhotos = entry.photoFiles.map { ref ->
                    if (JournalImportParser.mediaReferenceMatches(ref, originalFileName)) savedName else ref
                }.distinct()
                if (updatedPhotos != entry.photoFiles) {
                    dao.upsertEntry(entry.copy(photoFiles = updatedPhotos).toEntity())
                }
            }
            JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
            true
        }

    /**
     * 1-tap repair for messy or broken backup imports:
     * 1. Removes `README.txt` backup-artifact entries.
     * 2. Splits/removes giant combined `Journal.md` (`Light Journal Export`) entries safely.
     * 3. Strips raw YAML frontmatter from `entries/` Markdown notes and restores real titles & metadata.
     * 4. Relinks broken/missing voice memos & photos from disk, backup mirror, and orphaned
     *    `Voice Memo Import` stub entries back onto their real journal entries.
     * 5. Merges duplicate entries, keeping the cleanest & richest copy with all working media.
     */
    suspend fun repairAndCleanImportedJournal(): JournalRepairReport = withContext(Dispatchers.IO) {
        val working = dao.getAllEntriesDesc().map { it.toModel() }.toMutableList()
        val idsToDelete = mutableSetOf<Long>()
        val modifiedIds = mutableSetOf<Long>()

        var readmeRemoved = 0
        var giantRemoved = 0
        var frontmatterCleaned = 0
        var voiceRelinked = 0
        var photosRelinked = 0
        var standaloneStubsRemoved = 0
        var duplicatesMerged = 0

        // Step 0: Recover any missing media files that still exist in shared/entries/{audio,photos}
        val mirrorAudioDir = File(JournalUsbSync.entriesBackupDir(filesDir), "audio")
        val mirrorPhotosDir = File(JournalUsbSync.entriesBackupDir(filesDir), "photos")

        // Step 1: Remove README.txt junk entries
        val iter1 = working.iterator()
        while (iter1.hasNext()) {
            val e = iter1.next()
            if (isBackupReadmeEntry(e)) {
                idsToDelete += e.id
                iter1.remove()
                readmeRemoved++
            }
        }

        // Step 2: Handle giant combined `Journal.md` entries safely (split first so nothing is lost)
        val newlySplitEntries = mutableListOf<JournalEntry>()
        val iter2 = working.iterator()
        while (iter2.hasNext()) {
            val e = iter2.next()
            if (isGiantCombinedExportEntry(e)) {
                val mdPayload = if (e.body.trimStart().startsWith("# Light Journal Export")) {
                    e.body
                } else {
                    "# Light Journal Export\n\n${e.body}"
                }
                newlySplitEntries += JournalImportParser.parseCombinedJournalMarkdown(
                    rawMarkdown = mdPayload,
                    existingPhotosDir = photosDir,
                    existingAudioDir = audioDir,
                )
                idsToDelete += e.id
                iter2.remove()
                giantRemoved++
            }
        }

        // Step 3: Clean raw YAML frontmatter notes (from old `entries/*.md` imports)
        for (i in working.indices) {
            val e = working[i]
            if (hasRawYamlFrontmatter(e.body)) {
                val reparsed = JournalImportParser.parseNoteFile(
                    fileName = "${dateIsoOfEntry(e)}_${e.title}.md",
                    rawText = e.body,
                    existingPhotosDir = photosDir,
                    existingAudioDir = audioDir,
                )
                val cleaned = e.copy(
                    createdAtEpochMs = reparsed.createdAtEpochMs,
                    year = reparsed.year,
                    month = reparsed.month,
                    dayOfMonth = reparsed.dayOfMonth,
                    title = reparsed.title.ifBlank { e.title },
                    body = reparsed.body,
                    promptUsed = reparsed.promptUsed.ifBlank { e.promptUsed },
                    mood = if (reparsed.mood != JournalMood.NONE) reparsed.mood else e.mood,
                    tags = (e.tags + reparsed.tags).distinct(),
                    locationName = reparsed.locationName.ifBlank { e.locationName },
                    weatherSummary = reparsed.weatherSummary.ifBlank { e.weatherSummary },
                    circumstances = reparsed.circumstances.ifBlank { e.circumstances },
                    photoFiles = (e.photoFiles + reparsed.photoFiles).distinct(),
                    audioFiles = (e.audioFiles + reparsed.audioFiles).distinct(),
                    starred = e.starred || reparsed.starred,
                )
                if (cleaned != e) {
                    working[i] = cleaned
                    modifiedIds += cleaned.id
                    frontmatterCleaned++
                }
            }
        }

        // Insert any split entries from giant `Journal.md` ONLY if no matching individual entry exists
        for (split in newlySplitEntries) {
            if (findMatchingEntryIndex(working, split) < 0) {
                val newId = dao.upsertEntry(split.toEntity())
                working += split.copy(id = newId)
            }
        }

        // Step 4: Deduplicate & merge duplicate entries FIRST (keeping the richest copy!)
        // so duplicates never compete for the same standalone voice memo stub during relinking.
        val visited = BooleanArray(working.size)
        val survivors = mutableListOf<JournalEntry>()

        for (i in working.indices) {
            if (visited[i]) continue
            visited[i] = true
            val group = mutableListOf(working[i])
            for (j in i + 1 until working.size) {
                if (visited[j]) continue
                if (group.any { areDuplicateEntries(it, working[j]) }) {
                    visited[j] = true
                    group += working[j]
                }
            }
            if (group.size == 1) {
                survivors += group.first()
            } else {
                val sorted = group.sortedByDescending { scoreEntryRichness(it) }
                var winner = sorted.first()
                for (loser in sorted.drop(1)) {
                    winner = mergeEntryPreferringCleanAndWorkingMedia(winner, loser)
                    idsToDelete += loser.id
                    duplicatesMerged++
                }
                modifiedIds += winner.id
                survivors += winner
            }
        }

        // Step 5: Relink broken/missing voice memos & photos onto the clean surviving journal entries
        val consumedVoiceStubIds = mutableSetOf<Long>()
        val standaloneVoiceEntries = survivors.filter { isStandaloneVoiceStub(it) && it.audioFiles.any { a -> getAudioFile(a).isFile } }

        for (i in survivors.indices) {
            val e = survivors[i]
            if (e.id in consumedVoiceStubIds || isStandaloneVoiceStub(e)) continue
            val entryDateIso = dateIsoOfEntry(e)

            // 5a + 5b: Relink missing audio files
            if (e.audioFiles.isNotEmpty()) {
                var audioChanged = false
                val fixedAudios = e.audioFiles.map { ref ->
                    val direct = getAudioFile(ref)
                    if (direct.isFile) {
                        if (direct.name != ref) audioChanged = true
                        direct.name
                    } else {
                        val diskMatch = JournalImportParser.findMatchingMediaFileOnDisk(ref, audioDir)
                        if (diskMatch != null) {
                            audioChanged = true
                            voiceRelinked++
                            diskMatch
                        } else {
                            val mirrorMatch = JournalImportParser.findMatchingMediaFileOnDisk(ref, mirrorAudioDir)
                            if (mirrorMatch != null) {
                                val src = File(mirrorAudioDir, mirrorMatch)
                                val copied = JournalImportParser.writeOrReuseMediaBytes(
                                    bytes = src.readBytes(),
                                    originalFileName = mirrorMatch,
                                    targetDir = audioDir,
                                    fallbackPrefix = "memo",
                                    defaultExt = mirrorMatch.substringAfterLast('.', "m4a"),
                                )
                                audioChanged = true
                                voiceRelinked++
                                copied
                            } else {
                                val stubMatch = standaloneVoiceEntries.firstOrNull { stub ->
                                    stub.id !in consumedVoiceStubIds &&
                                        JournalImportParser.standaloneVoiceTitleMatchesRef(
                                            standaloneTitle = stub.title,
                                            standaloneDateIso = dateIsoOfEntry(stub),
                                            expectedRef = ref,
                                        )
                                }
                                if (stubMatch != null) {
                                    val playable = stubMatch.audioFiles.first { getAudioFile(it).isFile }
                                    consumedVoiceStubIds += stubMatch.id
                                    audioChanged = true
                                    voiceRelinked++
                                    getAudioFile(playable).name
                                } else {
                                    ref
                                }
                            }
                        }
                    }
                }.distinct()

                if (audioChanged) {
                    survivors[i] = survivors[i].copy(audioFiles = fixedAudios)
                    modifiedIds += survivors[i].id
                }
            }

            // 5c: Relink missing photo files (from photosDir, backup mirror, or bogus OCR queue)
            if (e.photoFiles.isNotEmpty()) {
                var photoChanged = false
                val pendingOcr = dao.getAllPendingTranscriptions().map { it.toModel() }
                val fixedPhotos = e.photoFiles.map { ref ->
                    val direct = getPhotoFile(ref)
                    if (direct.isFile) {
                        if (direct.name != ref) photoChanged = true
                        direct.name
                    } else {
                        val diskMatch = JournalImportParser.findMatchingMediaFileOnDisk(ref, photosDir)
                        if (diskMatch != null) {
                            photoChanged = true
                            photosRelinked++
                            diskMatch
                        } else {
                            val mirrorMatch = JournalImportParser.findMatchingMediaFileOnDisk(ref, mirrorPhotosDir)
                            if (mirrorMatch != null) {
                                val src = File(mirrorPhotosDir, mirrorMatch)
                                val copied = JournalImportParser.writeOrReuseMediaBytes(
                                    bytes = src.readBytes(),
                                    originalFileName = mirrorMatch,
                                    targetDir = photosDir,
                                    fallbackPrefix = "photo",
                                    defaultExt = mirrorMatch.substringAfterLast('.', "jpg"),
                                )
                                photoChanged = true
                                photosRelinked++
                                copied
                            } else {
                                val ocrMatch = pendingOcr.firstOrNull { item ->
                                    JournalImportParser.mediaReferenceMatches(ref, item.originalFileName) &&
                                        getPhotoFile(item.photoFileName).isFile
                                }
                                if (ocrMatch != null) {
                                    dao.deletePendingTranscription(ocrMatch.id)
                                    photoChanged = true
                                    photosRelinked++
                                    getPhotoFile(ocrMatch.photoFileName).name
                                } else {
                                    ref
                                }
                            }
                        }
                    }
                }.distinct()

                if (photoChanged) {
                    survivors[i] = survivors[i].copy(photoFiles = fixedPhotos)
                    modifiedIds += survivors[i].id
                }
            }

            // Extra pass: if a real entry on entryDateIso STILL has missing audioFiles, and it is the ONLY
            // entry on that date with missing audio, and there are unconsumed standalone backup-named
            // Voice Memo Import entries on that exact date, link them cleanly in order!
            val stillMissing = survivors[i].audioFiles.filter { !getAudioFile(it).isFile }
            if (stillMissing.isNotEmpty()) {
                val otherEntriesOnDateWithMissingAudio = survivors.count { other ->
                    other.id != survivors[i].id &&
                        other.id !in consumedVoiceStubIds &&
                        !isStandaloneVoiceStub(other) &&
                        dateIsoOfEntry(other) == entryDateIso &&
                        other.audioFiles.any { !getAudioFile(it).isFile }
                }
                if (otherEntriesOnDateWithMissingAudio == 0) {
                    val dateStubs = standaloneVoiceEntries
                        .filter { it.id !in consumedVoiceStubIds && dateIsoOfEntry(it) == entryDateIso }
                        .sortedBy { it.title }
                    if (dateStubs.isNotEmpty()) {
                        val stubQueue = ArrayDeque(dateStubs)
                        var updated = false
                        val relinked = survivors[i].audioFiles.map { ref ->
                            if (getAudioFile(ref).isFile) {
                                ref
                            } else if (stubQueue.isNotEmpty()) {
                                val stub = stubQueue.removeFirst()
                                consumedVoiceStubIds += stub.id
                                updated = true
                                voiceRelinked++
                                getAudioFile(stub.audioFiles.first { getAudioFile(it).isFile }).name
                            } else {
                                ref
                            }
                        }.distinct()
                        if (updated) {
                            survivors[i] = survivors[i].copy(audioFiles = relinked)
                            modifiedIds += survivors[i].id
                        }
                    }
                }
            }
        }

        // Remove consumed standalone voice stubs from survivors & schedule DB deletion
        if (consumedVoiceStubIds.isNotEmpty()) {
            survivors.removeAll { it.id in consumedVoiceStubIds }
            idsToDelete += consumedVoiceStubIds
            standaloneStubsRemoved += consumedVoiceStubIds.size
        }

        // Also remove any standalone Voice Memo Import stub whose audio file is ALREADY linked to a real entry
        val linkedAudioFiles = survivors
            .filter { !isStandaloneVoiceStub(it) }
            .flatMap { it.audioFiles }
            .map { it.substringAfterLast('/').lowercase(Locale.US) }
            .toSet()
        val iterStub = survivors.iterator()
        while (iterStub.hasNext()) {
            val e = iterStub.next()
            if (isStandaloneVoiceStub(e) && e.audioFiles.isNotEmpty() &&
                e.audioFiles.all { it.substringAfterLast('/').lowercase(Locale.US) in linkedAudioFiles }
            ) {
                idsToDelete += e.id
                iterStub.remove()
                standaloneStubsRemoved++
            }
        }

        // Persist all updated winners and delete removed/merged rows (without deleting referenced media!)
        for (entry in survivors) {
            if (entry.id in modifiedIds) {
                dao.upsertEntry(entry.toEntity())
            }
        }
        for (delId in idsToDelete) {
            dao.deleteEntry(delId)
        }

        // Count any audio references still missing on disk so the user knows whether a ZIP re-upload can restore more
        val brokenAudioRemaining = survivors.sumOf { e ->
            e.audioFiles.count { !getAudioFile(it).isFile }
        }

        if (readmeRemoved > 0 || giantRemoved > 0 || duplicatesMerged > 0 ||
            voiceRelinked > 0 || photosRelinked > 0 || frontmatterCleaned > 0 || standaloneStubsRemoved > 0
        ) {
            JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        }

        JournalRepairReport(
            giantEntriesRemoved = giantRemoved,
            readmeEntriesRemoved = readmeRemoved,
            duplicatesMerged = duplicatesMerged,
            voiceMemosRelinked = voiceRelinked,
            photosRelinked = photosRelinked,
            frontmatterCleaned = frontmatterCleaned,
            standaloneVoiceStubsRemoved = standaloneStubsRemoved,
            brokenAudioRemaining = brokenAudioRemaining,
            finalEntryCount = survivors.size,
        )
    }

    // -------------------------------------------------------------------------
    // Deduplication, Healing & Repair Helpers
    // -------------------------------------------------------------------------

    private fun isBackupReadmeEntry(entry: JournalEntry): Boolean {
        if (JournalImportParser.isBackupReadmeFile(entry.title, entry.body)) return true
        if (entry.title.startsWith("Light Journal — Complete Backup Archive", ignoreCase = true) ||
            entry.title.startsWith("Light Journal - Complete Backup Archive", ignoreCase = true)
        ) {
            return true
        }
        if (entry.body.contains("LightJournal-Backup.json") && entry.body.contains("What's inside:")) {
            return true
        }
        return false
    }

    private fun isGiantCombinedExportEntry(entry: JournalEntry): Boolean {
        if (JournalImportParser.isCombinedJournalExportMarkdown(entry.body)) return true
        if (entry.title.equals("Light Journal Export", ignoreCase = true) &&
            entry.body.contains("## ") &&
            (entry.body.contains("---") || entry.body.lines().count { it.startsWith("## ") } >= 1)
        ) {
            return true
        }
        return false
    }

    private fun hasRawYamlFrontmatter(body: String): Boolean {
        val trimmed = body.replace("\r\n", "\n").trimStart()
        if (!trimmed.startsWith("---\n")) return false
        val secondFence = trimmed.indexOf("\n---", startIndex = 4)
        if (secondFence <= 4) return false
        val header = trimmed.substring(4, secondFence)
        return header.contains("date:") || header.contains("title:") || header.contains("source:")
    }

    private fun isStandaloneVoiceStub(entry: JournalEntry): Boolean {
        val src = entry.sourceApp.lowercase(Locale.US)
        val isVoiceSource = src.contains("voice memo") || src.contains("usb voice")
        return isVoiceSource && entry.body.isBlank() && entry.audioFiles.size == 1 && entry.photoFiles.isEmpty()
    }

    private fun dateIsoOfEntry(entry: JournalEntry): String =
        String.format(Locale.US, "%04d-%02d-%02d", entry.year, entry.month, entry.dayOfMonth)

    private fun normalizeCompareText(raw: String): String =
        raw.lowercase(Locale.US)
            .replace(Regex("""!\[Photo \d+]\([^)]+\)"""), "")
            .replace(Regex("""-\s*\[Voice Memo \d+]\([^)]+\)"""), "")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()

    private fun areDuplicateEntries(a: JournalEntry, b: JournalEntry): Boolean {
        if (a.externalId.isNotBlank() && a.externalId == b.externalId) return true
        if (isStandaloneVoiceStub(a) != isStandaloneVoiceStub(b)) return false

        val sameDay = a.year == b.year && a.month == b.month && a.dayOfMonth == b.dayOfMonth
        val within24h = kotlin.math.abs(a.createdAtEpochMs - b.createdAtEpochMs) <= 86_400_000L

        val titleA = normalizeCompareText(a.title)
        val titleB = normalizeCompareText(b.title)
        val bodyA = normalizeCompareText(a.body)
        val bodyB = normalizeCompareText(b.body)

        if (sameDay) {
            if (bodyA.isNotBlank() && bodyA == bodyB) {
                if (titleA.isBlank() || titleB.isBlank() || titleA == titleB) return true
                if (bodyA.length >= 20) return true
            }
            if (titleA.isNotBlank() && titleA == titleB) {
                if (bodyA == bodyB) return true
                if (bodyA.isBlank() || bodyB.isBlank()) return true
                val shorter = minOf(bodyA.length, bodyB.length)
                val longer = maxOf(bodyA.length, bodyB.length)
                if (shorter >= 20 && (bodyA.contains(bodyB) || bodyB.contains(bodyA)) && shorter * 10 >= longer * 7) {
                    return true
                }
            }
            // Also handle voice-only entries with empty body & same title on same day
            if (bodyA.isBlank() && bodyB.isBlank() && titleA.isNotBlank() && titleA == titleB) {
                return true
            }
        }

        // Timezone ±1 day guard for identical long entries
        if (within24h && bodyA.length >= 40 && bodyA == bodyB && (titleA == titleB || titleA.isBlank() || titleB.isBlank())) {
            return true
        }
        return false
    }

    private fun findMatchingEntryIndex(list: List<JournalEntry>, candidate: JournalEntry): Int {
        if (candidate.externalId.isNotBlank()) {
            val byId = list.indexOfFirst { it.externalId.isNotBlank() && it.externalId == candidate.externalId }
            if (byId >= 0) return byId
        }
        return list.indexOfFirst { areDuplicateEntries(it, candidate) }
    }

    private fun scoreEntryRichness(entry: JournalEntry): Int {
        var score = 0
        val src = entry.sourceApp.lowercase(Locale.US)
        if (!src.contains("notes import") && !src.contains("markdown")) score += 100
        if (!hasRawYamlFrontmatter(entry.body)) score += 35
        score += entry.audioFiles.count { getAudioFile(it).isFile } * 45
        score += entry.photoFiles.count { getPhotoFile(it).isFile } * 30
        if (entry.title.isNotBlank() && !entry.title.matches(Regex("""^\d{4}\s+\d{2}\s+\d{2}.*"""))) score += 25
        if (entry.mood != JournalMood.NONE) score += 10
        if (entry.locationName.isNotBlank()) score += 10
        if (entry.weatherSummary.isNotBlank()) score += 10
        if (entry.promptUsed.isNotBlank()) score += 8
        if (entry.circumstances.isNotBlank()) score += 8
        if (entry.tags.isNotEmpty()) score += 10
        if (entry.starred) score += 8
        score += (entry.body.length.coerceAtMost(600) / 30)
        return score
    }

    private fun mergeMediaLists(
        primary: List<String>,
        secondary: List<String>,
        existsOnDisk: (String) -> Boolean,
    ): List<String> {
        val result = mutableListOf<String>()
        val secondaryWorking = secondary.filter(existsOnDisk)

        for (ref in primary) {
            if (existsOnDisk(ref)) {
                result += ref
            } else {
                // Heal broken ref with matching working file from secondary if available
                val replacement = secondaryWorking.firstOrNull { cand ->
                    JournalImportParser.mediaReferenceMatches(ref, cand)
                }
                result += replacement ?: ref
            }
        }
        // Append any additional working media files from secondary not already represented
        for (cand in secondaryWorking) {
            val alreadyPresent = result.any { existing ->
                existing.equals(cand, ignoreCase = true) ||
                    JournalImportParser.mediaReferenceMatches(existing, cand)
            }
            if (!alreadyPresent) {
                result += cand
            }
        }
        // If result contains both a working file and a broken ref for the same slot/hash, drop the broken ref
        val workingResult = result.filter(existsOnDisk)
        return result.filter { ref ->
            existsOnDisk(ref) || workingResult.none { w -> JournalImportParser.mediaReferenceMatches(ref, w) }
        }.distinct()
    }

    private fun mergeEntryPreferringCleanAndWorkingMedia(
        base: JournalEntry,
        incoming: JournalEntry,
    ): JournalEntry {
        val baseHasYaml = hasRawYamlFrontmatter(base.body)
        val incomingHasYaml = hasRawYamlFrontmatter(incoming.body)

        val mergedTitle = when {
            baseHasYaml && !incomingHasYaml && incoming.title.isNotBlank() -> incoming.title
            base.title.isBlank() && incoming.title.isNotBlank() -> incoming.title
            base.title.matches(Regex("""^\d{4}\s+\d{2}\s+\d{2}.*""")) && incoming.title.isNotBlank() &&
                !incoming.title.matches(Regex("""^\d{4}\s+\d{2}\s+\d{2}.*""")) -> incoming.title
            else -> base.title
        }
        val mergedBody = when {
            baseHasYaml && !incomingHasYaml -> incoming.body
            base.body.isBlank() && incoming.body.isNotBlank() -> incoming.body
            else -> base.body
        }
        val mergedPhotos = mergeMediaLists(base.photoFiles, incoming.photoFiles) { getPhotoFile(it).isFile }
        val mergedAudios = mergeMediaLists(base.audioFiles, incoming.audioFiles) { getAudioFile(it).isFile }
        val mergedExternalId = when {
            base.externalId.isBlank() -> incoming.externalId
            base.externalId.startsWith("note_") && incoming.externalId.isNotBlank() && !incoming.externalId.startsWith("note_") ->
                incoming.externalId
            else -> base.externalId
        }
        val mergedSource = when {
            base.sourceApp.equals("Notes Import", ignoreCase = true) &&
                !incoming.sourceApp.equals("Notes Import", ignoreCase = true) -> incoming.sourceApp
            else -> base.sourceApp
        }

        return base.copy(
            externalId = mergedExternalId,
            title = mergedTitle,
            body = mergedBody,
            promptUsed = base.promptUsed.ifBlank { incoming.promptUsed },
            mood = if (base.mood != JournalMood.NONE) base.mood else incoming.mood,
            tags = (base.tags + incoming.tags).distinct(),
            locationName = base.locationName.ifBlank { incoming.locationName },
            weatherSummary = base.weatherSummary.ifBlank { incoming.weatherSummary },
            circumstances = base.circumstances.ifBlank { incoming.circumstances },
            photoFiles = mergedPhotos,
            audioFiles = mergedAudios,
            starred = base.starred || incoming.starred,
            sourceApp = mergedSource,
        )
    }

    private fun collectMatchingVoiceStubIds(
        allEntries: List<JournalEntry>,
        realEntry: JournalEntry,
        outStubIds: MutableSet<Long>,
    ) {
        if (isStandaloneVoiceStub(realEntry) || realEntry.audioFiles.isEmpty()) return
        val workingAudios = realEntry.audioFiles.filter { getAudioFile(it).isFile }
        if (workingAudios.isEmpty()) return

        for (candidate in allEntries) {
            if (candidate.id == realEntry.id || candidate.id in outStubIds) continue
            if (!isStandaloneVoiceStub(candidate)) continue
            val stubAudio = candidate.audioFiles.firstOrNull() ?: continue
            val matches = workingAudios.any { wa ->
                JournalImportParser.mediaReferenceMatches(wa, stubAudio) ||
                    JournalImportParser.standaloneVoiceTitleMatchesRef(
                        standaloneTitle = candidate.title,
                        standaloneDateIso = dateIsoOfEntry(candidate),
                        expectedRef = wa,
                    )
            }
            if (matches) {
                outStubIds += candidate.id
            }
        }
    }

    suspend fun createPhysicalJournalEntry(
        title: String,
        notes: String,
        dateIso: String?,
        location: String,
        photoFileNames: List<String>,
    ): Long = withContext(Dispatchers.IO) {
        val epoch = dateIso?.let { JournalImportParser.parseDateIsoToEpoch(it) } ?: System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = epoch }
        val entry = JournalEntry(
            createdAtEpochMs = epoch,
            updatedAtEpochMs = System.currentTimeMillis(),
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
            title = title.ifBlank { "Physical Journal Pages" },
            body = notes,
            locationName = location,
            photoFiles = photoFileNames,
            tags = listOf("physical-journal"),
            sourceApp = "Physical Journal",
        )
        val id = dao.upsertEntry(entry.toEntity())
        JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        id
    }

    suspend fun createVoiceMemoEntry(
        title: String,
        notes: String,
        dateIso: String?,
        location: String,
        audioFileNames: List<String>,
        sourceApp: String = "Voice Memo Import",
    ): Long = withContext(Dispatchers.IO) {
        val epoch = dateIso?.let { JournalImportParser.parseDateIsoToEpoch(it) } ?: System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = epoch }
        val entry = JournalEntry(
            createdAtEpochMs = epoch,
            updatedAtEpochMs = System.currentTimeMillis(),
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
            title = title.ifBlank { "Voice Memo" },
            body = notes,
            locationName = location,
            audioFiles = audioFileNames,
            tags = listOf("voice-memo"),
            sourceApp = sourceApp,
        )
        val id = dao.upsertEntry(entry.toEntity())
        JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        id
    }

    // -------------------------------------------------------------------------
    // Wellness & Streaks / Stats
    // -------------------------------------------------------------------------

    suspend fun logWellnessSession(type: String, durationSeconds: Int, notes: String = "") =
        withContext(Dispatchers.IO) {
            val now = Calendar.getInstance()
            val iso = dateIsoOf(now)
            dao.insertWellnessSession(
                WellnessSessionEntity(
                    completedAtEpochMs = now.timeInMillis,
                    dateIso = iso,
                    type = type,
                    durationSeconds = durationSeconds,
                    notes = notes,
                )
            )
        }

    suspend fun hasWellnessSessionToday(now: Calendar = Calendar.getInstance()): Boolean =
        withContext(Dispatchers.IO) {
            dao.countWellnessSessionsOnDate(dateIsoOf(now)) > 0
        }

    suspend fun getWellnessSecondsByDateIso(): Map<String, Int> = withContext(Dispatchers.IO) {
        val sessions = dao.getAllWellnessSessions()
        val byDate = HashMap<String, Int>()
        for (s in sessions) {
            if (s.dateIso.isNotBlank()) {
                byDate[s.dateIso] = (byDate[s.dateIso] ?: 0) + s.durationSeconds.coerceAtLeast(0)
            }
        }
        byDate
    }

    suspend fun getStats(): JournalStats = withContext(Dispatchers.IO) {
        val entries = dao.getAllEntriesDesc()
        val sessions = dao.getAllWellnessSessions()

        val uniqueDays = entries.map { e ->
            dayKey(e.year, e.month, e.dayOfMonth)
        }.toSet()

        val (currentStreak, longestStreak) = computeStreaks(uniqueDays)
        val totalMinutes = sessions.sumOf { it.durationSeconds } / 60
        val withPhotos = entries.count { it.photoPathsJson.length > 2 }
        val withAudio = entries.count { it.audioPathsJson.length > 2 }

        JournalStats(
            totalEntries = entries.size,
            currentStreakDays = currentStreak,
            longestStreakDays = longestStreak,
            totalMeditationMinutes = totalMinutes,
            entriesWithPhotos = withPhotos,
            entriesWithAudio = withAudio,
        )
    }

    // -------------------------------------------------------------------------
    // Pending Physical Journal Transcriptions (Batch Review Queue)
    // -------------------------------------------------------------------------

    suspend fun getAllPendingTranscriptions(): List<PendingTranscription> = withContext(Dispatchers.IO) {
        dao.getAllPendingTranscriptions().map { it.toModel() }
    }

    suspend fun getPendingTranscriptionById(id: Long): PendingTranscription? = withContext(Dispatchers.IO) {
        dao.getPendingTranscriptionById(id)?.toModel()
    }

    suspend fun savePendingTranscription(item: PendingTranscription): Long = withContext(Dispatchers.IO) {
        dao.upsertPendingTranscription(item.toEntity())
    }

    suspend fun confirmPendingTranscription(id: Long): Long? = withContext(Dispatchers.IO) {
        val entity = dao.getPendingTranscriptionById(id) ?: return@withContext null
        val item = entity.toModel()
        val settings = getSettings()
        val entryId = createPhysicalJournalEntry(
            title = item.title.ifBlank {
                item.transcribedText.lineSequence().firstOrNull { it.isNotBlank() }?.take(48).orEmpty()
                    .ifBlank { "Physical Journal Page" }
            },
            notes = item.transcribedText.trim(),
            dateIso = item.detectedDateIso.ifBlank { null },
            location = settings.defaultCity,
            photoFileNames = listOf(item.photoFileName),
        )
        dao.deletePendingTranscription(id)
        entryId
    }

    suspend fun confirmAllReadyTranscriptions(): Int = withContext(Dispatchers.IO) {
        val ready = dao.getAllPendingTranscriptions()
            .map { it.toModel() }
            .filter { it.status == PendingTranscriptionStatus.READY }
        val settings = getSettings()
        var confirmed = 0
        for (item in ready) {
            createPhysicalJournalEntry(
                title = item.title.ifBlank {
                    item.transcribedText.lineSequence().firstOrNull { it.isNotBlank() }?.take(48).orEmpty()
                        .ifBlank { "Physical Journal Page" }
                },
                notes = item.transcribedText.trim(),
                dateIso = item.detectedDateIso.ifBlank { null },
                location = settings.defaultCity,
                photoFileNames = listOf(item.photoFileName),
            )
            dao.deletePendingTranscription(item.id)
            confirmed++
        }
        confirmed
    }

    suspend fun discardPendingTranscription(id: Long) = withContext(Dispatchers.IO) {
        val existing = dao.getPendingTranscriptionById(id)
        dao.deletePendingTranscription(id)
        existing?.photoFileName?.takeIf { it.isNotBlank() }?.let { rel ->
            runCatching { File(photosDir, rel).delete() }
        }
    }

    // -------------------------------------------------------------------------
    // Mapping helpers
    // -------------------------------------------------------------------------

    private fun PendingTranscriptionEntity.toModel(): PendingTranscription = PendingTranscription(
        id = id,
        photoFileName = photoFileName,
        originalFileName = originalFileName,
        status = runCatching { PendingTranscriptionStatus.valueOf(status) }
            .getOrDefault(PendingTranscriptionStatus.QUEUED),
        detectedDateIso = detectedDateIso,
        title = title,
        transcribedText = transcribedText,
        errorMessage = errorMessage,
        createdAtEpochMs = createdAtEpochMs,
    )

    private fun PendingTranscription.toEntity(): PendingTranscriptionEntity = PendingTranscriptionEntity(
        id = id,
        photoFileName = photoFileName,
        originalFileName = originalFileName,
        status = status.name,
        detectedDateIso = detectedDateIso,
        title = title,
        transcribedText = transcribedText,
        errorMessage = errorMessage,
        createdAtEpochMs = createdAtEpochMs,
    )

    private fun JournalEntryEntity.toModel(): JournalEntry {
        val photos = runCatching {
            json.decodeFromString<List<String>>(photoPathsJson)
        }.getOrDefault(emptyList())
        val audios = runCatching {
            json.decodeFromString<List<String>>(audioPathsJson)
        }.getOrDefault(emptyList())
        return JournalEntry(
            id = id,
            externalId = externalId,
            createdAtEpochMs = createdAtEpochMs,
            updatedAtEpochMs = updatedAtEpochMs,
            year = year,
            month = month,
            dayOfMonth = dayOfMonth,
            title = title,
            body = body,
            promptUsed = promptUsed,
            mood = runCatching { JournalMood.valueOf(mood) }.getOrDefault(JournalMood.NONE),
            tags = tagsCsv.split(',').map { it.trim() }.filter { it.isNotBlank() },
            locationName = locationName,
            weatherSummary = weatherSummary,
            circumstances = circumstances,
            photoFiles = photos,
            audioFiles = audios,
            starred = starred,
            sourceApp = sourceApp,
        )
    }

    private fun JournalEntry.toEntity(): JournalEntryEntity = JournalEntryEntity(
        id = id,
        externalId = externalId,
        createdAtEpochMs = createdAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        year = year,
        month = month,
        dayOfMonth = dayOfMonth,
        title = title,
        body = body,
        promptUsed = promptUsed,
        mood = mood.name,
        tagsCsv = tags.joinToString(","),
        locationName = locationName,
        weatherSummary = weatherSummary,
        circumstances = circumstances,
        photoPathsJson = json.encodeToString(photoFiles),
        audioPathsJson = json.encodeToString(audioFiles),
        starred = starred,
        sourceApp = sourceApp,
    )

    companion object {
        const val DATABASE_NAME = "light_journal.db"
        private const val KEY_SETTINGS = "journal_settings_v1"

        @Volatile
        private var instance: JournalRepository? = null

        fun peekInstance(): JournalRepository? = instance

        fun open(lightContext: SealedLightContext): JournalRepository = getInstance(
            dbProvider = {
                lightContext.buildDatabase(
                    JournalDatabase::class.java,
                    DATABASE_NAME,
                ) {
                    addMigrations(
                        JournalDatabase.MIGRATION_1_2,
                        JournalDatabase.MIGRATION_2_3,
                    )
                }
            },
            filesDir = lightContext.filesDir,
        )

        fun getInstance(dbProvider: () -> JournalDatabase, filesDir: File): JournalRepository {
            return instance ?: synchronized(this) {
                instance ?: JournalRepository(dbProvider(), filesDir).also { instance = it }
            }
        }

        fun dateIsoOf(cal: Calendar = Calendar.getInstance()): String = String.format(
            Locale.US,
            "%04d-%02d-%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
        )

        internal fun dayKey(year: Int, month: Int, dayOfMonth: Int): Long {
            val cal = Calendar.getInstance().apply {
                set(Calendar.YEAR, year)
                set(Calendar.MONTH, month - 1)
                set(Calendar.DAY_OF_MONTH, dayOfMonth)
                set(Calendar.HOUR_OF_DAY, 12)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            return cal.timeInMillis / 86_400_000L
        }

        internal fun computeStreaks(uniqueDayKeys: Set<Long>, today: Calendar = Calendar.getInstance()): Pair<Int, Int> {
            if (uniqueDayKeys.isEmpty()) return 0 to 0
            val sorted = uniqueDayKeys.sorted()
            var longest = 1
            var run = 1
            for (i in 1 until sorted.size) {
                if (sorted[i] == sorted[i - 1] + 1L) {
                    run++
                    if (run > longest) longest = run
                } else {
                    run = 1
                }
            }

            val todayKey = dayKey(
                today.get(Calendar.YEAR),
                today.get(Calendar.MONTH) + 1,
                today.get(Calendar.DAY_OF_MONTH),
            )
            var current = 0
            var cursor = if (todayKey in uniqueDayKeys) todayKey else todayKey - 1L
            while (cursor in uniqueDayKeys) {
                current++
                cursor--
            }
            return current to longest
        }
    }
}

/**
 * Structured context-aware journal search query supporting temporal tokens
 * (months, weekdays, years, month+day, full dates, relative phrases) combined
 * with free-text matching across titles, body, tags, mood, location, weather,
 * circumstances, and prompts.
 */
data class ParsedJournalSearchQuery(
    val years: Set<Int> = emptySet(),
    val months: Set<Int> = emptySet(), // 1..12
    val daysOfMonth: Set<Int> = emptySet(), // 1..31
    val daysOfWeek: Set<Int> = emptySet(), // Calendar.SUNDAY..Calendar.SATURDAY
    val dateRangeKeys: LongRange? = null, // inclusive dayKey range for relative queries
    val textTerms: List<String> = emptyList(),
    val contextLabels: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = years.isEmpty() &&
            months.isEmpty() &&
            daysOfMonth.isEmpty() &&
            daysOfWeek.isEmpty() &&
            dateRangeKeys == null &&
            textTerms.isEmpty()

    fun matches(entry: JournalEntry): Boolean {
        if (years.isNotEmpty() && entry.year !in years) return false
        if (months.isNotEmpty() && entry.month !in months) return false
        if (daysOfMonth.isNotEmpty() && entry.dayOfMonth !in daysOfMonth) return false
        if (daysOfWeek.isNotEmpty()) {
            val cal = Calendar.getInstance().apply {
                set(Calendar.YEAR, entry.year)
                set(Calendar.MONTH, (entry.month - 1).coerceIn(0, 11))
                set(Calendar.DAY_OF_MONTH, entry.dayOfMonth.coerceIn(1, 31))
                set(Calendar.HOUR_OF_DAY, 12)
            }
            if (cal.get(Calendar.DAY_OF_WEEK) !in daysOfWeek) return false
        }
        if (dateRangeKeys != null) {
            val key = JournalRepository.dayKey(entry.year, entry.month, entry.dayOfMonth)
            if (key !in dateRangeKeys) return false
        }
        if (textTerms.isEmpty()) return true

        val haystack = buildString {
            append(entry.title).append(' ')
            append(entry.body).append(' ')
            append(entry.promptUsed).append(' ')
            append(entry.mood.label).append(' ')
            append(entry.tags.joinToString(" ")).append(' ')
            append(entry.locationName).append(' ')
            append(entry.weatherSummary).append(' ')
            append(entry.circumstances).append(' ')
            append(entry.sourceApp).append(' ')
            append(MONTH_FULL_NAMES.getOrElse(entry.month - 1) { "" }).append(' ')
            append(String.format(Locale.US, "%04d-%02d-%02d", entry.year, entry.month, entry.dayOfMonth))
        }.lowercase(Locale.US)

        return textTerms.all { term -> haystack.contains(term) }
    }
}

private val MONTH_FULL_NAMES = listOf(
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
)

private val MONTH_TOKEN_MAP = mapOf(
    "jan" to 1, "january" to 1,
    "feb" to 2, "february" to 2,
    "mar" to 3, "march" to 3,
    "apr" to 4, "april" to 4,
    "may" to 5,
    "jun" to 6, "june" to 6,
    "jul" to 7, "july" to 7,
    "aug" to 8, "august" to 8,
    "sep" to 9, "sept" to 9, "september" to 9,
    "oct" to 10, "october" to 10,
    "nov" to 11, "november" to 11,
    "dec" to 12, "december" to 12,
)

private val WEEKDAY_TOKEN_MAP = mapOf(
    "sun" to Calendar.SUNDAY, "sunday" to Calendar.SUNDAY, "sundays" to Calendar.SUNDAY,
    "mon" to Calendar.MONDAY, "monday" to Calendar.MONDAY, "mondays" to Calendar.MONDAY,
    "tue" to Calendar.TUESDAY, "tues" to Calendar.TUESDAY, "tuesday" to Calendar.TUESDAY, "tuesdays" to Calendar.TUESDAY,
    "wed" to Calendar.WEDNESDAY, "wednesday" to Calendar.WEDNESDAY, "wednesdays" to Calendar.WEDNESDAY,
    "thu" to Calendar.THURSDAY, "thur" to Calendar.THURSDAY, "thurs" to Calendar.THURSDAY, "thursday" to Calendar.THURSDAY, "thursdays" to Calendar.THURSDAY,
    "fri" to Calendar.FRIDAY, "friday" to Calendar.FRIDAY, "fridays" to Calendar.FRIDAY,
    "sat" to Calendar.SATURDAY, "saturday" to Calendar.SATURDAY, "saturdays" to Calendar.SATURDAY,
)

private val WEEKDAY_DISPLAY_MAP = mapOf(
    Calendar.SUNDAY to "Sunday",
    Calendar.MONDAY to "Monday",
    Calendar.TUESDAY to "Tuesday",
    Calendar.WEDNESDAY to "Wednesday",
    Calendar.THURSDAY to "Thursday",
    Calendar.FRIDAY to "Friday",
    Calendar.SATURDAY to "Saturday",
)

fun parseJournalSearchQuery(
    rawQuery: String,
    now: Calendar = Calendar.getInstance(),
): ParsedJournalSearchQuery {
    val trimmed = rawQuery.trim()
    if (trimmed.isEmpty()) return ParsedJournalSearchQuery()

    val years = mutableSetOf<Int>()
    val months = mutableSetOf<Int>()
    val daysOfMonth = mutableSetOf<Int>()
    val daysOfWeek = mutableSetOf<Int>()
    var dateRangeKeys: LongRange? = null
    val contextLabels = mutableListOf<String>()

    var working = trimmed.lowercase(Locale.US)

    val todayKey = JournalRepository.dayKey(
        now.get(Calendar.YEAR),
        now.get(Calendar.MONTH) + 1,
        now.get(Calendar.DAY_OF_MONTH),
    )

    // 1. Multi-word relative phrases first
    fun consumePhrase(regex: Regex, onMatch: () -> Unit) {
        if (regex.containsMatchIn(working)) {
            working = regex.replace(working, " ")
            onMatch()
        }
    }

    consumePhrase(Regex("""\bthis\s+week\b""")) {
        val dowOffset = (now.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY).coerceIn(0, 6).toLong()
        dateRangeKeys = (todayKey - dowOffset)..todayKey
        contextLabels += "This week"
    }
    consumePhrase(Regex("""\blast\s+week\b""")) {
        val dowOffset = (now.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY).coerceIn(0, 6).toLong()
        val endLastWeek = todayKey - dowOffset - 1L
        dateRangeKeys = (endLastWeek - 6L)..endLastWeek
        contextLabels += "Last week"
    }
    consumePhrase(Regex("""\bthis\s+month\b""")) {
        years += now.get(Calendar.YEAR)
        val m = now.get(Calendar.MONTH) + 1
        months += m
        contextLabels += "${MONTH_FULL_NAMES[m - 1]} ${now.get(Calendar.YEAR)}"
    }
    consumePhrase(Regex("""\blast\s+month\b""")) {
        val prev = (now.clone() as Calendar).apply { add(Calendar.MONTH, -1) }
        val y = prev.get(Calendar.YEAR)
        val m = prev.get(Calendar.MONTH) + 1
        years += y
        months += m
        contextLabels += "${MONTH_FULL_NAMES[m - 1]} $y"
    }
    consumePhrase(Regex("""\bthis\s+year\b""")) {
        val y = now.get(Calendar.YEAR)
        years += y
        contextLabels += y.toString()
    }
    consumePhrase(Regex("""\blast\s+year\b""")) {
        val y = now.get(Calendar.YEAR) - 1
        years += y
        contextLabels += y.toString()
    }

    // 2. Tokenize and parse structured dates, months, weekdays, years, and free-text terms
    val rawTokens = working.split(Regex("""\s+""")).filter { it.isNotBlank() }
    val consumed = BooleanArray(rawTokens.size)
    val textTerms = mutableListOf<String>()

    fun stripOrdinalDay(tok: String): Int? {
        val m = Regex("""^(\d{1,2})(?:st|nd|rd|th)?$""").matchEntire(tok) ?: return null
        return m.groupValues[1].toIntOrNull()?.takeIf { it in 1..31 }
    }

    for (i in rawTokens.indices) {
        if (consumed[i]) continue
        val clean = rawTokens[i].trim(',', '.', ';', ':')
        if (clean.isEmpty()) continue

        // Explicit #tag always treated as a tag/text term
        if (clean.startsWith("#") && clean.length > 1) {
            textTerms += clean.removePrefix("#")
            consumed[i] = true
            continue
        }

        // Single-word relative dates
        if (clean == "today") {
            dateRangeKeys = todayKey..todayKey
            contextLabels += "Today"
            consumed[i] = true
            continue
        }
        if (clean == "yesterday") {
            dateRangeKeys = (todayKey - 1L)..(todayKey - 1L)
            contextLabels += "Yesterday"
            consumed[i] = true
            continue
        }

        // Full ISO date YYYY-MM-DD or YYYY/MM/DD
        Regex("""^((?:19|20)\d{2})[-/](\d{1,2})[-/](\d{1,2})$""").matchEntire(clean)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            if (y != null && mo != null && d != null && mo in 1..12 && d in 1..31) {
                years += y
                months += mo
                daysOfMonth += d
                contextLabels += "${MONTH_FULL_NAMES[mo - 1]} $d, $y"
                consumed[i] = true
                return@let
            }
        }
        if (consumed[i]) continue

        // Year-Month YYYY-MM or YYYY/MM
        Regex("""^((?:19|20)\d{2})[-/](\d{1,2})$""").matchEntire(clean)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            if (y != null && mo != null && mo in 1..12) {
                years += y
                months += mo
                contextLabels += "${MONTH_FULL_NAMES[mo - 1]} $y"
                consumed[i] = true
                return@let
            }
        }
        if (consumed[i]) continue

        // US date M/D/YYYY or M/D/YY
        Regex("""^(\d{1,2})[-/](\d{1,2})[-/]((?:19|20)?\d{2})$""").matchEntire(clean)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull()
            val d = m.groupValues[2].toIntOrNull()
            val rawY = m.groupValues[3].toIntOrNull()
            val y = when {
                rawY == null -> null
                rawY in 1900..2099 -> rawY
                rawY in 0..49 -> 2000 + rawY
                rawY in 50..99 -> 1900 + rawY
                else -> null
            }
            if (y != null && mo != null && d != null && mo in 1..12 && d in 1..31) {
                years += y
                months += mo
                daysOfMonth += d
                contextLabels += "${MONTH_FULL_NAMES[mo - 1]} $d, $y"
                consumed[i] = true
                return@let
            }
        }
        if (consumed[i]) continue

        // Month/Day M/D or M-D (e.g. "12/24" -> Dec 24 across all years!)
        Regex("""^(\d{1,2})[-/](\d{1,2})$""").matchEntire(clean)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull()
            val d = m.groupValues[2].toIntOrNull()
            if (mo != null && d != null && mo in 1..12 && d in 1..31) {
                months += mo
                daysOfMonth += d
                contextLabels += "${MONTH_FULL_NAMES[mo - 1]} $d"
                consumed[i] = true
                return@let
            }
        }
        if (consumed[i]) continue

        // Month/Year M/YYYY
        Regex("""^(\d{1,2})[-/]((?:19|20)\d{2})$""").matchEntire(clean)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull()
            val y = m.groupValues[2].toIntOrNull()
            if (mo != null && y != null && mo in 1..12) {
                months += mo
                years += y
                contextLabels += "${MONTH_FULL_NAMES[mo - 1]} $y"
                consumed[i] = true
                return@let
            }
        }
        if (consumed[i]) continue

        // Month name (optionally paired with adjacent day number, e.g. "dec 24" or "december 24th")
        val monthNum = MONTH_TOKEN_MAP[clean]
        if (monthNum != null) {
            months += monthNum
            consumed[i] = true
            val nextClean = rawTokens.getOrNull(i + 1)?.trim(',', '.', ';', ':').orEmpty()
            val pairedDay = stripOrdinalDay(nextClean)
            if (pairedDay != null) {
                daysOfMonth += pairedDay
                consumed[i + 1] = true
                contextLabels += "${MONTH_FULL_NAMES[monthNum - 1]} $pairedDay"
            } else {
                contextLabels += MONTH_FULL_NAMES[monthNum - 1]
            }
            continue
        }

        // Day number followed by month name (e.g. "24 dec" or "24th december")
        val leadingDay = stripOrdinalDay(clean)
        if (leadingDay != null) {
            val nextClean = rawTokens.getOrNull(i + 1)?.trim(',', '.', ';', ':').orEmpty()
            val nextMonth = MONTH_TOKEN_MAP[nextClean]
            if (nextMonth != null) {
                months += nextMonth
                daysOfMonth += leadingDay
                consumed[i] = true
                consumed[i + 1] = true
                contextLabels += "${MONTH_FULL_NAMES[nextMonth - 1]} $leadingDay"
                continue
            }
        }

        // Weekday name (e.g. "sunday", "mon", "fridays")
        val dow = WEEKDAY_TOKEN_MAP[clean]
        if (dow != null) {
            daysOfWeek += dow
            consumed[i] = true
            WEEKDAY_DISPLAY_MAP[dow]?.let { contextLabels += it }
            continue
        }

        // Standalone 4-digit year (1990..2099)
        Regex("""^(19[89]\d|20\d{2})$""").matchEntire(clean)?.let { m ->
            val y = m.groupValues[1].toInt()
            years += y
            contextLabels += y.toString()
            consumed[i] = true
            return@let
        }
        if (consumed[i]) continue

        // Fallback: free-text search token
        textTerms += clean
        consumed[i] = true
    }

    return ParsedJournalSearchQuery(
        years = years,
        months = months,
        daysOfMonth = daysOfMonth,
        daysOfWeek = daysOfWeek,
        dateRangeKeys = dateRangeKeys,
        textTerms = textTerms,
        contextLabels = contextLabels.distinct(),
    )
}
