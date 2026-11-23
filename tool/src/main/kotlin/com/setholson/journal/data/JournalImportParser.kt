package com.setholson.journal.data

import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

// -----------------------------------------------------------------------------
// Day One JSON DTOs (official Day One JSON export format)
// -----------------------------------------------------------------------------

@Serializable
private data class DayOneExportDto(
    val entries: List<DayOneEntryDto> = emptyList(),
)

@Serializable
private data class DayOneEntryDto(
    val uuid: String = "",
    val creationDate: String = "",
    val modifiedDate: String = "",
    val text: String = "",
    val starred: Boolean = false,
    val tags: List<String> = emptyList(),
    val location: DayOneLocationDto? = null,
    val weather: DayOneWeatherDto? = null,
    val photos: List<DayOnePhotoDto> = emptyList(),
    val audios: List<DayOneAudioDto> = emptyList(),
)

@Serializable
private data class DayOneLocationDto(
    val placeName: String? = null,
    val localityName: String? = null,
    val administrativeArea: String? = null,
    val country: String? = null,
)

@Serializable
private data class DayOneWeatherDto(
    val conditionsDescription: String? = null,
    val temperatureCelsius: Double? = null,
)

@Serializable
private data class DayOnePhotoDto(
    val identifier: String = "",
    val md5: String = "",
    val type: String = "jpeg",
)

@Serializable
private data class DayOneAudioDto(
    val identifier: String = "",
    val md5: String = "",
    val format: String = "m4a",
)

// -----------------------------------------------------------------------------
// Light Journal Portable Backup DTOs
// -----------------------------------------------------------------------------

@Serializable
data class LightJournalBackupDto(
    val formatVersion: Int = 2,
    val exportedAtEpochMs: Long = System.currentTimeMillis(),
    val entries: List<LightJournalBackupEntryDto> = emptyList(),
)

@Serializable
data class LightJournalBackupEntryDto(
    val externalId: String = "",
    val createdAtEpochMs: Long,
    val title: String = "",
    val body: String = "",
    val promptUsed: String = "",
    val mood: String = "NONE",
    val tags: List<String> = emptyList(),
    val locationName: String = "",
    val weatherSummary: String = "",
    val circumstances: String = "",
    val photoFiles: List<String> = emptyList(),
    val audioFiles: List<String> = emptyList(),
    val starred: Boolean = false,
    val sourceApp: String = "Light Journal",
)

data class ParsedImportBatch(
    val entries: List<JournalEntry>,
    val extractedPhotoCount: Int,
    val sourceLabel: String,
    val extractedAudioCount: Int = 0,
)

object JournalImportParser {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val dayOneMomentRegex = Regex("""!\[[^\]]*]\(dayone-moment://[^)]+\)\s*""")
    private val isoDatePrefixRegex = Regex("""(\d{4})[-_/](\d{1,2})[-_/](\d{1,2})""")

    private val AUDIO_EXTENSIONS = setOf("m4a", "mp3", "wav", "aac", "ogg", "opus", "3gp", "flac")

    fun isAudioFileName(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in AUDIO_EXTENSIONS
    }

