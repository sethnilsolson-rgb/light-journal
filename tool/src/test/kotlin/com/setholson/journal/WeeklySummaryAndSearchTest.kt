package com.setholson.journal

import com.setholson.journal.data.JournalGitHubSync
import com.setholson.journal.data.WeeklySummaryEngine
import com.setholson.journal.data.computeNextReminderTriggerMillis
import com.setholson.journal.data.parseJournalSearchQuery
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class WeeklySummaryAndSearchTest {

    private fun entryOn(
        id: Long,
        year: Int,
        month: Int,
        day: Int,
        title: String = "",
        body: String = "",
        mood: JournalMood = JournalMood.NONE,
        tags: List<String> = emptyList(),
        starred: Boolean = false,
        location: String = "",
    ): JournalEntry {
        val cal = Calendar.getInstance().apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, 10)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return JournalEntry(
            id = id,
            createdAtEpochMs = cal.timeInMillis,
            updatedAtEpochMs = cal.timeInMillis,
            year = year,
            month = month,
            dayOfMonth = day,
            title = title,
            body = body,
            mood = mood,
            tags = tags,
            starred = starred,
            locationName = location,
        )
    }

    @Test
    fun contextSearchMatchesMonthAcrossYearsAndCombinedKeywords() {
        val dec2024 = entryOn(1, 2024, 12, 24, title = "Christmas Eve", body = "Quiet night with family.", tags = listOf("family"))
        val dec2025 = entryOn(2, 2025, 12, 10, title = "Snowy Walk", body = "Cold morning walk around the block.")
        val jul2025 = entryOn(3, 2025, 7, 4, title = "Summer Picnic", body = "Family barbecue in the park.", tags = listOf("family"))

        val qDec = parseJournalSearchQuery("december")
        assertTrue(qDec.matches(dec2024))
        assertTrue(qDec.matches(dec2025))
        assertFalse(qDec.matches(jul2025))

        val qDecFamily = parseJournalSearchQuery("december #family")
        assertTrue(qDecFamily.matches(dec2024))
        assertFalse(qDecFamily.matches(dec2025))
        assertFalse(qDecFamily.matches(jul2025))

        val qDec24 = parseJournalSearchQuery("dec 24")
        assertTrue(qDec24.matches(dec2024))
        assertFalse(qDec24.matches(dec2025))
    }

    @Test
    fun contextSearchMatchesWeekdayAndNumericDates() {
        // 2026-12-20 is a Sunday; 2026-12-21 is a Monday
        val sundayEntry = entryOn(1, 2026, 12, 20, title = "Sunday Morning", body = "Church and quiet reading.")
        val mondayEntry = entryOn(2, 2026, 12, 21, title = "Work Week", body = "Back at the desk.")

        val qSun = parseJournalSearchQuery("sunday")
        assertTrue(qSun.matches(sundayEntry))
        assertFalse(qSun.matches(mondayEntry))

        val qSlash = parseJournalSearchQuery("12/21")
        assertFalse(qSlash.matches(sundayEntry))
        assertTrue(qSlash.matches(mondayEntry))
    }

    @Test
    fun weeklySummaryComputesOnDeviceStatsAndHighlights() {
        // Sun Dec 13 - Sat Dec 19, 2026
        val e1 = entryOn(
            id = 1,
            year = 2026,
            month = 12,
            day = 14,
            title = "Quiet Monday",
            body = "I felt genuinely grateful for a slow start today. Finished the backyard cleanup before lunch.",
            mood = JournalMood.GRATEFUL,
            tags = listOf("home", "gratitude"),
            starred = true,
            location = "Home",
        )
        val e2 = entryOn(
            id = 2,
            year = 2026,
            month = 12,
            day = 17,
            title = "Evening Walk",
            body = "Took a peaceful walk after dinner and realized how much clearer my head feels without noise.",
            mood = JournalMood.PEACEFUL,
            tags = listOf("home", "outdoors"),
        )
        val prevWeek = entryOn(
            id = 3,
            year = 2026,
            month = 12,
            day = 8,
            title = "Earlier Note",
            body = "Short note.",
        )

        val now = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 24, 12, 0, 0)
        }
        val report = WeeklySummaryEngine.buildRecommendedHomeSummary(
            allEntries = listOf(e1, e2, prevWeek),
            wellnessSecondsByDate = mapOf("2026-12-14" to 600, "2026-12-17" to 900),
            now = now,
        )
        assertNotNull(report)
        assertEquals("2026-12-13", report!!.weekKey)
        assertEquals(2, report.entryCount)
        assertEquals(2, report.activeDays)
        assertEquals(25, report.meditationMinutes)
        assertEquals("home", report.topTags.first().first)
        assertTrue(report.highlights.isNotEmpty())
        assertTrue(report.overviewParagraph.contains("2 entries"))
    }

    @Test
    fun computeNextReminderTriggerAdvancesWhenPastOrFiredToday() {
        val now = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 24, 18, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        // 8:30 PM is still upcoming today
        val upcomingMs = computeNextReminderTriggerMillis(20, 30, lastFiredDateIso = "", now = now)
        val upcomingCal = Calendar.getInstance().apply { timeInMillis = upcomingMs }
        assertEquals(24, upcomingCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(20, upcomingCal.get(Calendar.HOUR_OF_DAY))

        // 7:30 AM already passed today -> schedules tomorrow (Dec 25)
        val pastMs = computeNextReminderTriggerMillis(7, 30, lastFiredDateIso = "", now = now)
        val pastCal = Calendar.getInstance().apply { timeInMillis = pastMs }
        assertEquals(25, pastCal.get(Calendar.DAY_OF_MONTH))

        // 8:30 PM already fired today -> schedules tomorrow (Dec 25)
        val firedMs = computeNextReminderTriggerMillis(20, 30, lastFiredDateIso = "2026-12-24", now = now)
        val firedCal = Calendar.getInstance().apply { timeInMillis = firedMs }
        assertEquals(25, firedCal.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun gitHubSyncHonorsEditedDateAndPreservesPrompt() {
        val original = entryOn(1, 2026, 12, 20, title = "Reflection", body = "Good day.")
            .copy(externalId = "lj-abc123", promptUsed = "What brought you peace today?")
        val md = JournalGitHubSync.formatEntryMarkdown(original)
        assertTrue(md.contains("prompt: What brought you peace today?"))

        // Simulate user editing YAML `date:` to Dec 18 while leaving `created_at` untouched
        val editedMd = md.replace("date: 2026-12-20", "date: 2026-12-18")
        val reparsed = JournalGitHubSync.parseEntryMarkdown("2026-12-20_lj-abc123.md", editedMd, existingEntry = original)
        assertEquals(2026, reparsed.year)
        assertEquals(12, reparsed.month)
        assertEquals(18, reparsed.dayOfMonth)
        assertEquals("What brought you peace today?", reparsed.promptUsed)
    }

    @Test
    fun lightToolTomlDoesNotEnableForegroundTakeoverAlertsCapability() {
        val candidates = listOf(
            java.io.File("lighttool.toml"),
            java.io.File("tool/lighttool.toml"),
        )
        val tomlFile = candidates.firstOrNull { it.exists() }
        assertNotNull("lighttool.toml must exist", tomlFile)
        val text = tomlFile!!.readText()
        assertFalse(
            "Journal must not declare capabilities = [\"alerts\"] so reminders never hijack the foreground screen",
            text.contains("\"alerts\""),
        )
    }
}
