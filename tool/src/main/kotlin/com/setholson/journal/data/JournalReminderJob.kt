package com.setholson.journal.data

import com.setholson.journal.db.JournalDatabase
import com.setholson.journal.model.JournalSettings
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.sdk.LightWork
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.buildDatabase
import java.util.Calendar
import java.util.Locale
import kotlin.time.Duration.Companion.minutes

const val JOURNAL_REMINDER_JOB_KEY = "journal-daily-reminders"

/**
 * Pure evaluation result for unit testing daily scheduled reminders.
 */
data class DueReminderEvaluation(
    val journalDue: Boolean,
    val meditationDue: Boolean,
    val updatedSettings: JournalSettings,
) {
    val anyDue: Boolean get() = journalDue || meditationDue
}

/**
 * Evaluates whether scheduled daily Journal and/or Meditation reminders should fire now.
 *
 * Uses a 3-hour grace window `[target, target + 180 min]` so:
 * - If Android Doze delays WorkManager by 15–45 minutes while the screen is off, the
 *   reminder still fires reliably once the phone wakes briefly.
 * - If the user enables an 8:00 AM reminder at 9:00 PM, it will NOT falsely fire at 9:00 PM.
 * - Each reminder fires at most once per calendar date (`lastJournalReminderDate` /
 *   `lastMeditationReminderDate`).
 */
fun evaluateDueReminders(
    settings: JournalSettings,
    nowMinutesOfDay: Int,
    todayIso: String,
    graceWindowMinutes: Int = 180,
): DueReminderEvaluation {
    var next = settings
    var journalDue = false
    var meditationDue = false

    if (settings.journalReminderEnabled && settings.lastJournalReminderDate != todayIso) {
        val target = settings.journalReminderHour * 60 + settings.journalReminderMinute
        val elapsed = nowMinutesOfDay - target
        if (elapsed in 0..graceWindowMinutes) {
            journalDue = true
            next = next.copy(lastJournalReminderDate = todayIso)
        }
    }

    if (settings.meditationReminderEnabled && settings.lastMeditationReminderDate != todayIso) {
        val target = settings.meditationReminderHour * 60 + settings.meditationReminderMinute
        val elapsed = nowMinutesOfDay - target
        if (elapsed in 0..graceWindowMinutes) {
            meditationDue = true
            next = next.copy(lastMeditationReminderDate = todayIso)
        }
    }

    return DueReminderEvaluation(
        journalDue = journalDue,
        meditationDue = meditationDue,
        updatedSettings = next,
    )
}

private fun formatReminderClock(hour24: Int, minute: Int): String {
    val amPm = if (hour24 < 12) "AM" else "PM"
    val h = when {
        hour24 == 0 -> 12
        hour24 > 12 -> hour24 - 12
        else -> hour24
    }
    return String.format(Locale.US, "%d:%02d %s", h, minute, amPm)
}

@LightJob(JOURNAL_REMINDER_JOB_KEY)
val journalReminderJobHandler: LightJobHandler = { ctx, _ ->
    runCatching {
        val repo = JournalRepository.getInstance(
            dbProvider = {
                ctx.buildDatabase(JournalDatabase::class.java, JournalRepository.DATABASE_NAME) {
                    fallbackToDestructiveMigration(true)
                }
            },
            filesDir = ctx.filesDir,
        )
        val settings = repo.getSettings()
        val now = Calendar.getInstance()
        val todayIso = JournalRepository.dateIsoOf(now)
        val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)

        val eval = evaluateDueReminders(settings, nowMinutes, todayIso)
        if (eval.anyDue) {
            val prompt = JournalPrompts.promptForDate(
                now.get(Calendar.YEAR),
                now.get(Calendar.MONTH) + 1,
                now.get(Calendar.DAY_OF_MONTH),
            )

            val (title, text, kind) = when {
                eval.journalDue && eval.meditationDue -> Triple(
                    "Time to Journal & Meditate",
                    "Take a quiet moment to breathe and write: ${prompt.text}",
                    "journal",
                )
                eval.journalDue -> {
                    val t = formatReminderClock(settings.journalReminderHour, settings.journalReminderMinute)
                    Triple("Time to Journal", "$t · ${prompt.text}", "journal")
                }
                else -> {
                    val t = formatReminderClock(settings.meditationReminderHour, settings.meditationReminderMinute)
                    Triple("Time to Meditate", "$t · Take a few quiet minutes to breathe or meditate.", "meditation")
                }
            }

            // Persist in-app banner first so opening Journal shows it immediately
            repo.saveSettings(
                eval.updatedSettings.copy(
                    lastReminderBannerTitle = title,
                    lastReminderBannerBody = text,
                    lastReminderBannerKind = kind,
                ),
            )

            // Suspend while playing ~30s gentle alarm chime + pulsing alarm vibration so
            // WorkManager holds the partial wake lock for the full 30s while the phone is off.
            ReminderAlarmController.triggerReminderAlertAndWait(
                filesDir = ctx.filesDir,
                playChime = settings.meditationChimeSound,
                vibrate = settings.meditationVibrate,
            )
        }
    }
    LightJobResult.Success(outputData = emptyMap(), outputFilePath = null, message = "checked")
}

object JournalReminderScheduler {
    /**
     * Schedules a lightweight 15-minute periodic WorkManager check (persisted across
     * screen-off and device reboots) ONLY when at least one daily reminder is enabled.
     * Cancels all background work immediately when both reminders are OFF (zero battery drain).
     */
    fun sync(lightContext: SealedLightContext, settings: JournalSettings) {
        if (settings.journalReminderEnabled || settings.meditationReminderEnabled) {
            LightWork.enqueuePeriodic(
                lightContext = lightContext,
                jobKey = JOURNAL_REMINDER_JOB_KEY,
                repeatInterval = 15.minutes,
            )
        } else {
            LightWork.cancel(lightContext, JOURNAL_REMINDER_JOB_KEY)
        }
    }
}
