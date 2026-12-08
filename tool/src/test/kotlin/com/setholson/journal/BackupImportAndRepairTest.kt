package com.setholson.journal

import com.setholson.journal.data.JournalImportParser
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.JournalUsbSync
import com.setholson.journal.data.ParsedImportBatch
import com.setholson.journal.db.JournalDao
import com.setholson.journal.db.JournalEntryEntity
import com.setholson.journal.db.JournalSettingEntity
import com.setholson.journal.db.PendingTranscriptionEntity
import com.setholson.journal.db.WellnessSessionEntity
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.Calendar
import java.util.zip.ZipInputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeJournalDao : JournalDao {
    private var nextEntryId = 1L
    private var nextSessionId = 1L
    private var nextPendingId = 1L
    private val entries = linkedMapOf<Long, JournalEntryEntity>()
    private val sessions = mutableListOf<WellnessSessionEntity>()
    private val settings = mutableMapOf<String, String>()
    private val pending = linkedMapOf<Long, PendingTranscriptionEntity>()

    override suspend fun getAllEntriesDesc(): List<JournalEntryEntity> =
        entries.values.sortedByDescending { it.createdAtEpochMs }

    override suspend fun getEntryById(id: Long): JournalEntryEntity? = entries[id]

    override suspend fun getEntryByExternalId(externalId: String): JournalEntryEntity? =
        entries.values.firstOrNull { it.externalId == externalId && externalId.isNotEmpty() }

    override suspend fun getOnThisDayEntries(month: Int, dayOfMonth: Int, currentYear: Int): List<JournalEntryEntity> =
        entries.values.filter { it.month == month && it.dayOfMonth == dayOfMonth && it.year < currentYear }
            .sortedByDescending { it.createdAtEpochMs }

    override suspend fun getEntriesForDate(year: Int, month: Int, dayOfMonth: Int): List<JournalEntryEntity> =
        entries.values.filter { it.year == year && it.month == month && it.dayOfMonth == dayOfMonth }
            .sortedByDescending { it.createdAtEpochMs }

    override suspend fun getStarredEntries(): List<JournalEntryEntity> =
        entries.values.filter { it.starred }.sortedByDescending { it.createdAtEpochMs }

    override suspend fun getEntriesWithPhotos(): List<JournalEntryEntity> =
        entries.values.filter { it.photoPathsJson.length > 2 }.sortedByDescending { it.createdAtEpochMs }

    override suspend fun getEntriesWithAudio(): List<JournalEntryEntity> =
        entries.values.filter { it.audioPathsJson.length > 2 }.sortedByDescending { it.createdAtEpochMs }

    override suspend fun upsertEntry(entry: JournalEntryEntity): Long {
        val id = if (entry.id > 0L) entry.id else nextEntryId++
        entries[id] = entry.copy(id = id)
        return id
    }

    override suspend fun deleteEntry(id: Long) {
        entries.remove(id)
    }

    override suspend fun getAllWellnessSessions(): List<WellnessSessionEntity> = sessions.toList()

    override suspend fun countWellnessSessionsOnDate(dateIso: String): Int =
        sessions.count { it.dateIso == dateIso }

    override suspend fun insertWellnessSession(session: WellnessSessionEntity): Long {
        val id = nextSessionId++
        sessions += session.copy(id = id)
        return id
    }

    override suspend fun getSetting(key: String): String? = settings[key]

    override suspend fun putSetting(setting: JournalSettingEntity) {
        settings[setting.key] = setting.value
    }

    override suspend fun getAllPendingTranscriptions(): List<PendingTranscriptionEntity> =
        pending.values.sortedBy { it.createdAtEpochMs }

    override suspend fun getPendingTranscriptionById(id: Long): PendingTranscriptionEntity? = pending[id]

    override suspend fun upsertPendingTranscription(entity: PendingTranscriptionEntity): Long {
        val id = if (entity.id > 0L) entity.id else nextPendingId++
        pending[id] = entity.copy(id = id)
        return id
    }

    override suspend fun deletePendingTranscription(id: Long) {
        pending.remove(id)
    }
}

class BackupImportAndRepairTest {

