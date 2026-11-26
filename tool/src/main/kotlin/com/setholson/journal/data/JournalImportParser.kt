package com.setholson.journal.data

import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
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
                    val resolvedPhotos = dto.photoFiles.mapNotNull { ref ->
                        resolveExtractedMedia(ref, availablePhotoMap)
                    }.distinct()
                    val resolvedAudios = dto.audioFiles.mapNotNull { ref ->
                        resolveExtractedMedia(ref, availableAudioMap)
                    }.distinct()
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
                        photoFiles = resolvedPhotos,
                        audioFiles = resolvedAudios,
                        starred = dto.starred,
                        sourceApp = dto.sourceApp.ifBlank { "Light Journal Backup" },
                    )
                }
                return ParsedImportBatch(
                    entries = mapped,
                    extractedPhotoCount = availablePhotoMap.values.toSet().size,
                    sourceLabel = "Light Journal Backup",
                    extractedAudioCount = availableAudioMap.values.toSet().size,
                )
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
                    val fullPath = entry.name.trimStart('/')
                    val entryName = fullPath.substringAfterLast('/')
                    val lower = entryName.lowercase(Locale.US)
                    if (entryName.isNotBlank() && !entryName.startsWith(".") && !fullPath.contains("__MACOSX")) {
                        when {
                            lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                                lower.endsWith(".png") || lower.endsWith(".webp") -> {
                                val baseKey = entryName.substringBeforeLast('.').lowercase(Locale.US)
                                val ext = entryName.substringAfterLast('.', "jpg").lowercase(Locale.US)
                                val destName = "imp_${baseKey.take(24)}_${UUID.randomUUID().toString().take(6)}.$ext"
                                val destFile = File(photosDir, destName)
                                FileOutputStream(destFile).use { fos -> zis.copyTo(fos) }
                                extractedPhotoMap[baseKey] = destName
                                extractedPhotoMap[lower] = destName
                                extractedPhotoMap[fullPath.lowercase(Locale.US)] = destName
                            }
                            audioDir != null && isAudioFileName(lower) -> {
                                val baseKey = entryName.substringBeforeLast('.').lowercase(Locale.US)
                                val ext = entryName.substringAfterLast('.', "m4a").lowercase(Locale.US)
                                val destName = "imp_audio_${baseKey.take(20)}_${UUID.randomUUID().toString().take(6)}.$ext"
                                val destFile = File(audioDir, destName)
                                FileOutputStream(destFile).use { fos -> zis.copyTo(fos) }
                                extractedAudioMap[baseKey] = destName
                                extractedAudioMap[lower] = destName
                                extractedAudioMap[fullPath.lowercase(Locale.US)] = destName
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
        var isLightJournalBackupZip = false
        jsonPayloads.forEach { raw ->
            runCatching {
                val parsed = parseDayOneJson(raw, extractedPhotoMap, useCelsius, extractedAudioMap)
                if (parsed.sourceLabel == "Light Journal Backup") {
                    isLightJournalBackupZip = true
                }
                allEntries += parsed.entries
            }
        }
        // When importing a Light Journal Full Backup ZIP, LightJournal-Backup.json is the
        // authoritative structured source; skip the human-readable Markdown & README mirrors.
        if (!isLightJournalBackupZip) {
            textNotes.forEach { (name, text) ->
                if (!name.equals("README.txt", ignoreCase = true)) {
                    allEntries += parseNoteFile(name, text)
                }
            }
        }
        // If ZIP contained standalone voice memos (no JSON linking them), create entries for them
        if (jsonPayloads.isEmpty() && standaloneAudios.isNotEmpty()) {
            standaloneAudios.forEach { (origName, savedName) ->
                allEntries += parseStandaloneAudioEntry(origName, savedName)
            }
        }

        val label = when {
            isLightJournalBackupZip -> "Light Journal Backup ZIP"
            jsonPayloads.isNotEmpty() -> "Day One ZIP"
            standaloneAudios.isNotEmpty() && textNotes.isEmpty() -> "Voice Memos ZIP"
            else -> "Notes ZIP"
        }
        return ParsedImportBatch(
            entries = allEntries,
            extractedPhotoCount = extractedPhotoMap.values.toSet().size,
            sourceLabel = label,
            extractedAudioCount = extractedAudioMap.values.toSet().size,
        )
    }

    private fun resolveExtractedMedia(ref: String, extractedMap: Map<String, String>): String? {
        val cleaned = ref.trim()
        if (cleaned.isEmpty()) return null
        if (extractedMap.isEmpty()) return cleaned.substringAfterLast('/')
        val lowerFull = cleaned.lowercase(Locale.US)
        val lowerName = cleaned.substringAfterLast('/').lowercase(Locale.US)
        val lowerBase = lowerName.substringBeforeLast('.')
        return extractedMap[lowerFull]
            ?: extractedMap[lowerName]
            ?: extractedMap[lowerBase]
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

    fun exportMarkdown(
        entries: List<JournalEntry>,
        photoPathsByOriginal: Map<String, String> = emptyMap(),
        audioPathsByOriginal: Map<String, String> = emptyMap(),
    ): String = buildString {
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
                if (e.starred) "Starred" else null,
            )
            if (meta.isNotEmpty()) appendLine("*${meta.joinToString(" • ")}*")
            if (e.promptUsed.isNotBlank()) appendLine("> Prompt: ${e.promptUsed}")
            appendLine()
            if (e.body.isNotBlank()) {
                appendLine(e.body)
            }
            if (e.photoFiles.isNotEmpty()) {
                appendLine()
                e.photoFiles.forEachIndexed { idx, orig ->
                    val path = photoPathsByOriginal[orig] ?: "photos/$orig"
                    appendLine("![Photo ${idx + 1}]($path)")
                }
            }
            if (e.audioFiles.isNotEmpty()) {
                appendLine()
                e.audioFiles.forEachIndexed { idx, orig ->
                    val path = audioPathsByOriginal[orig] ?: "audio/$orig"
                    appendLine("- [Voice Memo ${idx + 1}]($path)")
                }
            }
            if (e.tags.isNotEmpty()) {
                appendLine()
                appendLine("Tags: ${e.tags.joinToString(", ") { "#$it" }}")
            }
            appendLine()
            appendLine("---")
            appendLine()
        }
    }

    /**
     * Streams a complete, portable, human-readable AND losslessly re-importable backup `.zip`
     * directly to [outputFile] (constant memory, safe for large photo/audio libraries):
     * - `README.txt`
     * - `LightJournal-Backup.json` (lossless structured JSON linked to `photos/` & `audio/`)
     * - `Journal.md` (single formatted Markdown book with embedded photo & voice links)
     * - `entries/YYYY-MM-DD_<slug>.md` (one properly formatted Markdown + YAML frontmatter file per entry)
     * - `photos/<YYYY-MM-DD_...>` (every photo from [photosDir])
     * - `audio/<YYYY-MM-DD_...>` (every voice memo from [audioDir])
     */
    fun exportFullBackupZip(
        entries: List<JournalEntry>,
        photosDir: File,
        audioDir: File,
        outputFile: File,
    ) {
        val datePrefixFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
        val prettyDateFmt = SimpleDateFormat("EEEE, MMMM d, yyyy 'at' h:mm a", Locale.US)

        // Build clean, collision-free dated archive paths for every referenced photo & audio file
        val photoArchivePath = linkedMapOf<String, String>() // localFileName -> "photos/2026-11-26_01_photo.jpg"
        val audioArchivePath = linkedMapOf<String, String>() // localFileName -> "audio/2026-11-26_01_memo.m4a"
        val usedPaths = mutableSetOf<String>()

        fun allocateDatedMediaPath(folder: String, dateStr: String, index: Int, origName: String): String {
            val ext = origName.substringAfterLast('.', "").lowercase(Locale.US)
                .filter { it.isLetterOrDigit() }
            val safeExt = if (ext.isNotBlank()) ".$ext" else ""
            val shortHash = origName.hashCode().toUInt().toString(16).take(6)
            var candidate = "$folder/${dateStr}_${String.format(Locale.US, "%02d", index)}_$shortHash$safeExt"
            var suffix = 2
            while (!usedPaths.add(candidate)) {
                candidate = "$folder/${dateStr}_${String.format(Locale.US, "%02d", index)}_${shortHash}_$suffix$safeExt"
                suffix++
            }
            return candidate
        }

        val sortedChronological = entries.sortedBy { it.createdAtEpochMs }
        sortedChronological.forEach { e ->
            val dStr = datePrefixFmt.format(e.createdAtEpochMs)
            e.photoFiles.forEachIndexed { idx, orig ->
                if (orig !in photoArchivePath && File(photosDir, orig).isFile) {
                    photoArchivePath[orig] = allocateDatedMediaPath("photos", dStr, idx + 1, orig)
                }
            }
            e.audioFiles.forEachIndexed { idx, orig ->
                if (orig !in audioArchivePath && File(audioDir, orig).isFile) {
                    audioArchivePath[orig] = allocateDatedMediaPath("audio", dStr, idx + 1, orig)
                }
            }
        }

        // Also include any unreferenced / pending photos or voice memos so nothing is ever left behind
        val extraPhotos = photosDir.listFiles()?.filter { it.isFile && it.name !in photoArchivePath }.orEmpty()
        val extraAudios = audioDir.listFiles()?.filter { it.isFile && it.name !in audioArchivePath }.orEmpty()

        val remappedEntriesForJson = entries.map { e ->
            e.copy(
                photoFiles = e.photoFiles.map { orig -> photoArchivePath[orig] ?: orig },
                audioFiles = e.audioFiles.map { orig -> audioArchivePath[orig] ?: orig },
            )
        }
        val backupJsonText = json.encodeToString(
            LightJournalBackupDto(
                formatVersion = 3,
                exportedAtEpochMs = System.currentTimeMillis(),
                entries = remappedEntriesForJson.map { e ->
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
            ),
        )
        val combinedMarkdown = exportMarkdown(entries, photoArchivePath, audioArchivePath)

        val readmeText = buildString {
            appendLine("Light Journal — Complete Backup Archive")
            appendLine("=======================================")
            appendLine("Exported: ${prettyDateFmt.format(System.currentTimeMillis())}")
            appendLine("Entries:  ${entries.size}")
            appendLine("Photos:   ${photoArchivePath.size + extraPhotos.size}")
            appendLine("Audio:    ${audioArchivePath.size + extraAudios.size}")
            appendLine()
            appendLine("What's inside:")
            appendLine("- LightJournal-Backup.json  Lossless machine backup (re-import this entire .zip into Light Journal to restore everything).")
            appendLine("- Journal.md                Single formatted Markdown book with embedded photo & voice memo links.")
            appendLine("- entries/                  One formatted Markdown file per entry (with YAML frontmatter — ready for Obsidian, iCloud, Mac, etc.).")
            appendLine("- photos/                   All journal photos, organized by entry date.")
            appendLine("- audio/                    All voice memo recordings, organized by entry date.")
        }

        val usedEntryMdNames = mutableSetOf<String>()
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputFile), 64 * 1024)).use { zos ->
            fun writeTextEntry(path: String, content: String) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            fun writeFileEntry(path: String, file: File) {
                if (!file.isFile) return
                zos.putNextEntry(ZipEntry(path))
                FileInputStream(file).use { fis ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = fis.read(buf)
                        if (read <= 0) break
                        zos.write(buf, 0, read)
                    }
                }
                zos.closeEntry()
            }

            writeTextEntry("README.txt", readmeText)
            writeTextEntry("LightJournal-Backup.json", backupJsonText)
            writeTextEntry("Journal.md", combinedMarkdown)

            // Individual cleanly formatted Markdown files under entries/
            sortedChronological.forEach { e ->
                val dateIso = datePrefixFmt.format(e.createdAtEpochMs)
                val timeStr = timeFmt.format(e.createdAtEpochMs)
                val slug = slugifyForFileName(e.title.ifBlank { e.body.lineSequence().firstOrNull().orEmpty() })
                var mdName = if (slug.isNotBlank()) "entries/${dateIso}_$slug.md" else "entries/$dateIso.md"
                var idx = 2
                while (!usedEntryMdNames.add(mdName)) {
                    mdName = if (slug.isNotBlank()) "entries/${dateIso}_${slug}_$idx.md" else "entries/${dateIso}_$idx.md"
                    idx++
                }

                val entryPhotos = e.photoFiles.mapNotNull { photoArchivePath[it] }
                val entryAudios = e.audioFiles.mapNotNull { audioArchivePath[it] }
                val entryMd = buildString {
                    appendLine("---")
                    appendLine("date: $dateIso")
                    appendLine("time: \"$timeStr\"")
                    if (e.title.isNotBlank()) appendLine("title: \"${yamlEscape(e.title)}\"")
                    if (e.mood != JournalMood.NONE) appendLine("mood: \"${yamlEscape(e.mood.label)}\"")
                    if (e.locationName.isNotBlank()) appendLine("location: \"${yamlEscape(e.locationName)}\"")
                    if (e.weatherSummary.isNotBlank()) appendLine("weather: \"${yamlEscape(e.weatherSummary)}\"")
                    if (e.circumstances.isNotBlank()) appendLine("circumstances: \"${yamlEscape(e.circumstances)}\"")
                    if (e.starred) appendLine("starred: true")
                    if (e.tags.isNotEmpty()) {
                        appendLine("tags: [${e.tags.joinToString(", ") { "\"${yamlEscape(it)}\"" }}]")
                    }
                    if (entryPhotos.isNotEmpty()) {
                        appendLine("photos: [${entryPhotos.joinToString(", ") { "\"../$it\"" }}]")
                    }
                    if (entryAudios.isNotEmpty()) {
                        appendLine("audio: [${entryAudios.joinToString(", ") { "\"../$it\"" }}]")
                    }
                    appendLine("source: \"${yamlEscape(e.sourceApp)}\"")
                    appendLine("---")
                    appendLine()
                    appendLine("# ${e.title.ifBlank { prettyDateFmt.format(e.createdAtEpochMs) }}")
                    appendLine()
                    appendLine("*${prettyDateFmt.format(e.createdAtEpochMs)}*")
                    if (e.promptUsed.isNotBlank()) {
                        appendLine()
                        appendLine("> Prompt: ${e.promptUsed}")
                    }
                    if (e.body.isNotBlank()) {
                        appendLine()
                        appendLine(e.body)
                    }
                    if (entryPhotos.isNotEmpty()) {
                        appendLine()
                        appendLine("## Photos")
                        entryPhotos.forEachIndexed { pIdx, rel ->
                            appendLine("![Photo ${pIdx + 1}](../$rel)")
                        }
                    }
                    if (entryAudios.isNotEmpty()) {
                        appendLine()
                        appendLine("## Voice Memos")
                        entryAudios.forEachIndexed { aIdx, rel ->
                            appendLine("- [Voice Memo ${aIdx + 1}](../$rel)")
                        }
                    }
                }
                writeTextEntry(mdName, entryMd)
            }

            // Stream actual photo & voice memo files into photos/ and audio/
            photoArchivePath.forEach { (localName, zipPath) ->
                writeFileEntry(zipPath, File(photosDir, localName))
            }
            extraPhotos.forEach { f ->
                writeFileEntry("photos/unlinked/${f.name}", f)
            }
            audioArchivePath.forEach { (localName, zipPath) ->
                writeFileEntry(zipPath, File(audioDir, localName))
            }
            extraAudios.forEach { f ->
                writeFileEntry("audio/unlinked/${f.name}", f)
            }
        }
    }

    private fun slugifyForFileName(raw: String): String =
        raw.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(36)
            .trimEnd('-')

    private fun yamlEscape(raw: String): String =
        raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")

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
