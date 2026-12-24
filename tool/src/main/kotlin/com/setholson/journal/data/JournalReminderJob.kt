package com.setholson.journal.data

import com.setholson.journal.model.JournalSettings
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.sdk.LightJobState
import com.thelightphone.sdk.LightWork
import com.thelightphone.sdk.SealedLightContext
import java.util.Calendar
import java.util.Locale
import kotlin.time.Duration.Companion.minutes

const val JOURNAL_REMINDER_JOB_KEY = "journal-daily-reminders"
const val ALERT_ID_JOURNAL = "journal-daily"
const val ALERT_ID_MEDITATION = "meditation-daily"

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
 * Uses a 4-hour grace window `[target, target + 240 min]` (including midnight wraparound for
 * late-evening reminders delayed past 12:00 AM by Android Doze) so:
 * - If Android Doze delays WorkManager while the screen is off, the reminder still fires
 *   reliably on the next maintenance wakeup.
 * - If the user enables an 8:00 AM reminder at 9:00 PM, it will NOT falsely fire at 9:00 PM.
 * - Each reminder fires at most once per scheduled calendar date (`lastJournalReminderDate` /
 *   `lastMeditationReminderDate`).
 */
fun evaluateDueReminders(
    settings: JournalSettings,
    nowMinutesOfDay: Int,
    todayIso: String,
    yesterdayIso: String? = null,
    graceWindowMinutes: Int = 240,
): DueReminderEvaluation {
    var next = settings
    var journalDue = false
    var meditationDue = false

    fun matchedDateKey(targetMinutes: Int, lastFiredDate: String): String? {
        val elapsedToday = nowMinutesOfDay - targetMinutes
        if (elapsedToday in 0..graceWindowMinutes && lastFiredDate != todayIso) {
            return todayIso
        }
        // Midnight wraparound: e.g. 11:15 PM reminder delayed by Doze to 12:10 AM
        if (yesterdayIso != null && lastFiredDate != yesterdayIso) {
            val elapsedFromYesterday = (nowMinutesOfDay + 1440) - targetMinutes
            if (elapsedFromYesterday in 0..graceWindowMinutes) {
                return yesterdayIso
            }
        }
        return null
    }

    if (settings.journalReminderEnabled) {
        val target = settings.journalReminderHour * 60 + settings.journalReminderMinute
        val fireDate = matchedDateKey(target, settings.lastJournalReminderDate)
        if (fireDate != null) {
            journalDue = true
            next = next.copy(lastJournalReminderDate = fireDate)
        }
    }

    if (settings.meditationReminderEnabled) {
        val target = settings.meditationReminderHour * 60 + settings.meditationReminderMinute
        val fireDate = matchedDateKey(target, settings.lastMeditationReminderDate)
        if (fireDate != null) {
            meditationDue = true
            next = next.copy(lastMeditationReminderDate = fireDate)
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
        val repo = JournalRepository.open(ctx)
        val settings = repo.getSettings()
        val now = Calendar.getInstance()
        val todayIso = JournalRepository.dateIsoOf(now)
        val yesterdayCal = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        val yesterdayIso = JournalRepository.dateIsoOf(yesterdayCal)
        val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)

        val eval = evaluateDueReminders(
            settings = settings,
            nowMinutesOfDay = nowMinutes,
            todayIso = todayIso,
            yesterdayIso = yesterdayIso,
        )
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

            // Fire LightOS system notification (guaranteed screen-off buzz even from cold worker)
            // + Alarm-channel chime/haptics while holding WorkManager's partial wake lock.
            ReminderAlarmController.triggerReminderAlertAndWait(
                filesDir = ctx.filesDir,
                playChime = settings.meditationChimeSound,
                vibrate = settings.meditationVibrate,
                notifications = ctx.notifications,
                notificationTitle = title,
                notificationText = text,
            )
        }
    }
    LightJobResult.Success(outputData = emptyMap(), outputFilePath = null, message = "checked")
}