    fun parseDayOneJson(
        rawJson: String,
        availablePhotoMap: Map<String, String> = emptyMap(),
        useCelsius: Boolean = false,
        availableAudioMap: Map<String, String> = emptyMap(),
    ): ParsedImportBatch {
        if (rawJson.contains("\"formatVersion\"") && rawJson.contains("\"body\"")) {
            val backup = runCatching { json.decodeFromString<LightJournalBackupDto>(rawJson) }.getOrNull()
            if (backup != null && backup.entries.isNotEmpty()) {
                val mapped = backup.entries.map { dto ->
                    val cal = calendarFromEpoch(dto.createdAtEpochMs)
                    JournalEntry(
                        externalId = dto.externalId.ifBlank { "lj_${dto.createdAtEpochMs}" },
                        createdAtEpochMs = dto.createdAtEpochMs,
                        updatedAtEpochMs = dto.createdAtEpochMs,
                        year = cal.get(Calendar.YEAR),
                        month = cal.get(Calendar.MONTH) + 1,
                        dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
                        title = dto.title,
                        body = dto.body,
                        promptUsed = dto.promptUsed,
                        mood = runCatching { JournalMood.valueOf(dto.mood) }.getOrDefault(JournalMood.NONE),
                        tags = dto.tags,
                        locationName = dto.locationName,
                        weatherSummary = dto.weatherSummary,
                        circumstances = dto.circumstances,
                        photoFiles = dto.photoFiles,
                        audioFiles = dto.audioFiles,
                        starred = dto.starred,
                        sourceApp = dto.sourceApp.ifBlank { "Light Journal Backup" },
                    )
                }
                return ParsedImportBatch(mapped, 0, "Light Journal Backup", 0)
            }
        }

        val parsed = json.decodeFromString<DayOneExportDto>(rawJson)
        val entries = parsed.entries.map { dto ->
            val epochMs = parseIsoTimestamp(dto.creationDate) ?: System.currentTimeMillis()
            val cal = calendarFromEpoch(epochMs)

            val cleanedText = dto.text
                .replace(dayOneMomentRegex, "")
                .replace("\\.", ".")
                .replace("\\-", "-")
                .replace("\\!", "!")
                .replace("\\(", "(")
                .replace("\\)", ")")
                .trim()

            val (title, body) = splitTitleAndBody(cleanedText)

            val location = dto.location?.let { loc ->
                listOfNotNull(
                    loc.placeName?.takeIf { it.isNotBlank() },
                    loc.localityName?.takeIf { it.isNotBlank() },
                    loc.administrativeArea?.takeIf { it.isNotBlank() },
                    loc.country?.takeIf { it.isNotBlank() },
                ).distinct().joinToString(", ")
            }.orEmpty()

            val weather = dto.weather?.let { w ->
                val temp = w.temperatureCelsius?.let { c ->
                    if (useCelsius) "${c.roundToInt()}°C"
                    else "${((c * 9.0 / 5.0) + 32.0).roundToInt()}°F"
                }
                val desc = w.conditionsDescription?.takeIf { it.isNotBlank() }
                listOfNotNull(temp, desc).joinToString(" ")
            }.orEmpty()

            val matchedPhotos = dto.photos.mapNotNull { photo ->
                availablePhotoMap[photo.md5.lowercase(Locale.US)]
                    ?: availablePhotoMap[photo.identifier.lowercase(Locale.US)]
            }.distinct()

            val matchedAudios = dto.audios.mapNotNull { audio ->
                availableAudioMap[audio.md5.lowercase(Locale.US)]
                    ?: availableAudioMap[audio.identifier.lowercase(Locale.US)]
            }.distinct()

            JournalEntry(
                externalId = if (dto.uuid.isNotBlank()) "dayone_${dto.uuid}" else "dayone_$epochMs",
                createdAtEpochMs = epochMs,
                updatedAtEpochMs = parseIsoTimestamp(dto.modifiedDate) ?: epochMs,
                year = cal.get(Calendar.YEAR),
                month = cal.get(Calendar.MONTH) + 1,
                dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
                title = title,
                body = body,
                tags = dto.tags.filter { it.isNotBlank() },
                locationName = location,
                weatherSummary = weather,
                photoFiles = matchedPhotos,
                audioFiles = matchedAudios,
                starred = dto.starred,
                sourceApp = "Day One",
            )
        }
        return ParsedImportBatch(entries, availablePhotoMap.size, "Day One", availableAudioMap.size)
    }

