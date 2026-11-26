package com.setholson.journal

import com.setholson.journal.data.JournalImportParser
import com.setholson.journal.data.JournalPrompts
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.WeatherContextService
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.setholson.journal.ui.formatTime12h
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class JournalTest {

    @Test
    fun parseDayOneJson_extractsMetadataAndStripsMomentMarker() {
        val sampleJson = """
            {
              "entries": [
                {
                  "uuid": "ABC-123",
                  "creationDate": "2024-11-22T15:30:00Z",
                  "text": "# Morning Hike\n\n![](dayone-moment://PHOTO1)\nCrisp air on the trail today.",
                  "starred": true,
                  "tags": ["outdoors", "gratitude"],
                  "location": {
                    "placeName": "Rock Canyon",
                    "localityName": "Provo",
                    "administrativeArea": "UT",
                    "country": "United States"
                  },
                  "weather": {
                    "conditionsDescription": "Partly Cloudy",
                    "temperatureCelsius": 10.0
                  },
                  "photos": [
                    { "identifier": "PHOTO1", "md5": "deadbeef", "type": "jpeg" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val batch = JournalImportParser.parseDayOneJson(
            rawJson = sampleJson,
            availablePhotoMap = mapOf("deadbeef" to "imp_photo1.jpg"),
            useCelsius = false,
        )

        assertEquals(1, batch.entries.size)
        val entry = batch.entries.first()
        assertEquals("dayone_ABC-123", entry.externalId)
        assertEquals("Morning Hike", entry.title)
        assertEquals("Crisp air on the trail today.", entry.body)
        assertEquals(2024, entry.year)
        assertEquals(11, entry.month)
        assertEquals(22, entry.dayOfMonth)
        assertTrue(entry.starred)
        assertEquals(listOf("outdoors", "gratitude"), entry.tags)
        assertEquals("Rock Canyon, Provo, UT, United States", entry.locationName)
        assertEquals("50°F Partly Cloudy", entry.weatherSummary)
        assertEquals(listOf("imp_photo1.jpg"), entry.photoFiles)
    }

    @Test
    fun parseZipExport_extractsPhotosAndLinksToEntry() {
        val tempDir = Files.createTempDirectory("journal_zip_test").toFile()
        try {
            val zipOut = ByteArrayOutputStream()
            ZipOutputStream(zipOut).use { zos ->
                zos.putNextEntry(ZipEntry("photos/deadbeef.jpg"))
                zos.write(byteArrayOf(1, 2, 3, 4))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("Journal.json"))
                zos.write(
                    """
                    {
                      "entries": [
                        {
                          "uuid": "ZIP-1",
                          "creationDate": "2023-05-10T12:00:00Z",
                          "text": "Scanned notebook page",
                          "photos": [{ "identifier": "ID1", "md5": "deadbeef", "type": "jpeg" }]
                        }
                      ]
                    }
                    """.trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()
            }

            val batch = JournalImportParser.parseZipExport(zipOut.toByteArray(), tempDir)
            assertEquals(1, batch.entries.size)
            assertEquals(1, batch.extractedPhotoCount)
            assertEquals(1, batch.entries.first().photoFiles.size)
            assertTrue(tempDir.listFiles()?.isNotEmpty() == true)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun parseNoteFile_detectsDateFromFilename() {
        val entry = JournalImportParser.parseNoteFile(
            fileName = "2025-03-14-quiet-evening.md",
            rawText = "# Quiet Evening\n\nRead two chapters before bed.",
        )
        assertEquals(2025, entry.year)
        assertEquals(3, entry.month)
        assertEquals(14, entry.dayOfMonth)
        assertEquals("Quiet Evening", entry.title)
        assertEquals("Read two chapters before bed.", entry.body)
    }

    @Test
    fun backupExportAndReimport_roundTripsCleanly() {
        val original = JournalEntry(
            id = 7L,
            externalId = "lj_7",
            createdAtEpochMs = JournalImportParser.parseDateIsoToEpoch("2025-08-01")!!,
            updatedAtEpochMs = JournalImportParser.parseDateIsoToEpoch("2025-08-01")!!,
            year = 2025,
            month = 8,
            dayOfMonth = 1,
            title = "August Reflection",
            body = "Grateful for peaceful mornings.",
            mood = JournalMood.GRATEFUL,
            tags = listOf("morning", "peace"),
            locationName = "Salt Lake City, UT",
            weatherSummary = "72°F Clear",
            circumstances = "Quiet Morning, Home",
            starred = true,
        )

        val backupJson = JournalImportParser.exportBackupJson(listOf(original))
        val reimported = JournalImportParser.parseDayOneJson(backupJson)
        assertEquals(1, reimported.entries.size)
        val restored = reimported.entries.first()
        assertEquals(original.title, restored.title)
        assertEquals(original.body, restored.body)
        assertEquals(original.mood, restored.mood)
        assertEquals(original.locationName, restored.locationName)
        assertEquals(original.weatherSummary, restored.weatherSummary)
        assertEquals(original.circumstances, restored.circumstances)
        assertTrue(restored.starred)
    }

    @Test
    fun computeStreaks_calculatesCurrentAndLongest() {
        val today = Calendar.getInstance().apply {
            set(Calendar.YEAR, 2026)
            set(Calendar.MONTH, Calendar.NOVEMBER)
            set(Calendar.DAY_OF_MONTH, 22)
        }
        val keys = setOf(
            JournalRepository.dayKey(2026, 11, 10),
            JournalRepository.dayKey(2026, 11, 11),
            JournalRepository.dayKey(2026, 11, 12),
            JournalRepository.dayKey(2026, 11, 13),
            JournalRepository.dayKey(2026, 11, 20),
            JournalRepository.dayKey(2026, 11, 21),
            JournalRepository.dayKey(2026, 11, 22),
        )
        val (current, longest) = JournalRepository.computeStreaks(keys, today)
        assertEquals(3, current)
        assertEquals(4, longest)
    }

    @Test
    fun promptsWeatherAndTimeFormatting_workReliably() {
        val p1 = JournalPrompts.promptForDate(2026, 11, 22)
        val p2 = JournalPrompts.promptForDate(2026, 11, 22)
        assertEquals(p1, p2)
        assertEquals("Partly Cloudy", WeatherContextService.describeWmoCode(2))
        assertEquals("8:30 PM", formatTime12h(20, 30))
        assertEquals("7:05 AM", formatTime12h(7, 5))
    }

    @Test
    fun evaluateDueReminders_handlesExactTimeDozeDelayGraceWindowAndDedup() {
        val settings = com.setholson.journal.model.JournalSettings(
            journalReminderEnabled = true,
            journalReminderHour = 20,
            journalReminderMinute = 30,
            meditationReminderEnabled = true,
            meditationReminderHour = 7,
            meditationReminderMinute = 30,
        )

        // Before 7:30 AM (7:15 AM = 435): nothing due
        val early = com.setholson.journal.data.evaluateDueReminders(settings, 7 * 60 + 15, "2026-11-22")
        assertEquals(false, early.anyDue)

        // 7:45 AM (15m after due, e.g., Doze delay): meditation due, journal not due
        val morning = com.setholson.journal.data.evaluateDueReminders(settings, 7 * 60 + 45, "2026-11-22")
        assertEquals(false, morning.journalDue)
        assertEquals(true, morning.meditationDue)
        assertEquals("2026-11-22", morning.updatedSettings.lastMeditationReminderDate)

        // 8:00 AM same day after already delivered: should NOT fire again
        val morningRepeat = com.setholson.journal.data.evaluateDueReminders(
            morning.updatedSettings,
            8 * 60,
            "2026-11-22",
        )
        assertEquals(false, morningRepeat.anyDue)

        // 1:00 PM (> 3 hours after 7:30 AM, fresh settings): outside grace window so no false fire
        val tooLate = com.setholson.journal.data.evaluateDueReminders(settings, 13 * 60, "2026-11-22")
        assertEquals(false, tooLate.anyDue)

        // 8:30 PM: journal reminder due
        val evening = com.setholson.journal.data.evaluateDueReminders(
            morning.updatedSettings,
            20 * 60 + 30,
            "2026-11-22",
        )
        assertEquals(true, evening.journalDue)
        assertEquals(false, evening.meditationDue)
        assertEquals("2026-11-22", evening.updatedSettings.lastJournalReminderDate)

        // Both set to same time -> both due together
        val bothSameTime = settings.copy(
            meditationReminderHour = 20,
            meditationReminderMinute = 30,
        )
        val combined = com.setholson.journal.data.evaluateDueReminders(bothSameTime, 20 * 60 + 35, "2026-11-22")
        assertEquals(true, combined.journalDue)
        assertEquals(true, combined.meditationDue)
    }

    @Test
    fun wellnessAudioSynth_generatesValidSilenceAndChimeWavs() {
        val tempDir = Files.createTempDirectory("wellness_audio_test").toFile()
        try {
            val silence = com.setholson.journal.data.WellnessAudioSynth.ensureSilenceWav(
                filesDir = tempDir,
                durationSec = 3,
                fileName = "silence_3s.wav",
            )
            assertTrue(silence.exists())
            // 44-byte WAV header + 3s * 8000 samples/sec * 1 byte
            assertEquals(44L + 24_000L, silence.length())
            val silenceBytes = silence.readBytes()
            assertEquals("RIFF", String(silenceBytes, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(silenceBytes, 8, 4, Charsets.US_ASCII))
            // Unsigned 8-bit silence is 0x80
            assertEquals(0x80.toByte(), silenceBytes[44])
            assertEquals(0x80.toByte(), silenceBytes[silenceBytes.lastIndex])

            val chime = com.setholson.journal.data.WellnessAudioSynth.ensureMeditationChimeWav(tempDir)
            assertTrue(chime.exists())
            // 44-byte WAV header + 6s * 22050 samples/sec * 2 bytes
            assertEquals(44L + 6L * 22_050L * 2L, chime.length())
            val chimeBytes = chime.readBytes()
            assertEquals("RIFF", String(chimeBytes, 0, 4, Charsets.US_ASCII))
            // Verify chime actually contains non-zero audio energy
            val hasSignal = (44 until 44 + 4000).any { chimeBytes[it] != 0.toByte() }
            assertTrue(hasSignal)

            val alarm30s = com.setholson.journal.data.WellnessAudioSynth.ensureReminderAlarm30sWav(tempDir)
            assertTrue(alarm30s.exists())
            assertEquals(44L + 30L * 22_050L * 2L, alarm30s.length())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun voiceMemoImportAndBackupRoundTrip_workCleanly() {
        val photosDir = Files.createTempDirectory("journal_voice_photos").toFile()
        val audioDir = Files.createTempDirectory("journal_voice_audio").toFile()
        try {
            val zipOut = ByteArrayOutputStream()
            ZipOutputStream(zipOut).use { zos ->
                zos.putNextEntry(ZipEntry("2025-06-12_morning_walk.m4a"))
                zos.write(byteArrayOf(0, 1, 2, 3, 4, 5))
                zos.closeEntry()
            }

            val batch = JournalImportParser.parseZipExport(
                zipBytes = zipOut.toByteArray(),
                photosDir = photosDir,
                audioDir = audioDir,
            )
            assertEquals(1, batch.entries.size)
            assertEquals(1, batch.extractedAudioCount)
            val entry = batch.entries.first()
            assertEquals(2025, entry.year)
            assertEquals(6, entry.month)
            assertEquals(12, entry.dayOfMonth)
            assertEquals("morning walk", entry.title)
            assertEquals(1, entry.audioFiles.size)

            val backupJson = JournalImportParser.exportBackupJson(listOf(entry))
            val restored = JournalImportParser.parseDayOneJson(backupJson).entries.first()
            assertEquals(entry.audioFiles, restored.audioFiles)
        } finally {
            photosDir.deleteRecursively()
            audioDir.deleteRecursively()
        }
    }

    @Test
    fun transcriptionHelpers_formatAndMaskCleanly() {
        assertEquals("Not set", com.setholson.journal.data.TranscriptionService.maskApiKey(""))
        assertEquals("AIza…9xQ1", com.setholson.journal.data.TranscriptionService.maskApiKey("AIzaSyABCDEF123456789xQ1"))
        assertEquals("audio/mp4", com.setholson.journal.data.TranscriptionService.audioMimeType("memo.m4a"))
        assertEquals("audio/mpeg", com.setholson.journal.data.TranscriptionService.audioMimeType("clip.mp3"))
        assertEquals("audio/wav", com.setholson.journal.data.TranscriptionService.audioMimeType("clip.WAV"))

        assertEquals(
            "Hello world",
            com.setholson.journal.data.TranscriptionService.mergeTranscriptIntoBody("", "  Hello world  "),
        )
        assertEquals(
            "Existing note\n\nTranscribed text",
            com.setholson.journal.data.TranscriptionService.mergeTranscriptIntoBody("Existing note\n", "Transcribed text"),
        )
    }

    @Test
    fun selectBestGeminiModels_picksHighestFlash38PlusOverOlderAndSpecialized() {
        val sampleModelsJson = """
            {
              "models": [
                { "name": "models/gemini-2.5-flash", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-3.8-flash-tts", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-3.8-pro", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-3.8-flash-lite", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-3.8-flash", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-3.9-flash-preview", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/text-embedding-004", "supportedGenerationMethods": ["embedContent"] }
              ]
            }
        """.trimIndent()

        val ordered = com.setholson.journal.data.TranscriptionService.selectBestGeminiModels(sampleModelsJson)
        assertEquals("gemini-3.9-flash-preview", ordered[0])
        assertEquals("gemini-3.8-flash", ordered[1])
        assertEquals("gemini-3.8-flash-lite", ordered[2])
        assertEquals("gemini-3.8-pro", ordered[3])
        assertTrue(ordered.none { it.contains("tts") || it.contains("embedding") })
    }

    @Test
    fun parseGeminiSseStream_concatenatesChunksAndSkipsThoughtParts() {
        val sse = """
            data: {"candidates":[{"content":{"parts":[{"text":"Let me transcribe this...","thought":true},{"text":"Good morning "}]}}]}

            data: {"candidates":[{"content":{"parts":[{"text":"from the canyon."}]}}]}

            data: [DONE]
        """.trimIndent()

        val parsed = com.setholson.journal.data.TranscriptionService.parseGeminiSseStream(sse)
        assertEquals("Good morning from the canyon.", parsed)

        assertEquals(null, com.setholson.journal.data.TranscriptionService.thinkingSettingForModel("gemini-3.5-transcribe"))
        assertEquals(
            "thinkingLevel" to "MINIMAL",
            com.setholson.journal.data.TranscriptionService.thinkingSettingForModel("gemini-3.5-flash-lite"),
        )
        assertEquals(
            "thinkingLevel" to "LOW",
            com.setholson.journal.data.TranscriptionService.thinkingSettingForModel("gemini-3.8-flash"),
        )
    }

    @Test
    fun customMeditationPlan_chainsBreathingPhasesIntoSilentMeditation() {
        val plan = com.setholson.journal.data.MeditationTimerController.buildSessionPlan(
            breathPattern = com.setholson.journal.model.BreathingPattern.BOX,
            breathCycles = 2,
            meditationMinutes = 3,
        )
        // 2 cycles * 4 phases (4s each) = 8 breath segments + 3 meditation 60s segments = 11 total
        assertEquals(11, plan.size)
        assertEquals("Inhale · 1/2", plan[0].phaseLabel)
        assertEquals("Inhale", plan[0].breathCue)
        assertEquals(4, plan[0].durationSec)
        assertEquals("Hold · 2/2", plan[7].phaseLabel)
        // First meditation minute gets TRANSITION cue
        assertEquals("Meditating", plan[8].phaseLabel)
        assertEquals("TRANSITION", plan[8].breathCue)
        assertEquals(60, plan[8].durationSec)
        // Subsequent meditation minutes stay silent
        assertEquals(null, plan[9].breathCue)
        assertEquals(
            "Box ×2 → 3m",
            com.setholson.journal.data.MeditationTimerController.customSummaryLabel(
                com.setholson.journal.model.BreathingPattern.BOX,
                2,
                3,
            ),
        )
    }

    @Test
    fun continuousCueTrackAndCountdownQueue_collapsesBreathingIntoSingleWav() {
        val tempDir = Files.createTempDirectory("wellness_continuous_test").toFile()
        try {
            val plan = com.setholson.journal.data.MeditationTimerController.buildSessionPlan(
                breathPattern = com.setholson.journal.model.BreathingPattern.BOX,
                breathCycles = 2,
                meditationMinutes = 2,
                includeCountdown = true,
            )
            // 3 countdown + 8 breath + 2 med = 13 segments
            assertEquals(13, plan.size)
            assertEquals("Starting in 3", plan[0].phaseLabel)
            assertEquals("COUNTDOWN_3", plan[0].breathCue)
            assertEquals("Starting in 1", plan[2].phaseLabel)
            assertEquals("Inhale · 1/2", plan[3].phaseLabel)

            val timeline = com.setholson.journal.data.MeditationTimerController.buildTimeline(plan)
            assertEquals(3 + 32 + 120, timeline.last().endSec)

            val queue = com.setholson.journal.data.MeditationTimerController.materializeAudioQueue(
                filesDir = tempDir,
                timeline = timeline,
                metadataTitle = "Box ×2 → 2m",
                playChimeSound = true,
                playIntroTones = true,
            )
            // 1 continuous intro+breathing+transition WAV + 2 silent chunks (60s + 58s) + 1 chime = 4 items total!
            assertEquals(4, queue.size)

            // Verify continuous cue WAV is valid PCM 16-bit with real audio energy
            val cueWav = com.setholson.journal.data.WellnessAudioSynth.writeContinuousCueTrackWav(
                filesDir = tempDir,
                durationSec = 10,
                cues = listOf(
                    com.setholson.journal.data.AudioCueMarker(0, "COUNTDOWN_3"),
                    com.setholson.journal.data.AudioCueMarker(1, "COUNTDOWN_2"),
                    com.setholson.journal.data.AudioCueMarker(2, "COUNTDOWN_1"),
                    com.setholson.journal.data.AudioCueMarker(3, "Inhale"),
                ),
                playTones = true,
                fileName = "test_cue.wav",
            )
            assertTrue(cueWav.exists())
            assertEquals(44L + 10L * 11_025L * 2L, cueWav.length())
            val bytes = cueWav.readBytes()
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            assertTrue((44 until 4000).any { bytes[it] != 0.toByte() })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun structuredPhotoTranscription_extractsHandwrittenDateTitleAndBody() {
        val structured = com.setholson.journal.data.TranscriptionService.parseStructuredPhotoResponse(
            """
            DATE: 2024-10-14
            TITLE: Autumn Canyon Walk
            TEXT:
            Walked up the canyon before sunrise today.

            Felt deeply grateful for the quiet air.
            """.trimIndent(),
            originalFileName = "IMG_4021.JPG",
        )
        assertEquals("2024-10-14", structured.dateIso)
        assertEquals("Autumn Canyon Walk", structured.title)
        assertEquals("Walked up the canyon before sunrise today.\n\nFelt deeply grateful for the quiet air.", structured.body)

        // Fallback when model outputs plain handwritten journal page with natural date on line 1
        val plain = com.setholson.journal.data.TranscriptionService.parseStructuredPhotoResponse(
            "October 7, 2023\nSpent the afternoon reading on the porch.",
            originalFileName = "IMG_1001.JPG",
        )
        assertEquals("2023-10-07", plain.dateIso)
        assertTrue(plain.body.contains("reading on the porch"))

        // Filename fallback when no date is written on page
        val fromFilename = com.setholson.journal.data.TranscriptionService.parseStructuredPhotoResponse(
            "DATE: UNKNOWN\nTITLE: Quick Note\nTEXT:\nRemember to call Mom.",
            originalFileName = "2025-02-19_notebook.jpg",
        )
        assertEquals("2025-02-19", fromFilename.dateIso)
        assertEquals("Quick Note", fromFilename.title)
        assertEquals("Remember to call Mom.", fromFilename.body)

        // Various natural date formats
        assertEquals("2024-03-05", com.setholson.journal.data.TranscriptionService.extractDateIsoFromText("Mar 5, 24"))
        assertEquals("2022-11-28", com.setholson.journal.data.TranscriptionService.extractDateIsoFromText("11/28/2022"))
        assertEquals("2021-07-04", com.setholson.journal.data.TranscriptionService.extractDateIsoFromText("4 July 2021"))
    }

    @Test
    fun fullBackupZip_exportsEntriesPhotosAndAudioAndRoundTripsCleanly() {
        val tempRoot = Files.createTempDirectory("journal_full_backup_test").toFile()
        try {
            val photosDir = File(tempRoot, "photos").apply { mkdirs() }
            val audioDir = File(tempRoot, "audio").apply { mkdirs() }
            val photoBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
            val audioBytes = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70)
            File(photosDir, "photo_1.jpg").writeBytes(photoBytes)
            File(audioDir, "memo_1.m4a").writeBytes(audioBytes)

            val epoch = com.setholson.journal.data.JournalImportParser.parseDateIsoToEpoch("2026-11-20", 8, 30)!!
            val entry = com.setholson.journal.model.JournalEntry(
                id = 7L,
                externalId = "lj_test_7",
                createdAtEpochMs = epoch,
                updatedAtEpochMs = epoch,
                year = 2026,
                month = 11,
                dayOfMonth = 20,
                title = "Morning Canyon Walk",
                body = "Crisp air and bright golden leaves.",
                mood = com.setholson.journal.model.JournalMood.GRATEFUL,
                tags = listOf("gratitude", "outdoors"),
                locationName = "Provo Canyon",
                weatherSummary = "48°F Clear",
                photoFiles = listOf("photo_1.jpg"),
                audioFiles = listOf("memo_1.m4a"),
                starred = true,
            )

            val zipFile = File(tempRoot, "LightJournal-FullBackup-2026-11-20.zip")
            com.setholson.journal.data.JournalImportParser.exportFullBackupZip(
                entries = listOf(entry),
                photosDir = photosDir,
                audioDir = audioDir,
                outputFile = zipFile,
            )
            assertTrue(zipFile.exists() && zipFile.length() > 100L)

            // Inspect ZIP contents
            val zipEntries = mutableMapOf<String, ByteArray>()
            java.util.zip.ZipInputStream(zipFile.inputStream()).use { zis ->
                var ze = zis.nextEntry
                while (ze != null) {
                    zipEntries[ze.name] = zis.readBytes()
                    zis.closeEntry()
                    ze = zis.nextEntry
                }
            }
            assertTrue("README.txt" in zipEntries)
            assertTrue("LightJournal-Backup.json" in zipEntries)
            assertTrue("Journal.md" in zipEntries)
            val entryMdPath = zipEntries.keys.firstOrNull { it.startsWith("entries/2026-11-20_") && it.endsWith(".md") }
            val archivedPhotoPath = zipEntries.keys.firstOrNull { it.startsWith("photos/2026-11-20_") && it.endsWith(".jpg") }
            val archivedAudioPath = zipEntries.keys.firstOrNull { it.startsWith("audio/2026-11-20_") && it.endsWith(".m4a") }
            assertTrue(entryMdPath != null)
            assertTrue(archivedPhotoPath != null)
            assertTrue(archivedAudioPath != null)

            val entryMdText = zipEntries[entryMdPath]!!.toString(Charsets.UTF_8)
            assertTrue(entryMdText.contains("title: \"Morning Canyon Walk\""))
            assertTrue(entryMdText.contains("![Photo 1](../$archivedPhotoPath)"))
            assertTrue(entryMdText.contains("[Voice Memo 1](../$archivedAudioPath)"))

            val bookMdText = zipEntries["Journal.md"]!!.toString(Charsets.UTF_8)
            assertTrue(bookMdText.contains("![Photo 1]($archivedPhotoPath)"))
            assertTrue(bookMdText.contains("[Voice Memo 1]($archivedAudioPath)"))

            // Round-trip re-import into fresh directories — must restore 1 entry (NO duplicate MD entries!) + 1 photo + 1 audio
            val restorePhotos = File(tempRoot, "restore_photos").apply { mkdirs() }
            val restoreAudio = File(tempRoot, "restore_audio").apply { mkdirs() }
            val restored = com.setholson.journal.data.JournalImportParser.parseZipExport(
                zipBytes = zipFile.readBytes(),
                photosDir = restorePhotos,
                audioDir = restoreAudio,
            )
            assertEquals("Light Journal Backup ZIP", restored.sourceLabel)
            assertEquals(1, restored.entries.size)
            assertEquals(1, restored.extractedPhotoCount)
            assertEquals(1, restored.extractedAudioCount)
            val restoredEntry = restored.entries.single()
            assertEquals("Morning Canyon Walk", restoredEntry.title)
            assertEquals("Crisp air and bright golden leaves.", restoredEntry.body)
            assertEquals(1, restoredEntry.photoFiles.size)
            assertEquals(1, restoredEntry.audioFiles.size)
            assertTrue(File(restorePhotos, restoredEntry.photoFiles.single()).readBytes().contentEquals(photoBytes))
            assertTrue(File(restoreAudio, restoredEntry.audioFiles.single()).readBytes().contentEquals(audioBytes))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun evaluateDueReminders_handlesDozeDelayAcrossMidnightAndAvoidsDoubleFire() {
        val lateNight = com.setholson.journal.model.JournalSettings(
            journalReminderEnabled = true,
            journalReminderHour = 23,
            journalReminderMinute = 15,
            lastJournalReminderDate = "2026-11-24",
        )
        // Phone wakes from Doze at 12:10 AM on Nov 26 (55 min after Nov 25 11:15 PM target)
        val afterMidnight = com.setholson.journal.data.evaluateDueReminders(
            settings = lateNight,
            nowMinutesOfDay = 10,
            todayIso = "2026-11-26",
            yesterdayIso = "2026-11-25",
        )
        assertTrue(afterMidnight.journalDue)
        assertEquals("2026-11-25", afterMidnight.updatedSettings.lastJournalReminderDate)

        // Running again 15 min later on Nov 26 at 12:25 AM must NOT double-fire
        val repeatCheck = com.setholson.journal.data.evaluateDueReminders(
            settings = afterMidnight.updatedSettings,
            nowMinutesOfDay = 25,
            todayIso = "2026-11-26",
            yesterdayIso = "2026-11-25",
        )
        assertEquals(false, repeatCheck.journalDue)
    }
}
