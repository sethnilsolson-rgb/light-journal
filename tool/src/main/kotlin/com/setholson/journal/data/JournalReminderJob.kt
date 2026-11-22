package com.setholson.journal.data

import android.annotation.SuppressLint
import com.setholson.journal.db.JournalDatabase
import com.setholson.journal.model.JournalSettings
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.sdk.LightWork
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.buildDatabase
import java.util.Calendar
import kotlin.time.Duration.Companion.minutes

const val JOURNAL_REMINDER_JOB_KEY = "journal-daily-reminders"

@SuppressLint("MissingPermission")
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
        var settings = repo.getSettings()
        val now = Calendar.getInstance()
        val todayIso = JournalRepository.dateIsoOf(now)
        val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        var changed = false

        if (settings.journalReminderEnabled && settings.lastJournalReminderDate != todayIso) {
            val targetMinutes = settings.journalReminderHour * 60 + settings.journalReminderMinute
            if (nowMinutes >= targetMinutes && !repo.hasEntryToday(now)) {
                val prompt = JournalPrompts.promptForDate(
                    now.get(Calendar.YEAR),
                    now.get(Calendar.MONTH) + 1,
                    now.get(Calendar.DAY_OF_MONTH),
                )
                ctx.notifications.post(
                    title = "Time to Journal",
                    text = prompt.text,
                )
                settings = settings.copy(lastJournalReminderDate = todayIso)
                changed = true
            }
        }

        if (settings.meditationReminderEnabled && settings.lastMeditationReminderDate != todayIso) {
            val targetMinutes = settings.meditationReminderHour * 60 + settings.meditationReminderMinute
            if (nowMinutes >= targetMinutes && !repo.hasWellnessSessionToday(now)) {
                ctx.notifications.post(
                    title = "Quiet Moment",
                    text = "Take a few unhurried minutes to breathe or meditate.",
                )
                settings = settings.copy(lastMeditationReminderDate = todayIso)
                changed = true
            }
        }

        if (changed) {
            repo.saveSettings(settings)
        }
    }
    LightJobResult.Success(outputData = emptyMap(), outputFilePath = null, message = "checked")
}

object JournalReminderScheduler {
    /**
     * Schedules a lightweight periodic reminder check ONLY if at least one reminder is enabled.
     * Cancels all background work immediately when reminders are turned off (zero battery drain).
     */
    fun sync(lightContext: SealedLightContext, settings: JournalSettings) {
        if (settings.journalReminderEnabled || settings.meditationReminderEnabled) {
            LightWork.enqueuePeriodic(
                lightContext = lightContext,
                jobKey = JOURNAL_REMINDER_JOB_KEY,
                repeatInterval = 30.minutes,
            )
        } else {
            LightWork.cancel(lightContext, JOURNAL_REMINDER_JOB_KEY)
        }
    }
}
