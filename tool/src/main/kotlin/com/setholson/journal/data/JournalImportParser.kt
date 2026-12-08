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
    private val datedBackupMediaRegex = Regex("""^\d{4}-\d{2}-\d{2}_\d{2}_[0-9a-fA-F]{4,8}(?:_\d+)?\.[a-zA-Z0-9]+$""")
    private val internalMediaRegex = Regex("""^(?:memo|photo|imp_audio|imp)_[\w.-]+\.[a-zA-Z0-9]+$""", RegexOption.IGNORE_CASE)
    private val mdPhotoLinkRegex = Regex("""^!\[Photo \d+]\(([^)]+)\)$""")
    private val mdAudioLinkRegex = Regex("""^-\s*\[Voice Memo \d+]\(([^)]+)\)$""")
    private val prettyExportDateRegex = Regex("""^[A-Z][a-z]+,\s+[A-Z][a-z]+\s+\d{1,2},\s+\d{4}\s+at\s+\d{1,2}:\d{2}\s+[AP]M$""")

    private val AUDIO_EXTENSIONS = setOf("m4a", "mp3", "wav", "aac", "ogg", "opus", "3gp", "flac")
    private val PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

    fun isAudioFileName(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in AUDIO_EXTENSIONS
    }

    fun isPhotoFileName(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in PHOTO_EXTENSIONS
    }

    /**
     * Detects Light Journal's generated `README.txt` backup artifact so it is never imported as an entry.
     */
    fun isBackupReadmeFile(fileName: String, content: String): Boolean {
        val cleanName = fileName.substringAfterLast('/').trim()
        if (cleanName.equals("README.txt", ignoreCase = true) || cleanName.equals("README.md", ignoreCase = true)) {
            if (content.contains("Light Journal", ignoreCase = true) && content.contains("Backup", ignoreCase = true)) {
                return true
            }
            if (cleanName.equals("README.txt", ignoreCase = true)) return true
        }
        val head = content.trimStart().take(120)
        return head.startsWith("Light Journal — Complete Backup Archive", ignoreCase = true) ||
            head.startsWith("Light Journal - Complete Backup Archive", ignoreCase = true)
    }

    /**
     * Detects the combined `Journal.md` book exported by Light Journal (`# Light Journal Export`).
     */
    fun isCombinedJournalExportMarkdown(content: String): Boolean {
        val trimmed = content.trimStart()
        if (!trimmed.startsWith("# Light Journal Export")) return false
        return trimmed.contains("\n## ")
    }

    /**
     * Returns true if [fileName] looks like a media file exported by Light Journal
     * (`2026-11-26_01_a1b2c3.m4a`, `memo_17326...m4a`, `photo_17326...jpg`, `imp_audio_...`).
     */
    fun isBackupMediaFileName(fileName: String): Boolean {
        val base = fileName.substringAfterLast('/').trim()
        return datedBackupMediaRegex.matches(base) || internalMediaRegex.matches(base)
    }

    /**
     * Sanitizes an archive media filename into a safe flat filename for `photosDir` or `audioDir`.
     */
    fun sanitizeMediaBaseName(fileName: String, fallbackPrefix: String, defaultExt: String): String {
        val raw = fileName.substringAfterLast('/').trim()
        val ext = raw.substringAfterLast('.', defaultExt).lowercase(Locale.US)
            .filter { it.isLetterOrDigit() }.ifBlank { defaultExt }
        val stem = raw.substringBeforeLast('.')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .trim('_', '.')
            .take(48)
            .ifBlank { "${fallbackPrefix}_${UUID.randomUUID().toString().take(8)}" }
        return "$stem.$ext"
    }

    /**
     * Writes [bytes] into [targetDir] using a clean deterministic filename when possible,
     * reusing an existing identical file if already present on disk to avoid duplicate bloat.
     */
    fun writeOrReuseMediaBytes(
        bytes: ByteArray,
        originalFileName: String,
        targetDir: File,
        fallbackPrefix: String,
        defaultExt: String,
    ): String {
        if (!targetDir.exists()) targetDir.mkdirs()
        val cleanName = sanitizeMediaBaseName(originalFileName, fallbackPrefix, defaultExt)
        val directFile = File(targetDir, cleanName)
        if (directFile.isFile) {
            if (directFile.length() == bytes.size.toLong() && directFile.readBytes().contentEquals(bytes)) {
                return cleanName
            }
            val stem = cleanName.substringBeforeLast('.')
            val ext = cleanName.substringAfterLast('.', defaultExt)
            val uniqueName = "${stem.take(36)}_${UUID.randomUUID().toString().take(6)}.$ext"
            FileOutputStream(File(targetDir, uniqueName)).use { it.write(bytes) }
            return uniqueName
        }
        FileOutputStream(directFile).use { it.write(bytes) }
        return cleanName
    }

    /**
     * Returns true if [candidateName] on disk (or incoming) corresponds to [expectedRef] from a backup.
     */
    fun mediaReferenceMatches(expectedRef: String, candidateName: String): Boolean {
        val expBase = expectedRef.trim().substringAfterLast('/').lowercase(Locale.US)
        val candBase = candidateName.trim().substringAfterLast('/').lowercase(Locale.US)
        if (expBase.isBlank() || candBase.isBlank()) return false
        if (expBase == candBase) return true
        val expStem = expBase.substringBeforeLast('.')
        val candStem = candBase.substringBeforeLast('.')
        if (expStem == candStem) return true
        // Match ZIP-renamed files like imp_audio_2026-11-26_01_a1b2c3_xyz123.m4a
        if (candStem.startsWith("imp_audio_$expStem") || candStem.startsWith("imp_$expStem")) return true
        if (expStem.startsWith("imp_audio_$candStem") || expStem.startsWith("imp_$candStem")) return true
        // Match dated backup name 2026-11-26_01_a1b2c3 against another variant carrying same date + hash
        val expHash = extractBackupMediaHash(expStem)
        val candHash = extractBackupMediaHash(candStem)
        if (expHash != null && candHash != null && expHash == candHash) {
            val expDate = isoDatePrefixRegex.find(expStem)?.value
            val candDate = isoDatePrefixRegex.find(candStem)?.value
            if (expDate == null || candDate == null || expDate == candDate) return true
        }
        return false
    }

    /**
     * Matches an orphaned `Voice Memo Import` entry's auto-generated title (e.g. `"01 a1b2c3"` or
     * `"2026 11 26 01 a1b2c3"` or `"memo 17326... a1b2c3"`) against a missing [expectedRef]
     * (e.g. `"2026-11-26_01_a1b2c3.m4a"` or `"memo_17326..._a1b2c3.m4a"`).
     */
    fun standaloneVoiceTitleMatchesRef(
        standaloneTitle: String,
        standaloneDateIso: String,
        expectedRef: String,
    ): Boolean {
        val expBase = expectedRef.trim().substringAfterLast('/').lowercase(Locale.US)
        val expStem = expBase.substringBeforeLast('.')
        if (expStem.isBlank()) return false
        val normTitle = standaloneTitle.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
        if (normTitle.isBlank()) return false

        // Exact match with how parseStandaloneAudioEntry builds titles from filenames:
        // originalFileName.substringBeforeLast('.').replace(isoDatePrefixRegex, "").replace('_', ' ').replace('-', ' ').trim()
        val derivedTitleFromRef = expStem
            .replace(isoDatePrefixRegex, "")
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        val fullStemAsTitle = expStem
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        val expDate = isoDatePrefixRegex.find(expStem)?.let { m ->
            String.format(
                Locale.US,
                "%04d-%02d-%02d",
                m.groupValues[1].toIntOrNull() ?: 0,
                m.groupValues[2].toIntOrNull() ?: 0,
                m.groupValues[3].toIntOrNull() ?: 0,
            )
        }
        if (normTitle == fullStemAsTitle) return true
        if (derivedTitleFromRef.isNotBlank() && normTitle == derivedTitleFromRef) {
            if (expDate == null || standaloneDateIso.isBlank() || expDate == standaloneDateIso) {
                return true
            }
        }
        // Fallback: same date + exact 6-char backup hash token present in title
        val expHash = extractBackupMediaHash(expStem)
        if (expHash != null && expHash.length >= 5) {
            val titleTokens = normTitle.split(' ').toSet()
            if (expHash in titleTokens && (expDate == null || standaloneDateIso.isBlank() || expDate == standaloneDateIso)) {
                return true
            }
        }
        return false
    }

    private fun extractBackupMediaHash(stemLower: String): String? {
        // e.g. 2026-11-26_01_a1b2c3 or 2026-11-26_01_a1b2c3_2 or memo_1732600000000_a1b2c3
        val parts = stemLower.split('_').filter { it.isNotBlank() }
        if (parts.size >= 3) {
            val candidate = parts.last().let { last ->
                if (last.all { it.isDigit() } && last.length <= 2 && parts.size >= 4) parts[parts.size - 2] else last
            }
            if (candidate.length in 5..8 && candidate.all { it in '0'..'9' || it in 'a'..'f' }) {
                return candidate
            }
        }
        return null
    }

    fun findMatchingMediaFileOnDisk(expectedRef: String, mediaDir: File?): String? {
        if (mediaDir == null || !mediaDir.isDirectory) return null
        val cleaned = expectedRef.trim().substringAfterLast('/')
        if (cleaned.isBlank()) return null
        val direct = File(mediaDir, cleaned)
        if (direct.isFile) return cleaned
        val existingFiles = mediaDir.listFiles()?.filter { it.isFile && !it.name.startsWith(".") }.orEmpty()
        return existingFiles.firstOrNull { f -> mediaReferenceMatches(cleaned, f.name) }?.name
    }

    fun parseDayOneJson(
        rawJson: String,
        availablePhotoMap: Map<String, String> = emptyMap(),
        useCelsius: Boolean = false,
        availableAudioMap: Map<String, String> = emptyMap(),
        existingPhotosDir: File? = null,
        existingAudioDir: File? = null,
    ): ParsedImportBatch {
        if (rawJson.contains("\"formatVersion\"") && rawJson.contains("\"body\"")) {
            val backup = runCatching { json.decodeFromString<LightJournalBackupDto>(rawJson) }.getOrNull()
            if (backup != null && backup.entries.isNotEmpty()) {
                val mapped = backup.entries.map { dto ->
                    val cal = calendarFromEpoch(dto.createdAtEpochMs)
                    val resolvedPhotos = dto.photoFiles.mapNotNull { ref ->
                        resolveExtractedMedia(ref, availablePhotoMap, existingPhotosDir)
                    }.distinct()
                    val resolvedAudios = dto.audioFiles.mapNotNull { ref ->
                        resolveExtractedMedia(ref, availableAudioMap, existingAudioDir)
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
     * Imports a Day One .zip export (with photos/ and audios/) or Light Journal Full Backup ZIP
     * or ZIP containing .json/.md/.txt/audio.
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
                            isPhotoFileName(lower) -> {
                                val bytes = zis.readBytes()
                                val baseKey = entryName.substringBeforeLast('.').lowercase(Locale.US)
                                val ext = entryName.substringAfterLast('.', "jpg").lowercase(Locale.US)
                                val destName = writeOrReuseMediaBytes(
                                    bytes = bytes,
                                    originalFileName = entryName,
                                    targetDir = photosDir,
                                    fallbackPrefix = "imp",
                                    defaultExt = ext,
                                )
                                extractedPhotoMap[baseKey] = destName
                                extractedPhotoMap[lower] = destName
                                extractedPhotoMap[fullPath.lowercase(Locale.US)] = destName
                            }
                            audioDir != null && isAudioFileName(lower) -> {
                                val bytes = zis.readBytes()
                                val baseKey = entryName.substringBeforeLast('.').lowercase(Locale.US)
                                val ext = entryName.substringAfterLast('.', "m4a").lowercase(Locale.US)
                                val destName = writeOrReuseMediaBytes(
                                    bytes = bytes,
                                    originalFileName = entryName,
                                    targetDir = audioDir,
                                    fallbackPrefix = "imp_audio",
                                    defaultExt = ext,
                                )
                                extractedAudioMap[baseKey] = destName
                                extractedAudioMap[lower] = destName
                                extractedAudioMap[fullPath.lowercase(Locale.US)] = destName
                                standaloneAudios += entryName to destName
                            }
                            lower.endsWith(".json") -> {
                                jsonPayloads += zis.readBytes().toString(Charsets.UTF_8)
                            }
                            lower.endsWith(".md") || lower.endsWith(".txt") -> {
                                textNotes += fullPath to zis.readBytes().toString(Charsets.UTF_8)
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
                val parsed = parseDayOneJson(
                    rawJson = raw,
                    availablePhotoMap = extractedPhotoMap,
                    useCelsius = useCelsius,
                    availableAudioMap = extractedAudioMap,
                    existingPhotosDir = photosDir,
                    existingAudioDir = audioDir,
                )
                if (parsed.sourceLabel == "Light Journal Backup") {
                    isLightJournalBackupZip = true
                }
                allEntries += parsed.entries
            }
        }
        // When importing a Light Journal Full Backup ZIP, LightJournal-Backup.json is the
        // authoritative structured source; skip the human-readable Markdown & README mirrors.
        if (!isLightJournalBackupZip) {
            textNotes.forEach { (path, text) ->
                val name = path.substringAfterLast('/')
                if (isBackupReadmeFile(name, text)) return@forEach
                if (isCombinedJournalExportMarkdown(text)) {
                    allEntries += parseCombinedJournalMarkdown(
                        rawMarkdown = text,
                        availablePhotoMap = extractedPhotoMap,
                        availableAudioMap = extractedAudioMap,
                        existingPhotosDir = photosDir,
                        existingAudioDir = audioDir,
                    )
                } else {
                    allEntries += parseNoteFile(
                        fileName = name,
                        rawText = text,
                        availablePhotoMap = extractedPhotoMap,
                        availableAudioMap = extractedAudioMap,
                        existingPhotosDir = photosDir,
                        existingAudioDir = audioDir,
                    )
                }
            }
        }
        // If ZIP contained standalone voice memos (no JSON or markdown linking them), create entries for them
        val referencedAudios = allEntries.flatMap { it.audioFiles }.toSet()
        if (jsonPayloads.isEmpty() && standaloneAudios.isNotEmpty()) {
            standaloneAudios.forEach { (origName, savedName) ->
                if (savedName !in referencedAudios) {
                    allEntries += parseStandaloneAudioEntry(origName, savedName)
                }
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

    private fun resolveExtractedMedia(
        ref: String,
        extractedMap: Map<String, String>,
        existingMediaDir: File? = null,
    ): String? {
        val cleaned = ref.trim()
        if (cleaned.isEmpty()) return null
        val normalized = cleaned.removePrefix("../").removePrefix("./")
        val lowerFull = normalized.lowercase(Locale.US)
        val lowerName = normalized.substringAfterLast('/').lowercase(Locale.US)
        val lowerBase = lowerName.substringBeforeLast('.')
        if (extractedMap.isNotEmpty()) {
            extractedMap[lowerFull]?.let { return it }
            extractedMap[lowerName]?.let { return it }
            extractedMap[lowerBase]?.let { return it }
        }
        findMatchingMediaFileOnDisk(normalized, existingMediaDir)?.let { return it }
        return normalized.substringAfterLast('/')
    }

    fun parseStandaloneAudioEntry(originalFileName: String, savedFileName: String): JournalEntry {
        val detectedEpoch = extractDateFromText(originalFileName) ?: System.currentTimeMillis()
        val cal = calendarFromEpoch(detectedEpoch)
        val cleanTitle = originalFileName
            .substringBeforeLast('.')
            .replace(isoDatePrefixRegex, "")
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(Regex("\\s+"), " ")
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
     * Splits a combined `Journal.md` (`# Light Journal Export`) back into individual entries
     * so it never imports as one giant monolithic entry.
     */
    fun parseCombinedJournalMarkdown(
        rawMarkdown: String,
        availablePhotoMap: Map<String, String> = emptyMap(),
        availableAudioMap: Map<String, String> = emptyMap(),
        existingPhotosDir: File? = null,
        existingAudioDir: File? = null,
    ): List<JournalEntry> {
        val normalized = rawMarkdown.replace("\r\n", "\n")
        val withoutHeader = normalized
            .removePrefix("# Light Journal Export")
            .trim()
        if (withoutHeader.isBlank()) return emptyList()

        // Split sections by horizontal rule `---` lines or top-level `## ` date headers
        val rawSections = mutableListOf<String>()
        val current = mutableListOf<String>()
        for (line in withoutHeader.lines()) {
            if (line.trim() == "---") {
                val block = current.joinToString("\n").trim()
                if (block.isNotBlank()) rawSections += block
                current.clear()
            } else {
                current += line
            }
        }
        val tail = current.joinToString("\n").trim()
        if (tail.isNotBlank()) rawSections += tail

        val prettyFmt = SimpleDateFormat("EEEE, MMMM d, yyyy 'at' h:mm a", Locale.US)
        val results = mutableListOf<JournalEntry>()

        for ((index, section) in rawSections.withIndex()) {
            val lines = section.lines().toMutableList()
            while (lines.isNotEmpty() && lines.first().isBlank()) lines.removeAt(0)
            if (lines.isEmpty()) continue

            var epochMs: Long? = null
            if (lines.first().startsWith("## ")) {
                val dateHeading = lines.removeAt(0).removePrefix("## ").trim()
                epochMs = runCatching { prettyFmt.parse(dateHeading)?.time }.getOrNull()
                    ?: extractDateFromText(dateHeading)
            }

            var title = ""
            if (lines.isNotEmpty() && lines.first().startsWith("### ")) {
                title = lines.removeAt(0).removePrefix("### ").trim()
            }

            var location = ""
            var weather = ""
            var mood = JournalMood.NONE
            var circumstances = ""
            var starred = false
            var promptUsed = ""
            val tags = mutableListOf<String>()
            val photos = mutableListOf<String>()
            val audios = mutableListOf<String>()
            val bodyLines = mutableListOf<String>()

            // Parse optional italic metadata line directly under heading
            if (lines.isNotEmpty()) {
                val first = lines.first().trim()
                if (first.startsWith("*") && first.endsWith("*") && first.length > 2 && !first.startsWith("**")) {
                    val metaStr = first.substring(1, first.length - 1)
                    lines.removeAt(0)
                    val tokens = metaStr.split(" • ").map { it.trim() }.filter { it.isNotBlank() }
                    for ((tIdx, tok) in tokens.withIndex()) {
                        when {
                            tok.equals("Starred", ignoreCase = true) -> starred = true
                            tok.startsWith("Mood:", ignoreCase = true) -> {
                                val mName = tok.substringAfter(":").trim()
                                mood = JournalMood.entries.firstOrNull {
                                    it.label.equals(mName, ignoreCase = true) || it.name.equals(mName, ignoreCase = true)
                                } ?: JournalMood.NONE
                            }
                            tok.contains("°F") || tok.contains("°C") -> weather = tok
                            tIdx == 0 && location.isBlank() -> location = tok
                            circumstances.isBlank() -> circumstances = tok
                        }
                    }
                }
            }

            for (line in lines) {
                val t = line.trim()
                val photoMatch = mdPhotoLinkRegex.matchEntire(t)
                val audioMatch = mdAudioLinkRegex.matchEntire(t)
                when {
                    promptUsed.isBlank() && t.startsWith("> Prompt:") -> {
                        promptUsed = t.removePrefix("> Prompt:").trim()
                    }
                    photoMatch != null -> {
                        resolveExtractedMedia(photoMatch.groupValues[1], availablePhotoMap, existingPhotosDir)
                            ?.let { photos += it }
                    }
                    audioMatch != null -> {
                        resolveExtractedMedia(audioMatch.groupValues[1], availableAudioMap, existingAudioDir)
                            ?.let { audios += it }
                    }
                    t.startsWith("Tags:") -> {
                        tags += t.removePrefix("Tags:")
                            .split(',')
                            .map { it.trim().removePrefix("#").trim() }
                            .filter { it.isNotBlank() }
                    }
                    else -> bodyLines += line
                }
            }

            val body = bodyLines.joinToString("\n").trim()
            if (title.isBlank() && body.isBlank() && photos.isEmpty() && audios.isEmpty()) continue

            val finalEpoch = epochMs ?: System.currentTimeMillis()
            val cal = calendarFromEpoch(finalEpoch)
            val stableHash = (title + "|" + body.take(120) + "|" + index).hashCode()
            results += JournalEntry(
                externalId = "ljmd_${finalEpoch / 60_000L}_$stableHash",
                createdAtEpochMs = finalEpoch,
                updatedAtEpochMs = finalEpoch,
                year = cal.get(Calendar.YEAR),
                month = cal.get(Calendar.MONTH) + 1,
                dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
                title = title,
                body = body,
                promptUsed = promptUsed,
                mood = mood,
                tags = tags.distinct(),
                locationName = location,
                weatherSummary = weather,
                circumstances = circumstances,
                photoFiles = photos.distinct(),
                audioFiles = audios.distinct(),
                starred = starred,
                sourceApp = "Light Journal Markdown",
            )
        }
        return results
    }

    /**
     * Parses a single Markdown (.md) or Plain Text (.txt) note from Light Journal's `entries/` folder,
     * Apple Notes, Obsidian, etc. Automatically strips YAML frontmatter and restores structured metadata.
     */
    fun parseNoteFile(
        fileName: String,
        rawText: String,
        availablePhotoMap: Map<String, String> = emptyMap(),
        availableAudioMap: Map<String, String> = emptyMap(),
        existingPhotosDir: File? = null,
        existingAudioDir: File? = null,
    ): JournalEntry {
        val normalized = rawText.replace("\r\n", "\n").trim()
        val frontmatter = extractYamlFrontmatter(normalized)
        if (frontmatter != null) {
            return buildEntryFromFrontmatter(
                fileName = fileName,
                fields = frontmatter.first,
                markdownBody = frontmatter.second,
                availablePhotoMap = availablePhotoMap,
                availableAudioMap = availableAudioMap,
                existingPhotosDir = existingPhotosDir,
                existingAudioDir = existingAudioDir,
            )
        }

        val detectedEpoch = extractDateFromText(fileName)
            ?: extractDateFromText(normalized.lineSequence().firstOrNull().orEmpty())
            ?: System.currentTimeMillis()
        val cal = calendarFromEpoch(detectedEpoch)

        val (parsedTitle, body) = splitTitleAndBody(normalized)
        val fallbackTitle = fileName.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim()
        val finalTitle = parsedTitle.ifBlank { fallbackTitle }

        val stableHash = (fileName + "|" + normalized.take(120)).hashCode()
        return JournalEntry(
            externalId = "note_${detectedEpoch / 86_400_000L}_$stableHash",
            createdAtEpochMs = detectedEpoch,
            updatedAtEpochMs = detectedEpoch,
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
            title = finalTitle,
            body = body.ifBlank { normalized },
            sourceApp = "Notes Import",
        )
    }

    private fun extractYamlFrontmatter(text: String): Pair<Map<String, String>, String>? {
        val lines = text.lines()
        if (lines.size < 3 || lines.first().trim() != "---") return null
        val endIdx = lines.drop(1).indexOfFirst { it.trim() == "---" }
        if (endIdx < 0) return null
        val fmLines = lines.subList(1, endIdx + 1)
        val fields = linkedMapOf<String, String>()
        for (line in fmLines) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim().lowercase(Locale.US)
            val value = line.substring(colon + 1).trim()
            if (key.isNotEmpty()) fields[key] = value
        }
        if (fields.isEmpty()) return null
        val rest = lines.drop(endIdx + 2).joinToString("\n").trim()
        return fields to rest
    }

    private fun parseYamlString(raw: String?): String {
        if (raw == null) return ""
        val trimmed = raw.trim()
        if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }
        if (trimmed.length >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'")) {
            return trimmed.substring(1, trimmed.length - 1)
        }
        return trimmed
    }

    private fun parseYamlList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val inner = raw.trim().removePrefix("[").removeSuffix("]").trim()
        if (inner.isBlank()) return emptyList()
        return inner.split(',')
            .map { parseYamlString(it).trim() }
            .filter { it.isNotBlank() }
    }

    private fun buildEntryFromFrontmatter(
        fileName: String,
        fields: Map<String, String>,
        markdownBody: String,
        availablePhotoMap: Map<String, String>,
        availableAudioMap: Map<String, String>,
        existingPhotosDir: File?,
        existingAudioDir: File?,
    ): JournalEntry {
        val dateStr = parseYamlString(fields["date"])
        val timeStr = parseYamlString(fields["time"])
        val timeParts = timeStr.split(':')
        val hour = timeParts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 12
        val minute = timeParts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
        val epochMs = parseDateIsoToEpoch(dateStr, hour, minute)
            ?: extractDateFromText(fileName)
            ?: System.currentTimeMillis()
        val cal = calendarFromEpoch(epochMs)

        var title = parseYamlString(fields["title"])
        val moodStr = parseYamlString(fields["mood"])
        val mood = JournalMood.entries.firstOrNull {
            it.label.equals(moodStr, ignoreCase = true) || it.name.equals(moodStr, ignoreCase = true)
        } ?: JournalMood.NONE
        val location = parseYamlString(fields["location"])
        val weather = parseYamlString(fields["weather"])
        val circumstances = parseYamlString(fields["circumstances"])
        val starred = parseYamlString(fields["starred"]).equals("true", ignoreCase = true)
        val tags = parseYamlList(fields["tags"])
        val source = parseYamlString(fields["source"]).ifBlank { "Notes Import" }
        val extIdFromFm = parseYamlString(fields["external_id"]).ifBlank { parseYamlString(fields["id"]) }

        val photos = parseYamlList(fields["photos"]).mapNotNull { ref ->
            resolveExtractedMedia(ref, availablePhotoMap, existingPhotosDir)
        }.toMutableList()
        val audios = parseYamlList(fields["audio"]).mapNotNull { ref ->
            resolveExtractedMedia(ref, availableAudioMap, existingAudioDir)
        }.toMutableList()

        // Clean export template wrapper lines (# Title, *Pretty Date*, > Prompt:, ## Photos, ## Voice Memos)
        val lines = markdownBody.lines().toMutableList()
        while (lines.isNotEmpty() && lines.first().isBlank()) lines.removeAt(0)
        if (lines.isNotEmpty() && lines.first().startsWith("# ")) {
            val heading = lines.first().removePrefix("# ").trim()
            if (title.isBlank() && !prettyExportDateRegex.matches(heading)) {
                title = heading
            }
            lines.removeAt(0)
            while (lines.isNotEmpty() && lines.first().isBlank()) lines.removeAt(0)
        }
        if (lines.isNotEmpty()) {
            val first = lines.first().trim()
            if (first.startsWith("*") && first.endsWith("*") && first.length > 2) {
                val inner = first.substring(1, first.length - 1).trim()
                if (prettyExportDateRegex.matches(inner)) {
                    lines.removeAt(0)
                    while (lines.isNotEmpty() && lines.first().isBlank()) lines.removeAt(0)
                }
            }
        }

        var promptUsed = ""
        val cleanBodyLines = mutableListOf<String>()
        var inTrailingMediaSection = false
        for (line in lines) {
            val t = line.trim()
            if (t == "## Photos" || t == "## Voice Memos") {
                inTrailingMediaSection = true
                continue
            }
            if (inTrailingMediaSection) {
                val pMatch = mdPhotoLinkRegex.matchEntire(t)
                val aMatch = mdAudioLinkRegex.matchEntire(t)
                if (pMatch != null) {
                    resolveExtractedMedia(pMatch.groupValues[1], availablePhotoMap, existingPhotosDir)?.let { photos += it }
                    continue
                }
                if (aMatch != null) {
                    resolveExtractedMedia(aMatch.groupValues[1], availableAudioMap, existingAudioDir)?.let { audios += it }
                    continue
                }
                if (t.isBlank()) continue
                // Non-media text encountered after section heading -> stop skipping
                inTrailingMediaSection = false
            }
            if (promptUsed.isBlank() && t.startsWith("> Prompt:")) {
                promptUsed = t.removePrefix("> Prompt:").trim()
            } else {
                cleanBodyLines += line
            }
        }

        val cleanBody = cleanBodyLines.joinToString("\n").trim()
        val stableHash = (title + "|" + cleanBody.take(120) + "|" + dateStr).hashCode()
        return JournalEntry(
            externalId = extIdFromFm.ifBlank { "note_${epochMs / 86_400_000L}_$stableHash" },
            createdAtEpochMs = epochMs,
            updatedAtEpochMs = epochMs,
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
            title = title,
            body = cleanBody,
            promptUsed = promptUsed,
            mood = mood,
            tags = tags.distinct(),
            locationName = location,
            weatherSummary = weather,
            circumstances = circumstances,
            photoFiles = photos.distinct(),
            audioFiles = audios.distinct(),
            starred = starred,
            sourceApp = source,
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
