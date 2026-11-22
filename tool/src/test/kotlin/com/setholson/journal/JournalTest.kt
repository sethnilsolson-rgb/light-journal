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
}
