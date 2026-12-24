package com.setholson.journal.model

import kotlinx.serialization.Serializable

enum class JournalMood(val label: String) {
    NONE("None"),
    GRATEFUL("Grateful"),
    PEACEFUL("Peaceful"),
    JOYFUL("Joyful"),
    REFLECTIVE("Reflective"),
    DETERMINED("Determined"),
    TIRED("Tired"),
    ANXIOUS("Anxious"),
}

enum class TranscriptionProvider(val id: String, val label: String) {
    GEMINI("GEMINI", "Gemini"),
    OPENAI("OPENAI", "OpenAI");

    companion object {
        fun fromId(raw: String): TranscriptionProvider =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: GEMINI
    }
}

val CIRCUMSTANCE_PRESETS: List<String> = listOf(
    "Quiet Morning",
    "Evening",
    "Home",
    "Work",
    "Outdoors",
    "With Family",
    "Church",
    "Travel",
    "Reading",
    "After Meditation",
)

@Serializable
data class JournalSettings(
    val defaultCity: String = "",
    val defaultLatitude: Double? = null,
    val defaultLongitude: Double? = null,
    val useCelsius: Boolean = false,
    val autoFetchWeather: Boolean = true,
    val journalReminderEnabled: Boolean = false,
    val journalReminderHour: Int = 20,
    val journalReminderMinute: Int = 30,
    val meditationReminderEnabled: Boolean = false,
    val meditationReminderHour: Int = 7,
    val meditationReminderMinute: Int = 30,
    val lastJournalReminderDate: String = "",
    val lastMeditationReminderDate: String = "",
    val meditationChimeSound: Boolean = true,
    val meditationVibrate: Boolean = true,
    val meditationStartTone: Boolean = true,
    val lastReminderBannerTitle: String = "",
    val lastReminderBannerBody: String = "",
    val lastReminderBannerKind: String = "",
    val transcriptionProvider: String = "GEMINI",
    val transcriptionApiKey: String = "",
    val customBreathPattern: String = "BOX",
    val customBreathCycles: Int = 3,
    val customMeditationMinutes: Int = 5,
    val showStatsOnHome: Boolean = false,
    val showPromptOnHome: Boolean = false,
    val autoTagEntries: Boolean = true,
    val wheelCursorEnabled: Boolean = true,
    val customTags: List<String> = emptyList(),
    val githubRepo: String = "",
    val githubBranch: String = "main",
    val githubFolder: String = "entries",
    val githubToken: String = "",
    val githubAutoSync: Boolean = true,
    val githubLastSyncEpochMs: Long = 0L,
    val githubLastSyncStatus: String = "",
    val weeklySummaryEnabled: Boolean = false,
    val weeklySummaryAiEnabled: Boolean = false,
)

enum class PendingTranscriptionStatus {
    QUEUED,
    TRANSCRIBING,
    READY,
    FAILED,
}

data class PendingTranscription(
    val id: Long = 0L,
    val photoFileName: String,
    val originalFileName: String = "",
    val status: PendingTranscriptionStatus = PendingTranscriptionStatus.QUEUED,
    val detectedDateIso: String = "",
    val title: String = "",
    val transcribedText: String = "",
    val errorMessage: String = "",
    val createdAtEpochMs: Long = System.currentTimeMillis(),
)

data class JournalEntry(
    val id: Long = 0L,
    val externalId: String = "",
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val year: Int,
    val month: Int, // 1..12
    val dayOfMonth: Int, // 1..31
    val title: String = "",
    val body: String = "",
    val promptUsed: String = "",
    val mood: JournalMood = JournalMood.NONE,
    val tags: List<String> = emptyList(),
    val locationName: String = "",
    val weatherSummary: String = "",
    val circumstances: String = "",
    val photoFiles: List<String> = emptyList(), // relative filenames in journal_photos/
    val audioFiles: List<String> = emptyList(), // relative filenames in journal_audio/
    val starred: Boolean = false,
    val sourceApp: String = "Light Journal",
)

data class JournalStats(
    val totalEntries: Int = 0,
    val currentStreakDays: Int = 0,
    val longestStreakDays: Int = 0,
    val totalMeditationMinutes: Int = 0,
    val entriesWithPhotos: Int = 0,
    val entriesWithAudio: Int = 0,
)

data class WeeklySummaryHighlight(
    val entryId: Long,
    val dayLabel: String,
    val entryTitle: String,
    val quote: String,
    val starred: Boolean = false,
)

