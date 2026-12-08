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
    val customTags: List<String> = emptyList(),
    val githubRepo: String = "",
    val githubBranch: String = "main",
    val githubFolder: String = "entries",
    val githubToken: String = "",
    val githubAutoSync: Boolean = true,
    val githubLastSyncEpochMs: Long = 0L,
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

data class ImportReport(
    val entriesImported: Int,
    val photosImported: Int,
    val skippedDuplicates: Int,
    val sourceLabel: String,
    val audioImported: Int = 0,
)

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