    /**
     * Imports a Day One .zip export (with photos/ and audios/) or ZIP containing .json/.md/.txt/audio.
     */
    fun parseZipExport(
        zipBytes: ByteArray,
        photosDir: File,
        useCelsius: Boolean = false,
        audioDir: File? = null,
    ): ParsedImportBatch {
        if (!photosDir.exists()) photosDir.mkdirs()
        audioDir?.let { if (!it.exists()) it.mkdirs() }

        val extractedPhotoMap = mutableMapOf<String, String>()
        val extractedAudioMap = mutableMapOf<String, String>()
        val jsonPayloads = mutableListOf<String>()
        val textNotes = mutableListOf<Pair<String, String>>()
        val standaloneAudios = mutableListOf<Pair<String, String>>() // originalName -> savedFileName

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val entryName = entry.name.substringAfterLast('/')
                    val lower = entryName.lowercase(Locale.US)
                    if (entryName.isNotBlank() && !entryName.startsWith(".")) {
                        when {
                            lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                                lower.endsWith(".png") || lower.endsWith(".webp") -> {
                                val baseKey = entryName.substringBeforeLast('.').lowercase(Locale.US)
                                val ext = entryName.substringAfterLast('.', "jpg").lowercase(Locale.US)
                                val destName = "imp_${baseKey.take(24)}_${UUID.randomUUID().toString().take(6)}.$ext"
                                val destFile = File(photosDir, destName)
                                FileOutputStream(destFile).use { fos -> zis.copyTo(fos) }
                                extractedPhotoMap[baseKey] = destName
                            }
                            audioDir != null && isAudioFileName(lower) -> {
                                val baseKey = entryName.substringBeforeLast('.').lowercase(Locale.US)
                                val ext = entryName.substringAfterLast('.', "m4a").lowercase(Locale.US)
                                val destName = "imp_audio_${baseKey.take(20)}_${UUID.randomUUID().toString().take(6)}.$ext"
                                val destFile = File(audioDir, destName)
                                FileOutputStream(destFile).use { fos -> zis.copyTo(fos) }
                                extractedAudioMap[baseKey] = destName
                                standaloneAudios += entryName to destName
                            }
                            lower.endsWith(".json") -> {
                                jsonPayloads += zis.readBytes().toString(Charsets.UTF_8)
                            }
                            lower.endsWith(".md") || lower.endsWith(".txt") -> {
                                textNotes += entryName to zis.readBytes().toString(Charsets.UTF_8)
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val allEntries = mutableListOf<JournalEntry>()
        jsonPayloads.forEach { raw ->
            runCatching {
                allEntries += parseDayOneJson(raw, extractedPhotoMap, useCelsius, extractedAudioMap).entries
            }
        }
        textNotes.forEach { (name, text) ->
            allEntries += parseNoteFile(name, text)
        }
        // If ZIP contained standalone voice memos (no Day One JSON linking them), create entries for them
        if (jsonPayloads.isEmpty() && standaloneAudios.isNotEmpty()) {
            standaloneAudios.forEach { (origName, savedName) ->
                allEntries += parseStandaloneAudioEntry(origName, savedName)
            }
        }

        val label = when {
            jsonPayloads.isNotEmpty() -> "Day One ZIP"
            standaloneAudios.isNotEmpty() && textNotes.isEmpty() -> "Voice Memos ZIP"
            else -> "Notes ZIP"
        }
        return ParsedImportBatch(allEntries, extractedPhotoMap.size, label, extractedAudioMap.size)
    }

    fun parseStandaloneAudioEntry(originalFileName: String, savedFileName: String): JournalEntry {
        val detectedEpoch = extractDateFromText(originalFileName) ?: System.currentTimeMillis()
        val cal = calendarFromEpoch(detectedEpoch)
        val cleanTitle = originalFileName
            .substringBeforeLast('.')
            .replace(isoDatePrefixRegex, "")
            .replace('_', ' ')
            .replace('-', ' ')
            .trim()
            .ifBlank { "Voice Memo" }
        val stableHash = (originalFileName + "|" + detectedEpoch).hashCode()
        return JournalEntry(
            externalId = "voice_${detectedEpoch / 86_400_000L}_$stableHash",
            createdAtEpochMs = detectedEpoch,
            updatedAtEpochMs = detectedEpoch,
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
            title = cleanTitle,
            audioFiles = listOf(savedFileName),
            tags = listOf("voice-memo"),
            sourceApp = "Voice Memo Import",
        )
    }

    /**
     * Parses a single Markdown (.md) or Plain Text (.txt) note from Apple Notes, Obsidian, etc.
     */
    fun parseNoteFile(fileName: String, rawText: String): JournalEntry {
        val cleaned = rawText.trim()
        val detectedEpoch = extractDateFromText(fileName)
            ?: extractDateFromText(cleaned.lineSequence().firstOrNull().orEmpty())
            ?: System.currentTimeMillis()
        val cal = calendarFromEpoch(detectedEpoch)

        val (parsedTitle, body) = splitTitleAndBody(cleaned)
        val fallbackTitle = fileName.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim()
        val finalTitle = parsedTitle.ifBlank { fallbackTitle }

        val stableHash = (fileName + "|" + cleaned.take(120)).hashCode()
        return JournalEntry(
            externalId = "note_${detectedEpoch / 86_400_000L}_$stableHash",
            createdAtEpochMs = detectedEpoch,
            updatedAtEpochMs = detectedEpoch,
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
            title = finalTitle,
            body = body.ifBlank { cleaned },
            sourceApp = "Notes Import",
        )
    }

    fun exportBackupJson(entries: List<JournalEntry>): String {
        val dto = LightJournalBackupDto(
            formatVersion = 2,
            exportedAtEpochMs = System.currentTimeMillis(),
            entries = entries.map { e ->
                LightJournalBackupEntryDto(
                    externalId = e.externalId.ifBlank { "lj_${e.id}_${e.createdAtEpochMs}" },
                    createdAtEpochMs = e.createdAtEpochMs,
                    title = e.title,
                    body = e.body,
                    promptUsed = e.promptUsed,
                    mood = e.mood.name,
                    tags = e.tags,
                    locationName = e.locationName,
                    weatherSummary = e.weatherSummary,
                    circumstances = e.circumstances,
                    photoFiles = e.photoFiles,
                    audioFiles = e.audioFiles,
                    starred = e.starred,
                    sourceApp = e.sourceApp,
                )
            },
        )
        return json.encodeToString(dto)
    }

    fun exportMarkdown(entries: List<JournalEntry>): String = buildString {
        appendLine("# Light Journal Export")
        appendLine()
        val df = SimpleDateFormat("EEEE, MMMM d, yyyy 'at' h:mm a", Locale.US)
        entries.forEach { e ->
            appendLine("## ${df.format(e.createdAtEpochMs)}")
            if (e.title.isNotBlank()) appendLine("### ${e.title}")
            val meta = listOfNotNull(
                e.locationName.takeIf { it.isNotBlank() },
                e.weatherSummary.takeIf { it.isNotBlank() },
                e.mood.takeIf { it != JournalMood.NONE }?.let { "Mood: ${it.label}" },
                e.circumstances.takeIf { it.isNotBlank() },
            )
            if (meta.isNotEmpty()) appendLine("*${meta.joinToString(" • ")}*")
            if (e.promptUsed.isNotBlank()) appendLine("> Prompt: ${e.promptUsed}")
            appendLine()
            appendLine(e.body)
            if (e.tags.isNotEmpty()) {
                appendLine()
                appendLine("Tags: ${e.tags.joinToString(", ") { "#$it" }}")
            }
            appendLine()
            appendLine("---")
            appendLine()
        }
    }

    fun parseDateIsoToEpoch(dateIso: String, fallbackHour: Int = 12, fallbackMinute: Int = 0): Long? {
        val m = isoDatePrefixRegex.find(dateIso.trim()) ?: return null
        val y = m.groupValues[1].toIntOrNull() ?: return null
        val mo = m.groupValues[2].toIntOrNull() ?: return null
        val d = m.groupValues[3].toIntOrNull() ?: return null
        if (mo !in 1..12 || d !in 1..31) return null
        val cal = Calendar.getInstance().apply {
            set(Calendar.YEAR, y)
            set(Calendar.MONTH, mo - 1)
            set(Calendar.DAY_OF_MONTH, d)
            set(Calendar.HOUR_OF_DAY, fallbackHour)
            set(Calendar.MINUTE, fallbackMinute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    fun extractDateFromText(input: String): Long? = parseDateIsoToEpoch(input)

    private fun parseIsoTimestamp(raw: String): Long? {
        if (raw.isBlank()) return null
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd",
        )
        for (pattern in patterns) {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                if (pattern.endsWith("'Z'")) timeZone = TimeZone.getTimeZone("UTC")
            }
            val parsed = runCatching { sdf.parse(raw.trim())?.time }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun splitTitleAndBody(text: String): Pair<String, String> {
        val lines = text.lines()
        if (lines.isEmpty()) return "" to ""
        val first = lines.first().trim()
        if (first.startsWith("#")) {
            val heading = first.trimStart('#').trim()
            val rest = lines.drop(1).joinToString("\n").trim()
            return heading to rest
        }
        if (lines.size >= 2 && first.length in 1..72 && lines[1].isBlank()) {
            val rest = lines.drop(2).joinToString("\n").trim()
            return first to rest
        }
        return "" to text
    }

    private fun calendarFromEpoch(epochMs: Long): Calendar =
        Calendar.getInstance().apply { timeInMillis = epochMs }
}
