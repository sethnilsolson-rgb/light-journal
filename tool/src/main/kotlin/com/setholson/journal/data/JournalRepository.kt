package com.setholson.journal.data

import com.setholson.journal.db.JournalDatabase
import com.setholson.journal.db.JournalEntryEntity
import com.setholson.journal.db.JournalSettingEntity
import com.setholson.journal.db.PendingTranscriptionEntity
import com.setholson.journal.db.WellnessSessionEntity
import com.setholson.journal.model.ImportReport
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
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

class JournalRepository(
    private val database: JournalDatabase,
    private val filesDir: File,
) {
    private val json = Json { ignoreUnknownKeys = true }

    val rootFilesDir: File
        get() = filesDir

    val photosDir: File
        get() = File(filesDir, "journal_photos").apply { if (!exists()) mkdirs() }

    val audioDir: File
        get() = File(filesDir, "journal_audio").apply { if (!exists()) mkdirs() }

    suspend fun getBackupSummary(): BackupSummary = withContext(Dispatchers.IO) {
        val entries = database.journalDao().getAllEntriesDesc()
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
        val raw = database.journalDao().getSetting(KEY_SETTINGS) ?: return@withContext JournalSettings()
        runCatching { json.decodeFromString<JournalSettings>(raw) }.getOrDefault(JournalSettings())
    }

    suspend fun saveSettings(settings: JournalSettings) = withContext(Dispatchers.IO) {
        database.journalDao().putSetting(
            JournalSettingEntity(KEY_SETTINGS, json.encodeToString(settings))
        )
    }

    // -------------------------------------------------------------------------
    // Entries CRUD & Queries
    // -------------------------------------------------------------------------

    suspend fun getAllEntries(): List<JournalEntry> = withContext(Dispatchers.IO) {
        database.journalDao().getAllEntriesDesc().map { it.toModel() }
    }

    suspend fun getEntryById(id: Long): JournalEntry? = withContext(Dispatchers.IO) {
        database.journalDao().getEntryById(id)?.toModel()
    }

    suspend fun getEntryByExternalId(externalId: String): JournalEntry? = withContext(Dispatchers.IO) {
        if (externalId.isBlank()) return@withContext null
        database.journalDao().getEntryByExternalId(externalId)?.toModel()
    }

    suspend fun getOnThisDayEntries(now: Calendar = Calendar.getInstance()): List<JournalEntry> =
        withContext(Dispatchers.IO) {
            val year = now.get(Calendar.YEAR)
            val month = now.get(Calendar.MONTH) + 1
            val day = now.get(Calendar.DAY_OF_MONTH)
            database.journalDao().getOnThisDayEntries(month, day, year).map { it.toModel() }
        }

    suspend fun hasEntryToday(now: Calendar = Calendar.getInstance()): Boolean =
        withContext(Dispatchers.IO) {
            val year = now.get(Calendar.YEAR)
            val month = now.get(Calendar.MONTH) + 1
            val day = now.get(Calendar.DAY_OF_MONTH)
            database.journalDao().getEntriesForDate(year, month, day).isNotEmpty()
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
            onlyStarred -> database.journalDao().getStarredEntries().map { it.toModel() }
            onlyPhotos -> database.journalDao().getEntriesWithPhotos().map { it.toModel() }
            onlyAudio -> database.journalDao().getEntriesWithAudio().map { it.toModel() }
            else -> database.journalDao().getAllEntriesDesc().map { it.toModel() }
        }
        val q = query.trim().lowercase(Locale.US)
        if (q.isBlank()) return@withContext base
        val terms = q.split(Regex("\\s+")).filter { it.isNotBlank() }
        base.filter { entry ->
            val haystack = buildString {
                append(entry.title).append(' ')
                append(entry.body).append(' ')
                append(entry.promptUsed).append(' ')
                append(entry.mood.label).append(' ')
                append(entry.tags.joinToString(" ")).append(' ')
                append(entry.locationName).append(' ')
                append(entry.weatherSummary).append(' ')
                append(entry.circumstances).append(' ')
                append(entry.sourceApp)
            }.lowercase(Locale.US)
            terms.all { haystack.contains(it) }
        }
    }

    suspend fun saveEntry(entry: JournalEntry): Long = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = entry.createdAtEpochMs }
        val normalized = entry.copy(
            updatedAtEpochMs = now,
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
        )
        val id = database.journalDao().upsertEntry(normalized.toEntity())
        JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        id
    }

    suspend fun upsertSyncedEntry(entry: JournalEntry): Long = withContext(Dispatchers.IO) {
        val cal = Calendar.getInstance().apply { timeInMillis = entry.createdAtEpochMs }
        val normalized = entry.copy(
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
        )
        val id = database.journalDao().upsertEntry(normalized.toEntity())
        JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        id
    }

    suspend fun toggleStar(entryId: Long): JournalEntry? = withContext(Dispatchers.IO) {
        val existing = database.journalDao().getEntryById(entryId) ?: return@withContext null
        val updated = existing.copy(starred = !existing.starred, updatedAtEpochMs = System.currentTimeMillis())
        database.journalDao().upsertEntry(updated)
        JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        updated.toModel()
    }

    suspend fun deleteEntry(entryId: Long) = withContext(Dispatchers.IO) {
        val existing = database.journalDao().getEntryById(entryId)?.toModel()
        database.journalDao().deleteEntry(entryId)
        existing?.photoFiles?.forEach { rel ->
            runCatching { File(photosDir, rel).delete() }
        }
        existing?.audioFiles?.forEach { rel ->
            runCatching { File(audioDir, rel).delete() }
        }
        JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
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

    fun getPhotoFile(relativeName: String): File = File(photosDir, relativeName)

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

    fun getAudioFile(relativeName: String): File = File(audioDir, relativeName)

    // -------------------------------------------------------------------------
    // Imports (Day One JSON/ZIP, Notes MD/TXT, Voice Memos, Physical Journal Photos)
    // -------------------------------------------------------------------------

    suspend fun importBatch(batch: ParsedImportBatch): ImportReport = withContext(Dispatchers.IO) {
        var imported = 0
        var skipped = 0
        for (entry in batch.entries) {
            val extId = entry.externalId
            if (extId.isNotBlank() && database.journalDao().getEntryByExternalId(extId) != null) {
                skipped++
                continue
            }
            database.journalDao().upsertEntry(entry.toEntity())
            imported++
        }
        if (imported > 0) {
            JournalUsbSync.syncSharedBackupMirror(this@JournalRepository)
        }
        ImportReport(
            entriesImported = imported,
            photosImported = batch.extractedPhotoCount,
            skippedDuplicates = skipped,
            sourceLabel = batch.sourceLabel,
            audioImported = batch.extractedAudioCount,
        )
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
        val id = database.journalDao().upsertEntry(entry.toEntity())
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
        val id = database.journalDao().upsertEntry(entry.toEntity())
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
            database.journalDao().insertWellnessSession(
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
            database.journalDao().countWellnessSessionsOnDate(dateIsoOf(now)) > 0
        }

    suspend fun getStats(): JournalStats = withContext(Dispatchers.IO) {
        val entries = database.journalDao().getAllEntriesDesc()
        val sessions = database.journalDao().getAllWellnessSessions()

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
        database.journalDao().getAllPendingTranscriptions().map { it.toModel() }
    }

    suspend fun getPendingTranscriptionById(id: Long): PendingTranscription? = withContext(Dispatchers.IO) {
        database.journalDao().getPendingTranscriptionById(id)?.toModel()
    }

    suspend fun savePendingTranscription(item: PendingTranscription): Long = withContext(Dispatchers.IO) {
        database.journalDao().upsertPendingTranscription(item.toEntity())
    }

    suspend fun confirmPendingTranscription(id: Long): Long? = withContext(Dispatchers.IO) {
        val entity = database.journalDao().getPendingTranscriptionById(id) ?: return@withContext null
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
        database.journalDao().deletePendingTranscription(id)
        entryId
    }

    suspend fun confirmAllReadyTranscriptions(): Int = withContext(Dispatchers.IO) {
        val ready = database.journalDao().getAllPendingTranscriptions()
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
            database.journalDao().deletePendingTranscription(item.id)
            confirmed++
        }
        confirmed
    }

    suspend fun discardPendingTranscription(id: Long) = withContext(Dispatchers.IO) {
        val existing = database.journalDao().getPendingTranscriptionById(id)
        database.journalDao().deletePendingTranscription(id)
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