    private fun epochFor(year: Int, month: Int, day: Int, hour: Int = 9, minute: Int = 30): Long =
        Calendar.getInstance().apply {
            set(year, month - 1, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun buildSampleBackupZip(root: File): Triple<File, ByteArray, ByteArray> {
        val srcPhotos = File(root, "src_photos").apply { mkdirs() }
        val srcAudio = File(root, "src_audio").apply { mkdirs() }
        val photoBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 4, 5, 6)
        val audioBytes = "FAKE-M4A-VOICE-MEMO-BYTES-0123456789".toByteArray()
        File(srcPhotos, "photo_1732600000_ab12cd.jpg").writeBytes(photoBytes)
        File(srcAudio, "memo_1732600000_ef3456.m4a").writeBytes(audioBytes)

        val entry1 = JournalEntry(
            id = 1L,
            externalId = "lj_entry_1",
            createdAtEpochMs = epochFor(2026, 11, 26, 8, 15),
            updatedAtEpochMs = epochFor(2026, 11, 26, 8, 15),
            year = 2026,
            month = 11,
            dayOfMonth = 26,
            title = "Morning Canyon Walk",
            body = "Crisp mountain air and bright golden leaves along the creek.",
            mood = JournalMood.GRATEFUL,
            tags = listOf("nature", "gratitude"),
            locationName = "Provo Canyon",
            photoFiles = listOf("photo_1732600000_ab12cd.jpg"),
            audioFiles = listOf("memo_1732600000_ef3456.m4a"),
            starred = true,
            sourceApp = "Light Journal",
        )
        val entry2 = JournalEntry(
            id = 2L,
            externalId = "lj_entry_2",
            createdAtEpochMs = epochFor(2026, 11, 27, 20, 45),
            updatedAtEpochMs = epochFor(2026, 11, 27, 20, 45),
            year = 2026,
            month = 11,
            dayOfMonth = 27,
            title = "Quiet Evening Reflection",
            body = "Grateful for dinner with family and an unhurried evening.",
            mood = JournalMood.PEACEFUL,
            tags = listOf("family"),
            locationName = "Home",
            sourceApp = "Light Journal",
        )

        val zipFile = File(root, "LightJournal-FullBackup-2026-11-27.zip")
        JournalImportParser.exportFullBackupZip(
            entries = listOf(entry1, entry2),
            photosDir = srcPhotos,
            audioDir = srcAudio,
            outputFile = zipFile,
        )
        return Triple(zipFile, photoBytes, audioBytes)
    }

    private fun unzipToFolder(zipFile: File, destDir: File) {
        ZipInputStream(zipFile.inputStream()).use { zis ->
            var ze = zis.nextEntry
            while (ze != null) {
                if (!ze.isDirectory) {
                    val out = File(destDir, ze.name)
                    out.parentFile?.mkdirs()
                    out.writeBytes(zis.readBytes())
                }
                zis.closeEntry()
                ze = zis.nextEntry
            }
        }
    }

    @Test
    fun usbImport_unzippedBackupFolderAllAtOnce_restoresCleanEntriesWithPlayableMediaAndZeroDuplicates() = runBlocking {
        val root = createTempDirectory("journal-usb-folder").toFile()
        try {
            val (zipFile, photoBytes, audioBytes) = buildSampleBackupZip(root)
            val appFiles = File(root, "app_files").apply { mkdirs() }
            val repo = JournalRepository(FakeJournalDao(), appFiles)

            // Simulate Safari auto-unzipping the backup .zip and user uploading the folder into Light Dash Import
            val dropFolder = File(JournalUsbSync.importDir(appFiles), "LightJournal-FullBackup-2026-11-27")
            unzipToFolder(zipFile, dropFolder)

            val summary = JournalUsbSync.processUsbImportFolder(repo)
            assertEquals(2, summary.entriesImported)
            assertEquals(0, summary.photosQueuedForOcr)

            val entries = repo.getAllEntries()
            assertEquals(2, entries.size, "Must have exact 2 real entries (no README, no giant Journal.md, no duplicates, no voice stubs)")
            assertFalse(entries.any { it.title.contains("Light Journal Export") })
            assertFalse(entries.any { it.title.contains("Complete Backup Archive") })
            assertFalse(entries.any { it.sourceApp.contains("Voice Memo") })

            val walk = entries.first { it.title == "Morning Canyon Walk" }
            assertEquals(1, walk.photoFiles.size)
            assertEquals(1, walk.audioFiles.size)
            assertTrue(repo.getPhotoFile(walk.photoFiles.single()).readBytes().contentEquals(photoBytes))
            assertTrue(repo.getAudioFile(walk.audioFiles.single()).readBytes().contentEquals(audioBytes))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun usbImport_unzippedBackupUploadedOneFileAtATime_inEitherOrder_producesCleanEntriesAndLinkedAudio() = runBlocking {
        val root = createTempDirectory("journal-usb-piecemeal").toFile()
        try {
            val (zipFile, photoBytes, audioBytes) = buildSampleBackupZip(root)
            val extracted = File(root, "extracted").apply { mkdirs() }
            unzipToFolder(zipFile, extracted)
            val allExtractedFiles = extracted.walkTopDown().filter { it.isFile }.toList()

            // Order 1: README -> Journal.md -> entries/*.md -> JSON -> audio -> photos
            val order1 = allExtractedFiles.sortedBy { f ->
                val rel = f.relativeTo(extracted).path.replace('\\', '/')
                when {
                    rel.endsWith("README.txt") -> 0
                    rel == "Journal.md" -> 1
                    rel.startsWith("entries/") -> 2
                    rel.endsWith(".json") -> 3
                    rel.startsWith("audio/") -> 4
                    else -> 5
                }
            }
            // Order 2: audio -> photos -> JSON -> Journal.md -> entries/*.md -> README
            val order2 = order1.reversed()

            for ((idx, orderedFiles) in listOf(order1, order2).withIndex()) {
                val appFiles = File(root, "app_files_$idx").apply { mkdirs() }
                val repo = JournalRepository(FakeJournalDao(), appFiles)
                val importDir = JournalUsbSync.importDir(appFiles)

                for (src in orderedFiles) {
                    val rel = src.relativeTo(extracted).path
                    val dst = File(importDir, rel)
                    dst.parentFile?.mkdirs()
                    src.copyTo(dst, overwrite = true)
                    // Simulate Light Dash firing onToolManagerDataUpdate() after EACH file upload!
                    JournalUsbSync.processUsbImportFolder(repo)
                }

                val entries = repo.getAllEntries()
                assertEquals(2, entries.size, "Order #$idx must produce exact 2 entries without duplicates")
                val walk = entries.first { it.title == "Morning Canyon Walk" }
                assertEquals(1, walk.audioFiles.size, "Order #$idx must keep voice memo linked")
                assertTrue(
                    repo.getAudioFile(walk.audioFiles.single()).readBytes().contentEquals(audioBytes),
                    "Order #$idx voice memo must exist on disk with valid audio bytes",
                )
                assertEquals(1, walk.photoFiles.size, "Order #$idx must keep photo linked")
                assertTrue(
                    repo.getPhotoFile(walk.photoFiles.single()).readBytes().contentEquals(photoBytes),
                    "Order #$idx photo must exist on disk with valid photo bytes",
                )
                assertEquals(0, repo.getAllPendingTranscriptions().size, "Backup photos must NOT be queued for OCR")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun repairAndCleanImportedJournal_healsGiantEntryReadmeDuplicatesYamlAndUnlinkedVoiceMemos() = runBlocking {
        val root = createTempDirectory("journal-repair-test").toFile()
        try {
            val (zipFile, _, audioBytes) = buildSampleBackupZip(root)
            val extracted = File(root, "extracted").apply { mkdirs() }
            unzipToFolder(zipFile, extracted)

            val appFiles = File(root, "app_files").apply { mkdirs() }
            val dao = FakeJournalDao()
            val repo = JournalRepository(dao, appFiles)

            // Reproduce the EXACT broken state caused by v1.8.0 importing an unzipped backup folder:
            // 1. JSON imported with missing/unlinked audio filename (audio file NOT in audioDir under that name)
            val jsonRaw = File(extracted, "LightJournal-Backup.json").readText()
            val jsonBatch = JournalImportParser.parseDayOneJson(jsonRaw)
            val jsonEntries = jsonBatch.entries
            for (e in jsonEntries) {
                repo.saveEntry(e)
            }
            // Verify the audio link is currently broken (unplayable!)
            val brokenWalk = repo.getAllEntries().first { it.title == "Morning Canyon Walk" }
            assertFalse(repo.getAudioFile(brokenWalk.audioFiles.single()).isFile, "Precondition: audio link is missing before repair")

            // 2. Giant Journal.md imported as one single monolithic entry (old splitTitleAndBody output)
            val journalMdRaw = File(extracted, "Journal.md").readText()
            val giantBody = journalMdRaw.removePrefix("# Light Journal Export").trim()
            repo.saveEntry(
                JournalEntry(
                    externalId = "note_giant_1",
                    createdAtEpochMs = epochFor(2026, 11, 28, 10, 0),
                    updatedAtEpochMs = epochFor(2026, 11, 28, 10, 0),
                    year = 2026,
                    month = 11,
                    dayOfMonth = 28,
                    title = "Light Journal Export",
                    body = giantBody,
                    sourceApp = "Notes Import",
                ),
            )

            // 3. README.txt imported as a junk entry
            val readmeRaw = File(extracted, "README.txt").readText()
            repo.saveEntry(
                JournalEntry(
                    externalId = "note_readme_1",
                    createdAtEpochMs = epochFor(2026, 11, 28, 10, 1),
                    updatedAtEpochMs = epochFor(2026, 11, 28, 10, 1),
                    year = 2026,
                    month = 11,
                    dayOfMonth = 28,
                    title = "Light Journal — Complete Backup Archive",
                    body = readmeRaw,
                    sourceApp = "Notes Import",
                ),
            )

            // 4. Duplicate YAML entries/*.md imported with raw frontmatter in body
            val entryMdFiles = File(extracted, "entries").listFiles().orEmpty()
            assertTrue(entryMdFiles.size == 2)
            for (mdFile in entryMdFiles) {
                val rawMd = mdFile.readText()
                val epoch = JournalImportParser.extractDateFromText(mdFile.name)!!
                val cal = Calendar.getInstance().apply { timeInMillis = epoch }
                repo.saveEntry(
                    JournalEntry(
                        externalId = "note_dup_${mdFile.name}",
                        createdAtEpochMs = epoch,
                        updatedAtEpochMs = epoch,
                        year = cal.get(Calendar.YEAR),
                        month = cal.get(Calendar.MONTH) + 1,
                        dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
                        title = mdFile.nameWithoutExtension.replace('_', ' ').replace('-', ' '),
                        body = rawMd,
                        sourceApp = "Notes Import",
                    ),
                )
            }

            // 5. Real audio file saved under a new random name on an unlinked standalone "Voice Memo Import" entry!
            val extractedAudioFile = File(extracted, "audio").listFiles()!!.single()
            val savedRandomMemo = repo.saveAudioBytes(extractedAudioFile.readBytes(), "m4a")
            val standaloneStub = JournalImportParser.parseStandaloneAudioEntry(extractedAudioFile.name, savedRandomMemo)
            repo.saveEntry(standaloneStub)

            // Confirm the DB is currently a total mess (7 entries instead of 2!)
            assertEquals(7, repo.getAllEntries().size)

            // Run 1-tap Clean Up & Repair!
            val report = repo.repairAndCleanImportedJournal()
            assertEquals(1, report.giantEntriesRemoved)
            assertEquals(1, report.readmeEntriesRemoved)
            assertEquals(1, report.voiceMemosRelinked)
            assertEquals(2, report.frontmatterCleaned)
            assertEquals(2, report.duplicatesMerged)
            assertEquals(0, report.brokenAudioRemaining)
            assertEquals(2, report.finalEntryCount)

            val repairedEntries = repo.getAllEntries()
            assertEquals(2, repairedEntries.size)
            val fixedWalk = repairedEntries.first { it.title == "Morning Canyon Walk" }
            assertEquals("Crisp mountain air and bright golden leaves along the creek.", fixedWalk.body)
            assertEquals(1, fixedWalk.audioFiles.size)
            val playableFile = repo.getAudioFile(fixedWalk.audioFiles.single())
            assertTrue(playableFile.isFile, "Relinked voice memo must exist on disk and be playable!")
            assertTrue(playableFile.readBytes().contentEquals(audioBytes))

            val fixedEvening = repairedEntries.first { it.title == "Quiet Evening Reflection" }
            assertEquals("Grateful for dinner with family and an unhurried evening.", fixedEvening.body)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun reuploadingBackupZip_healsMissingAudioLinksWithoutDuplicatingEntries() = runBlocking {
        val root = createTempDirectory("journal-reupload-heal").toFile()
        try {
            val (zipFile, _, audioBytes) = buildSampleBackupZip(root)
            val extracted = File(root, "extracted").apply { mkdirs() }
            unzipToFolder(zipFile, extracted)

            val appFiles = File(root, "app_files").apply { mkdirs() }
            val repo = JournalRepository(FakeJournalDao(), appFiles)

            // First import JSON only -> entries exist, but audio file is missing on disk
            val jsonBatch = JournalImportParser.parseDayOneJson(File(extracted, "LightJournal-Backup.json").readText())
            repo.importBatch(jsonBatch)
            val before = repo.getAllEntries().first { it.title == "Morning Canyon Walk" }
            assertFalse(repo.getAudioFile(before.audioFiles.single()).isFile)

            // Now re-upload the complete .zip backup!
            val zipBatch = JournalImportParser.parseZipExport(
                zipBytes = zipFile.readBytes(),
                photosDir = repo.photosDir,
                audioDir = repo.audioDir,
            )
            val report = repo.importBatch(zipBatch)
            assertEquals(0, report.entriesImported)
            assertTrue(report.audioImported >= 1 || report.entriesRepaired >= 1, "Must restore missing audio file")

            val afterEntries = repo.getAllEntries()
            assertEquals(2, afterEntries.size, "Must NOT duplicate any entries")
            val after = afterEntries.first { it.title == "Morning Canyon Walk" }
            assertTrue(repo.getAudioFile(after.audioFiles.single()).readBytes().contentEquals(audioBytes))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun parseCombinedJournalMarkdown_splitsIntoIndividualProperlyTitledEntries() {
        val combined = """
            # Light Journal Export

            ## Thursday, November 26, 2026 at 8:15 AM
            ### Morning Canyon Walk
            *Provo Canyon • Mood: Grateful • Starred*

            Crisp mountain air and bright golden leaves.

            Tags: #nature, #gratitude

            ---

            ## Friday, November 27, 2026 at 8:45 PM
            ### Quiet Evening Reflection
            *Home • Mood: Peaceful*

            Grateful for dinner with family.

            ---
        """.trimIndent()

        assertTrue(JournalImportParser.isCombinedJournalExportMarkdown(combined))
        val split = JournalImportParser.parseCombinedJournalMarkdown(combined)
        assertEquals(2, split.size)
        assertEquals("Morning Canyon Walk", split[0].title)
        assertEquals("Crisp mountain air and bright golden leaves.", split[0].body)
        assertEquals(JournalMood.GRATEFUL, split[0].mood)
        assertTrue(split[0].starred)
        assertEquals(listOf("nature", "gratitude"), split[0].tags)

        assertEquals("Quiet Evening Reflection", split[1].title)
        assertEquals("Grateful for dinner with family.", split[1].body)
        assertEquals(JournalMood.PEACEFUL, split[1].mood)
    }

    @Test
    fun parseNoteFile_stripsYamlFrontmatterAndRestoresTitleAndMetadata() {
        val yamlNote = """
            ---
            date: 2026-11-26
            time: "08:15"
            title: "Morning Canyon Walk"
            mood: "Grateful"
            location: "Provo Canyon"
            starred: true
            tags: ["nature", "gratitude"]
            audio: ["../audio/2026-11-26_01_ef3456.m4a"]
            source: "Light Journal"
            ---

            # Morning Canyon Walk

            *Thursday, November 26, 2026 at 8:15 AM*

            Crisp mountain air and bright golden leaves.

            ## Voice Memos
            - [Voice Memo 1](../audio/2026-11-26_01_ef3456.m4a)
        """.trimIndent()

        val entry = JournalImportParser.parseNoteFile("2026-11-26_morning-canyon-walk.md", yamlNote)
        assertEquals("Morning Canyon Walk", entry.title)
        assertEquals("Crisp mountain air and bright golden leaves.", entry.body)
        assertEquals(2026, entry.year)
        assertEquals(11, entry.month)
        assertEquals(26, entry.dayOfMonth)
        assertEquals(JournalMood.GRATEFUL, entry.mood)
        assertEquals("Provo Canyon", entry.locationName)
        assertTrue(entry.starred)
        assertEquals(listOf("nature", "gratitude"), entry.tags)
        assertEquals(listOf("2026-11-26_01_ef3456.m4a"), entry.audioFiles)
    }
}