/**
 * Computes the next epoch-millisecond trigger time for a daily [hour24]:[minute] reminder.
 * Advances to tomorrow when today's date already fired ([lastFiredDateIso]) or today's target
 * clock time has already passed.
 */
fun computeNextReminderTriggerMillis(
    hour24: Int,
    minute: Int,
    lastFiredDateIso: String = "",
    now: Calendar = Calendar.getInstance(),
): Long {
    val todayIso = JournalRepository.dateIsoOf(now)
    val target = (now.clone() as Calendar).apply {
        set(Calendar.HOUR_OF_DAY, hour24.coerceIn(0, 23))
        set(Calendar.MINUTE, minute.coerceIn(0, 59))
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    if (lastFiredDateIso == todayIso || target.timeInMillis <= now.timeInMillis + 15_000L) {
        target.add(Calendar.DAY_OF_YEAR, 1)
    }
    return target.timeInMillis
}

object JournalReminderScheduler {
    /**
     * Schedules exact daily alerts via Light SDK's `LightNotifications.schedule` (`AlarmManager`
     * + `LightAlertReceiver` boot restore) so there is ZERO 15-minute background polling while
     * idle. Falls back gracefully to WorkManager only if exact alerts are unavailable.
     */
    suspend fun sync(
        lightContext: SealedLightContext,
        settings: JournalSettings,
        forceUpdate: Boolean = false,
    ) {
        val notifications = lightContext.notifications
        val canUseExactAlerts = runCatching { notifications.canScheduleExactAlerts() }.getOrDefault(false)

        if (canUseExactAlerts) {
            // Stop legacy 15-minute WorkManager polling completely (zero periodic battery drain)
            runCatching { LightWork.cancel(lightContext, JOURNAL_REMINDER_JOB_KEY) }

            if (settings.journalReminderEnabled) {
                val triggerMs = computeNextReminderTriggerMillis(
                    hour24 = settings.journalReminderHour,
                    minute = settings.journalReminderMinute,
                    lastFiredDateIso = settings.lastJournalReminderDate,
                )
                val targetCal = Calendar.getInstance().apply { timeInMillis = triggerMs }
                val prompt = JournalPrompts.promptForDate(
                    targetCal.get(Calendar.YEAR),
                    targetCal.get(Calendar.MONTH) + 1,
                    targetCal.get(Calendar.DAY_OF_MONTH),
                )
                val clock = formatReminderClock(settings.journalReminderHour, settings.journalReminderMinute)
                runCatching {
                    notifications.schedule(
                        id = ALERT_ID_JOURNAL,
                        triggerAtMillis = triggerMs,
                        title = "Time to Journal",
                        text = "$clock · ${prompt.text}",
                    )
                }
            } else {
                runCatching { notifications.cancel(ALERT_ID_JOURNAL) }
            }

            if (settings.meditationReminderEnabled) {
                val triggerMs = computeNextReminderTriggerMillis(
                    hour24 = settings.meditationReminderHour,
                    minute = settings.meditationReminderMinute,
                    lastFiredDateIso = settings.lastMeditationReminderDate,
                )
                val clock = formatReminderClock(settings.meditationReminderHour, settings.meditationReminderMinute)
                runCatching {
                    notifications.schedule(
                        id = ALERT_ID_MEDITATION,
                        triggerAtMillis = triggerMs,
                        title = "Time to Meditate",
                        text = "$clock · Take a few quiet minutes to breathe or meditate.",
                    )
                }
            } else {
                runCatching { notifications.cancel(ALERT_ID_MEDITATION) }
            }
            return
        }

        // Fallback if exact alerts are not permitted on a non-LightOS environment
        if (settings.journalReminderEnabled || settings.meditationReminderEnabled) {
            if (!forceUpdate) {
                val state = runCatching {
                    LightWork.getState(lightContext, JOURNAL_REMINDER_JOB_KEY)
                }.getOrNull()
                if (state is LightJobState.Enqueued || state is LightJobState.Running) {
                    return
                }
            }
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