data class WeeklySummaryReport(
    val weekKey: String, // e.g. "2026-12-13" (Sunday start ISO)
    val startDateIso: String,
    val endDateIso: String,
    val rangeLabel: String, // e.g. "Dec 13–19" or "Dec 28–Jan 3"
    val yearLabel: String, // e.g. "2026"
    val isCurrentWeek: Boolean,
    val entryCount: Int,
    val activeDays: Int,
    val totalWords: Int,
    val prevWeekEntries: Int,
    val prevWeekWords: Int,
    val audioCount: Int,
    val photoCount: Int,
    val starredCount: Int,
    val meditationMinutes: Int,
    val topMoods: List<Pair<JournalMood, Int>>,
    val moodArc: List<Pair<String, JournalMood>>, // e.g. [("Mon", GRATEFUL), ("Thu", PEACEFUL)]
    val topTags: List<Pair<String, Int>>,
    val topPlaces: List<String>,
    val overviewParagraph: String,
    val highlights: List<WeeklySummaryHighlight>,
    val contentHash: String,
    val entries: List<JournalEntry>,
)

data class ImportReport(
    val entriesImported: Int,
    val photosImported: Int,
    val skippedDuplicates: Int,
    val sourceLabel: String,
    val audioImported: Int = 0,
    val entriesRepaired: Int = 0,
)

data class JournalRepairReport(
    val giantEntriesRemoved: Int = 0,
    val readmeEntriesRemoved: Int = 0,
    val duplicatesMerged: Int = 0,
    val voiceMemosRelinked: Int = 0,
    val photosRelinked: Int = 0,
    val frontmatterCleaned: Int = 0,
    val standaloneVoiceStubsRemoved: Int = 0,
    val brokenAudioRemaining: Int = 0,
    val finalEntryCount: Int = 0,
) {
    val anythingChanged: Boolean
        get() = giantEntriesRemoved > 0 ||
            readmeEntriesRemoved > 0 ||
            duplicatesMerged > 0 ||
            voiceMemosRelinked > 0 ||
            photosRelinked > 0 ||
            frontmatterCleaned > 0 ||
            standaloneVoiceStubsRemoved > 0

    fun toSummaryLine(): String {
        val parts = buildList {
            if (giantEntriesRemoved > 0) add("removed $giantEntriesRemoved combined export")
            if (readmeEntriesRemoved > 0) add("removed $readmeEntriesRemoved README")
            if (duplicatesMerged > 0) add("merged $duplicatesMerged duplicate${if (duplicatesMerged == 1) "" else "s"}")
            if (voiceMemosRelinked > 0) add("relinked $voiceMemosRelinked voice memo${if (voiceMemosRelinked == 1) "" else "s"}")
            if (photosRelinked > 0) add("relinked $photosRelinked photo${if (photosRelinked == 1) "" else "s"}")
            if (frontmatterCleaned > 0) add("cleaned $frontmatterCleaned formatted note${if (frontmatterCleaned == 1) "" else "s"}")
            if (standaloneVoiceStubsRemoved > 0 && voiceMemosRelinked == 0) {
                add("cleaned $standaloneVoiceStubsRemoved voice stub${if (standaloneVoiceStubsRemoved == 1) "" else "s"}")
            }
        }
        return when {
            parts.isEmpty() && brokenAudioRemaining == 0 ->
                "Journal looks clean ($finalEntryCount entries)."
            parts.isEmpty() ->
                "No duplicates found. $brokenAudioRemaining missing voice file${if (brokenAudioRemaining == 1) "" else "s"} — re-upload your backup .zip to restore."
            brokenAudioRemaining > 0 ->
                "Repaired: ${parts.joinToString(", ")}. ($brokenAudioRemaining voice file${if (brokenAudioRemaining == 1) "" else "s"} still missing — re-upload your backup .zip to restore.)"
            else ->
                "Repaired: ${parts.joinToString(", ")}. ($finalEntryCount clean entries)"
        }
    }
}

data class CitySearchResult(
    val displayName: String,
    val latitude: Double,
    val longitude: Double,
)

enum class BreathingPattern(
    val label: String,
    val shortLabel: String,
    val subtitle: String,
    val inhaleSec: Int,
    val holdAfterInhaleSec: Int,
    val exhaleSec: Int,
    val holdAfterExhaleSec: Int,
) {
    BOX("Box 4-4-4-4", "Box", "Steady focus", 4, 4, 4, 4),
    CALM_478("Calm 4-7-8", "4-7-8", "Relax", 4, 7, 8, 0),
    DEEP_55("Deep 5-5", "5-5", "Centering", 5, 0, 5, 0);

    fun phases(): List<Pair<String, Int>> = buildList {
        add("Inhale" to inhaleSec)
        if (holdAfterInhaleSec > 0) add("Hold" to holdAfterInhaleSec)
        add("Exhale" to exhaleSec)
        if (holdAfterExhaleSec > 0) add("Hold" to holdAfterExhaleSec)
    }

    fun cycleDurationSec(): Int =
        inhaleSec + holdAfterInhaleSec + exhaleSec + holdAfterExhaleSec

    companion object {
        fun fromIdOrNull(raw: String): BreathingPattern? =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
    }
}
