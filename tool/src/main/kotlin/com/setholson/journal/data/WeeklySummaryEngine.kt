package com.setholson.journal.data

import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.setholson.journal.model.JournalSettings
import com.setholson.journal.model.WeeklySummaryHighlight
import com.setholson.journal.model.WeeklySummaryReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

@Serializable
data class CachedWeeklyAiReflection(
    val weekKey: String,
    val contentHash: String,
    val reflectionText: String,
    val prompts: List<String> = emptyList(),
    val generatedAtEpochMs: Long = 0L,
)

@Serializable
private data class WeeklyAiCacheStore(
    val items: Map<String, CachedWeeklyAiReflection> = emptyMap(),
)

/**
 * Pure on-device Weekly Summary engine (Tier 1) with an optional, strictly opt-in
 * AI Reflection layer (Tier 2) backed by the user's configured Gemini/OpenAI key and
 * cached locally by `(weekKey, contentHash)` so tokens are never re-spent unnecessarily.
 */
object WeeklySummaryEngine {

    private const val AI_CACHE_FILE = "weekly_ai_cache.json"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val STOP_WORDS = setOf(
        "the", "and", "that", "have", "for", "not", "with", "you", "this", "but", "his", "from",
        "they", "say", "her", "she", "will", "one", "all", "would", "there", "their", "what",
        "about", "which", "when", "make", "can", "like", "time", "just", "know", "take", "into",
        "year", "your", "good", "some", "could", "them", "see", "other", "than", "then", "now",
        "look", "only", "come", "its", "over", "think", "also", "back", "after", "use", "two",
        "how", "our", "well", "way", "even", "new", "want", "because", "any", "these", "give",
        "day", "most", "was", "were", "been", "being", "had", "has", "did", "does", "done",
        "are", "very", "really", "much", "more", "still", "here", "today", "got", "get", "went",
        "going", "felt", "feel", "feeling", "made", "bit", "lot", "thing", "things", "around",
        "before", "while", "where", "through", "down", "out", "off", "again", "too", "little",
        "didn", "don", "wasn", "isn", "couldn", "wouldn", "shouldn", "haven", "hasn", "hadn",
    )

    private val REFLECTIVE_MARKERS = listOf(
        "grateful", "thankful", "realized", "learned", "proud", "peaceful", "happy", "love",
        "loved", "remember", "important", "meaningful", "hope", "hopeful", "blessed", "calm",
        "excited", "breakthrough", "milestone", "decided", "clarity", "focus", "family",
        "together", "finished", "accomplished", "growth", "prayer", "wonderful", "special",
    )

    /**
     * Returns the Sunday 00:00:00 start of the calendar week containing `(year, month, dayOfMonth)`.
     */
    fun weekStartCalendar(year: Int, month: Int, dayOfMonth: Int): Calendar {
        return Calendar.getInstance().apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, (month - 1).coerceIn(0, 11))
            set(Calendar.DAY_OF_MONTH, dayOfMonth.coerceIn(1, 31))
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            val dow = get(Calendar.DAY_OF_WEEK)
            val offsetFromSunday = dow - Calendar.SUNDAY
            if (offsetFromSunday > 0) {
                add(Calendar.DAY_OF_YEAR, -offsetFromSunday)
            }
        }
    }

    fun weekKeyForEntry(entry: JournalEntry): String =
        JournalRepository.dateIsoOf(weekStartCalendar(entry.year, entry.month, entry.dayOfMonth))

    fun weekKeyForCalendar(cal: Calendar = Calendar.getInstance()): String =
        JournalRepository.dateIsoOf(
            weekStartCalendar(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH),
            ),
        )

    fun previousWeekKey(weekKey: String): String {
        val cal = parseWeekKey(weekKey) ?: return weekKey
        cal.add(Calendar.DAY_OF_YEAR, -7)
        return JournalRepository.dateIsoOf(cal)
    }

    private fun parseWeekKey(weekKey: String): Calendar? {
        val m = Regex("""^(\d{4})-(\d{2})-(\d{2})$""").matchEntire(weekKey.trim()) ?: return null
        val y = m.groupValues[1].toIntOrNull() ?: return null
        val mo = m.groupValues[2].toIntOrNull() ?: return null
        val d = m.groupValues[3].toIntOrNull() ?: return null
        return Calendar.getInstance().apply {
            set(Calendar.YEAR, y)
            set(Calendar.MONTH, mo - 1)
            set(Calendar.DAY_OF_MONTH, d)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
    }

    /**
     * Lists all available week keys (newest first) that contain at least one journal entry,
     * always including the most recent completed week if it has entries.
     */
    fun listAvailableWeekKeys(entries: List<JournalEntry>): List<String> =
        entries
            .map { weekKeyForEntry(it) }
            .distinct()
            .sortedDescending()

    /**
     * Picks the best week to feature on Home:
     * 1. The most recently completed calendar week (last Sun–Sat) if it has >= 1 entry.
     * 2. Otherwise the most recent week that has entries (e.g., the current week).
     */
    fun buildRecommendedHomeSummary(
        allEntries: List<JournalEntry>,
        wellnessSecondsByDate: Map<String, Int>,
        now: Calendar = Calendar.getInstance(),
    ): WeeklySummaryReport? {
        if (allEntries.isEmpty()) return null
        val currentKey = weekKeyForCalendar(now)
        val lastCompletedKey = previousWeekKey(currentKey)
        val available = listAvailableWeekKeys(allEntries)
        val chosenKey = when {
            lastCompletedKey in available -> lastCompletedKey
            currentKey in available -> currentKey
            else -> available.firstOrNull() ?: return null
        }
        return buildWeeklySummary(chosenKey, allEntries, wellnessSecondsByDate, now)
    }

    /**
     * Builds a complete 100% on-device weekly summary report for [weekKey] (Sunday ISO `"YYYY-MM-DD"`).
     */
    fun buildWeeklySummary(
        weekKey: String,
        allEntries: List<JournalEntry>,
        wellnessSecondsByDate: Map<String, Int>,
        now: Calendar = Calendar.getInstance(),
    ): WeeklySummaryReport? {
        val startCal = parseWeekKey(weekKey) ?: return null
        val endCal = (startCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 6) }
        val startIso = JournalRepository.dateIsoOf(startCal)
        val endIso = JournalRepository.dateIsoOf(endCal)

        val weekEntries = allEntries
            .filter { weekKeyForEntry(it) == weekKey }
            .sortedBy { it.createdAtEpochMs }

        val prevKey = previousWeekKey(weekKey)
        val prevEntries = allEntries.filter { weekKeyForEntry(it) == prevKey }

        val activeDays = weekEntries
            .map { Triple(it.year, it.month, it.dayOfMonth) }
            .toSet()
            .size

        val totalWords = weekEntries.sumOf { countWords(it.title) + countWords(it.body) }
        val prevWeekWords = prevEntries.sumOf { countWords(it.title) + countWords(it.body) }
        val audioCount = weekEntries.sumOf { it.audioFiles.size }
        val photoCount = weekEntries.sumOf { it.photoFiles.size }
        val starredCount = weekEntries.count { it.starred }

        // Sum meditation/wellness minutes across the 7 dates of this week
        var wellnessSec = 0
        val cursor = startCal.clone() as Calendar
        repeat(7) {
            val iso = JournalRepository.dateIsoOf(cursor)
            wellnessSec += wellnessSecondsByDate[iso] ?: 0
            cursor.add(Calendar.DAY_OF_YEAR, 1)
        }
        val meditationMinutes = wellnessSec / 60

        val topMoods = weekEntries
            .map { it.mood }
            .filter { it != JournalMood.NONE }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .map { it.key to it.value }

        val dowFmt = SimpleDateFormat("EEE", Locale.US)
        val moodArc = weekEntries
            .filter { it.mood != JournalMood.NONE }
            .map { entry ->
                val c = Calendar.getInstance().apply {
                    set(Calendar.YEAR, entry.year)
                    set(Calendar.MONTH, (entry.month - 1).coerceIn(0, 11))
                    set(Calendar.DAY_OF_MONTH, entry.dayOfMonth.coerceIn(1, 31))
                    set(Calendar.HOUR_OF_DAY, 12)
                }
                dowFmt.format(c.time) to entry.mood
            }
            .distinctBy { it.first }

        val topTags = weekEntries
            .flatMap { it.tags }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .groupingBy { it.lowercase(Locale.US) }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(6)
            .map { it.key to it.value }

        val topPlaces = weekEntries
            .flatMap { listOf(it.locationName.trim(), it.circumstances.trim()) }
            .filter { it.isNotBlank() }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(4)
            .map { it.key }

        val highlights = extractLocalHighlights(weekEntries)

        val currentKey = weekKeyForCalendar(now)
        val isCurrentWeek = weekKey == currentKey
        val rangeLabel = formatWeekRange(startCal, endCal)
        val yearLabel = startCal.get(Calendar.YEAR).toString()

        val overviewParagraph = buildOverviewParagraph(
            entryCount = weekEntries.size,
            activeDays = activeDays,
            totalWords = totalWords,
            prevWeekWords = prevWeekWords,
            prevWeekEntries = prevEntries.size,
            meditationMinutes = meditationMinutes,
            topMoods = topMoods,
            topTags = topTags,
            isCurrentWeek = isCurrentWeek,
        )

        val contentHash = computeWeekContentHash(weekKey, weekEntries, meditationMinutes)

        return WeeklySummaryReport(
            weekKey = weekKey,
            startDateIso = startIso,
            endDateIso = endIso,
            rangeLabel = rangeLabel,
            yearLabel = yearLabel,
            isCurrentWeek = isCurrentWeek,
            entryCount = weekEntries.size,
            activeDays = activeDays,
            totalWords = totalWords,
            prevWeekEntries = prevEntries.size,
            prevWeekWords = prevWeekWords,
            audioCount = audioCount,
            photoCount = photoCount,
            starredCount = starredCount,
            meditationMinutes = meditationMinutes,
            topMoods = topMoods,
            moodArc = moodArc,
            topTags = topTags,
            topPlaces = topPlaces,
            overviewParagraph = overviewParagraph,
            highlights = highlights,
            contentHash = contentHash,
            entries = weekEntries,
        )
    }

    private fun formatWeekRange(start: Calendar, end: Calendar): String {
        val sameMonth = start.get(Calendar.MONTH) == end.get(Calendar.MONTH) &&
            start.get(Calendar.YEAR) == end.get(Calendar.YEAR)
        val monthShort = SimpleDateFormat("MMM", Locale.US)
        return if (sameMonth) {
            "${monthShort.format(start.time)} ${start.get(Calendar.DAY_OF_MONTH)}–${end.get(Calendar.DAY_OF_MONTH)}"
        } else {
            "${monthShort.format(start.time)} ${start.get(Calendar.DAY_OF_MONTH)}–${monthShort.format(end.time)} ${end.get(Calendar.DAY_OF_MONTH)}"
        }
    }

    private fun countWords(text: String): Int {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return 0
        return trimmed.split(Regex("\\s+")).count { it.isNotBlank() }
    }

    private fun buildOverviewParagraph(
        entryCount: Int,
        activeDays: Int,
        totalWords: Int,
        prevWeekWords: Int,
        prevWeekEntries: Int,
        meditationMinutes: Int,
        topMoods: List<Pair<JournalMood, Int>>,
        topTags: List<Pair<String, Int>>,
        isCurrentWeek: Boolean,
    ): String {
        if (entryCount == 0) {
            return if (isCurrentWeek) "No entries logged yet this week." else "No entries were logged this week."
        }
        val verb = if (isCurrentWeek) "So far this week you've written" else "You wrote"
        val entryWord = if (entryCount == 1) "entry" else "entries"
        val dayWord = if (activeDays == 1) "day" else "days"

        val parts = mutableListOf<String>()
        val volume = buildString {
            append("$verb $entryCount $entryWord across $activeDays $dayWord")
            if (totalWords > 0) {
                append(" ($totalWords words")
                if (prevWeekEntries > 0 && prevWeekWords > 0 && !isCurrentWeek) {
                    val diff = totalWords - prevWeekWords
                    when {
                        diff >= 80 -> append(", up from $prevWeekWords the week before")
                        diff <= -80 -> append(", down from $prevWeekWords the week before")
                    }
                }
                append(")")
            }
            if (meditationMinutes > 0) {
                append(", with ${meditationMinutes}m of calm")
            }
            append(".")
        }
        parts += volume

        val toneAndThemes = buildString {
            if (topMoods.isNotEmpty()) {
                val moodNames = topMoods.take(2).map { it.first.label.lowercase(Locale.US) }
                append("Your tone leaned ")
                append(moodNames.joinToString(" and "))
                if (topTags.isNotEmpty()) {
                    append(", centered around ")
                    append(topTags.take(3).joinToString(", ") { "#${it.first}" })
                }
                append(".")
            } else if (topTags.isNotEmpty()) {
                append("Recurring themes included ")
                append(topTags.take(3).joinToString(", ") { "#${it.first}" })
                append(".")
            }
        }
        if (toneAndThemes.isNotBlank()) parts += toneAndThemes

        return parts.joinToString(" ")
    }

    /**
     * Pure local extractive highlight selector:
     * Splits week entries into clean sentences, scores each sentence using local keyword
     * salience + reflective/emotional markers + starred-entry boost + ideal readability length,
     * and returns up to 4 diverse verbatim moments (at most 1 per entry when multiple entries exist).
     */
    private fun extractLocalHighlights(weekEntries: List<JournalEntry>): List<WeeklySummaryHighlight> {
        if (weekEntries.isEmpty()) return emptyList()

        // Compute term frequency across the week's entries (excluding stop words)
        val termFreq = HashMap<String, Int>()
        for (entry in weekEntries) {
            val words = tokenizeWords("${entry.title} ${entry.body}")
            for (w in words) {
                termFreq[w] = (termFreq[w] ?: 0) + 1
            }
        }

        data class ScoredSentence(
            val entry: JournalEntry,
            val sentence: String,
            val score: Double,
        )

        val candidates = mutableListOf<ScoredSentence>()
        val dowFmt = SimpleDateFormat("EEE, MMM d", Locale.US)

        for (entry in weekEntries) {
            val cleanBody = entry.body
                .replace(Regex("""!\[[^\]]*]\([^)]+\)"""), " ")
                .replace(Regex("""\[[^\]]+]\([^)]+\)"""), " ")
                .replace("\r\n", "\n")
                .trim()
            if (cleanBody.isBlank()) {
                if (entry.title.isNotBlank()) {
                    candidates += ScoredSentence(
                        entry = entry,
                        sentence = entry.title.trim(),
                        score = if (entry.starred) 6.0 else 2.5,
                    )
                }
                continue
            }

            val rawSentences = cleanBody
                .split(Regex("""(?<=[.!?])\s+|\n+"""))
                .map { it.trim().replace(Regex("\\s+"), " ") }
                .filter { it.length in 24..220 && !it.startsWith("#") && !it.startsWith("---") }

            val sentencesToScore = rawSentences.ifEmpty {
                listOf(cleanBody.replace('\n', ' ').trim().take(180))
            }

            sentencesToScore.forEachIndexed { idx, sent ->
                val tokens = tokenizeWords(sent)
                if (tokens.isEmpty()) return@forEachIndexed

                var score = 0.0
                // Favor sentences mentioning key recurring week words (capped so repetition doesn't dominate)
                val distinctTokens = tokens.distinct()
                for (tok in distinctTokens) {
                    val tf = termFreq[tok] ?: 1
                    score += if (tf >= 2) minOf(tf.toDouble(), 4.0) * 0.65 else 0.25
                }
                score /= kotlin.math.sqrt(distinctTokens.size.toDouble().coerceAtLeast(1.0))

                // Reflective / milestone vocabulary bonus
                val lower = sent.lowercase(Locale.US)
                if (REFLECTIVE_MARKERS.any { lower.contains(it) }) {
                    score += 1.6
                }

                // Starred entry & strong opening/closing sentence bonus
                if (entry.starred) score += 2.2
                if (idx == 0 || idx == sentencesToScore.lastIndex) score += 0.45

                // Ideal readable length on Light Phone screen (45..150 chars)
                if (sent.length in 45..155) score += 0.7

                candidates += ScoredSentence(entry, sent, score)
            }
        }

        val chosen = mutableListOf<ScoredSentence>()
        val usedEntryIds = mutableSetOf<Long>()
        val maxHighlights = minOf(4, maxOf(1, weekEntries.size))

        // Pass 1: pick best sentence per distinct entry
        for (cand in candidates.sortedByDescending { it.score }) {
            if (chosen.size >= maxHighlights) break
            if (cand.entry.id in usedEntryIds) continue
            if (chosen.any { it.sentence.equals(cand.sentence, ignoreCase = true) }) continue
            chosen += cand
            usedEntryIds += cand.entry.id
        }

        // Pass 2: if week had only 1–2 long entries, allow a second distinct highlight
        if (chosen.size < 2) {
            for (cand in candidates.sortedByDescending { it.score }) {
                if (chosen.size >= 2) break
                if (chosen.any { it.sentence.equals(cand.sentence, ignoreCase = true) }) continue
                chosen += cand
            }
        }

        return chosen
            .sortedBy { it.entry.createdAtEpochMs }
            .map { c ->
                val cal = Calendar.getInstance().apply {
                    set(Calendar.YEAR, c.entry.year)
                    set(Calendar.MONTH, (c.entry.month - 1).coerceIn(0, 11))
                    set(Calendar.DAY_OF_MONTH, c.entry.dayOfMonth.coerceIn(1, 31))
                    set(Calendar.HOUR_OF_DAY, 12)
                }
                WeeklySummaryHighlight(
                    entryId = c.entry.id,
                    dayLabel = dowFmt.format(cal.time),
                    entryTitle = c.entry.title.ifBlank { "Entry" },
                    quote = c.sentence,
                    starred = c.entry.starred,
                )
            }
    }

    private fun tokenizeWords(raw: String): List<String> =
        raw.lowercase(Locale.US)
            .split(Regex("[^a-z]+"))
            .filter { it.length >= 3 && it !in STOP_WORDS }

    private fun computeWeekContentHash(
        weekKey: String,
        entries: List<JournalEntry>,
        meditationMinutes: Int,
    ): String {
        val raw = buildString {
            append(weekKey).append('|').append(meditationMinutes)
            for (e in entries) {
                append('|').append(e.id)
                    .append(':').append(e.updatedAtEpochMs)
                    .append(':').append(e.body.length)
                    .append(':').append(e.mood.name)
                    .append(':').append(e.starred)
            }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
    }

    // -------------------------------------------------------------------------
    // Tier 2 (Optional, Quiet AI Reflection + Local Cache)
    // -------------------------------------------------------------------------

    suspend fun getCachedAiReflection(
        filesDir: File,
        weekKey: String,
        contentHash: String,
    ): CachedWeeklyAiReflection? = withContext(Dispatchers.IO) {
        val store = readCacheStore(filesDir)
        val cached = store.items[weekKey] ?: return@withContext null
        if (cached.contentHash == contentHash && cached.reflectionText.isNotBlank()) cached else null
    }

    suspend fun generateOrLoadAiReflection(
        filesDir: File,
        report: WeeklySummaryReport,
        settings: JournalSettings,
        forceRefresh: Boolean = false,
    ): Result<CachedWeeklyAiReflection> = withContext(Dispatchers.IO) {
        if (!settings.weeklySummaryAiEnabled || !TranscriptionService.isConfigured(settings)) {
            return@withContext Result.failure(IllegalStateException("AI Weekly Reflection is off."))
        }
        if (report.entries.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("No entries in this week."))
        }
        if (!forceRefresh) {
            getCachedAiReflection(filesDir, report.weekKey, report.contentHash)?.let {
                return@withContext Result.success(it)
            }
        }

        val prompt = buildAiReflectionPrompt(report)
        when (val res = TranscriptionService.generateWeeklyReflection(prompt, settings)) {
            is TranscriptionResult.Success -> {
                val parsed = parseAiReflectionResponse(
                    raw = res.text,
                    weekKey = report.weekKey,
                    contentHash = report.contentHash,
                )
                saveCacheEntry(filesDir, parsed)
                Result.success(parsed)
            }
            is TranscriptionResult.Error -> {
                Result.failure(IllegalStateException(res.message))
            }
        }
    }

    private fun buildAiReflectionPrompt(report: WeeklySummaryReport): String {
        val dayFmt = SimpleDateFormat("EEE, MMM d", Locale.US)
        val entriesBlock = buildString {
            var remainingChars = 8_500
            for (e in report.entries) {
                if (remainingChars <= 0) break
                val cal = Calendar.getInstance().apply {
                    set(Calendar.YEAR, e.year)
                    set(Calendar.MONTH, (e.month - 1).coerceIn(0, 11))
                    set(Calendar.DAY_OF_MONTH, e.dayOfMonth.coerceIn(1, 31))
                    set(Calendar.HOUR_OF_DAY, 12)
                }
                val header = buildString {
                    append("- ").append(dayFmt.format(cal.time))
                    if (e.title.isNotBlank()) append(" | ").append(e.title.trim())
                    if (e.mood != JournalMood.NONE) append(" (").append(e.mood.label).append(")")
                    if (e.starred) append(" [Starred]")
                    if (e.tags.isNotEmpty()) append(" ").append(e.tags.joinToString(" ") { "#$it" })
                }
                val bodySnippet = e.body.trim().take(minOf(1_200, remainingChars))
                append(header).append('\n')
                if (bodySnippet.isNotBlank()) {
                    append(bodySnippet).append("\n\n")
                    remainingChars -= bodySnippet.length
                }
            }
        }

        return """
            You are writing a calm, grounded, minimalist weekly journal reflection for a personal journal app.
            Week: ${report.rangeLabel}, ${report.yearLabel} (${report.entryCount} entries, ${report.totalWords} words, ${report.meditationMinutes}m meditation).

            Write in warm, plain, second-person prose ("You…") with zero fluff, zero cliches, and no markdown formatting.
            Return your response in this exact format:
            REFLECTION:
            <1-2 short, thoughtful paragraphs summarizing what mattered most this week, emotional shifts, and subtle patterns>
            PROMPTS:
            - <one concise reflection question for the coming week>
            - <one second concise reflection question for the coming week>

            Entries:
            $entriesBlock
        """.trimIndent()
    }

    internal fun parseAiReflectionResponse(
        raw: String,
        weekKey: String,
        contentHash: String,
    ): CachedWeeklyAiReflection {
        val cleaned = raw.trim().removePrefix("```").removeSuffix("```").trim()
        val reflectionLines = mutableListOf<String>()
        val prompts = mutableListOf<String>()
        var section = "REFLECTION"

        for (line in cleaned.lines()) {
            val t = line.trim()
            when {
                t.startsWith("REFLECTION:", ignoreCase = true) -> {
                    section = "REFLECTION"
                    val inline = t.substringAfter(':').trim()
                    if (inline.isNotEmpty()) reflectionLines += inline
                }
                t.startsWith("PROMPTS:", ignoreCase = true) -> {
                    section = "PROMPTS"
                }
                section == "PROMPTS" -> {
                    val q = t.removePrefix("-").removePrefix("•").removePrefix("*").trim()
                    if (q.length >= 8) prompts += q
                }
                else -> {
                    reflectionLines += line
                }
            }
        }

        val reflectionText = reflectionLines.joinToString("\n").trim().ifBlank { cleaned }
        return CachedWeeklyAiReflection(
            weekKey = weekKey,
            contentHash = contentHash,
            reflectionText = reflectionText,
            prompts = prompts.take(2),
            generatedAtEpochMs = System.currentTimeMillis(),
        )
    }

    private fun readCacheStore(filesDir: File): WeeklyAiCacheStore {
        val file = File(filesDir, AI_CACHE_FILE)
        if (!file.isFile) return WeeklyAiCacheStore()
        return runCatching {
            json.decodeFromString<WeeklyAiCacheStore>(file.readText(Charsets.UTF_8))
        }.getOrDefault(WeeklyAiCacheStore())
    }

    private fun saveCacheEntry(filesDir: File, entry: CachedWeeklyAiReflection) {
        val current = readCacheStore(filesDir).items.toMutableMap()
        current[entry.weekKey] = entry
        val file = File(filesDir, AI_CACHE_FILE)
        val tmp = File(filesDir, ".$AI_CACHE_FILE.tmp")
        try {
            tmp.writeText(json.encodeToString(WeeklyAiCacheStore(current)), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /**
     * Formats a weekly summary into a clean journal entry body when the user taps "Save as Entry".
     */
    fun formatSummaryAsEntryBody(
        report: WeeklySummaryReport,
        aiReflection: CachedWeeklyAiReflection? = null,
    ): String = buildString {
        append(report.overviewParagraph).append("\n\n")
        if (aiReflection != null && aiReflection.reflectionText.isNotBlank()) {
            append(aiReflection.reflectionText.trim()).append("\n\n")
        }
        if (report.highlights.isNotEmpty()) {
            append("Key Moments\n")
            for (h in report.highlights) {
                append("• ").append(h.dayLabel).append(": \"").append(h.quote).append("\"\n")
            }
            append('\n')
        }
        if (aiReflection != null && aiReflection.prompts.isNotEmpty()) {
            append("Looking Ahead\n")
            for (p in aiReflection.prompts) {
                append("• ").append(p).append('\n')
            }
        }
    }.trim()
}
