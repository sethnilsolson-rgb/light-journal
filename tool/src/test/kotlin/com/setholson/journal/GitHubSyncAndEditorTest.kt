package com.setholson.journal

import com.setholson.journal.data.JournalGitHubSync
import com.setholson.journal.data.JournalGitHubSyncSummary
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.setholson.journal.model.JournalSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubSyncAndEditorTest {

    @Test
    fun formatAndParseEntryMarkdown_roundTripsAllFieldsAndPreservesLocalAttachments() {
        val original = JournalEntry(
            id = 42L,
            externalId = "lj-12ab34cd",
            createdAtEpochMs = 1796684400000L,
            updatedAtEpochMs = 1796685000000L,
            year = 2026,
            month = 12,
            dayOfMonth = 7,
            title = "Quiet Morning: Snow & Gratitude",
            body = "Woke up early before sunrise.\n\nFelt peaceful walking outside.",
            mood = JournalMood.GRATEFUL,
            tags = listOf("gratitude", "morning", "family"),
            locationName = "Provo, UT",
            weatherSummary = "34°F Clear",
            circumstances = "Quiet Morning",
            photoFiles = listOf("photo_1.jpg"),
            audioFiles = listOf("memo_1.m4a"),
            starred = true,
            sourceApp = "Light Journal",
        )

        val markdown = JournalGitHubSync.formatEntryMarkdown(original)
        val parsed = JournalGitHubSync.parseEntryMarkdown(
            relPath = "2026-12-07_lj-12ab34cd.md",
            rawContent = markdown,
            existingEntry = original,
        )

        assertEquals(42L, parsed.id)
        assertEquals("lj-12ab34cd", parsed.externalId)
        assertEquals("Quiet Morning: Snow & Gratitude", parsed.title)
        assertEquals("Woke up early before sunrise.\n\nFelt peaceful walking outside.", parsed.body)
        assertEquals(JournalMood.GRATEFUL, parsed.mood)
        assertEquals(listOf("gratitude", "morning", "family"), parsed.tags)
        assertEquals("Provo, UT", parsed.locationName)
        assertEquals("34°F Clear", parsed.weatherSummary)
        assertEquals("Quiet Morning", parsed.circumstances)
        assertTrue(parsed.starred)
        assertEquals(listOf("photo_1.jpg"), parsed.photoFiles)
        assertEquals(listOf("memo_1.m4a"), parsed.audioFiles)
    }

    @Test
    fun parseEntryMarkdown_handlesPlainMarkdownWithoutFrontmatter() {
        val raw = "# Sunday Reflection\n\nTyped this from a laptop browser tab while traveling.\n"
        val parsed = JournalGitHubSync.parseEntryMarkdown("2026-12-06_sunday-reflection.md", raw)

        assertEquals("Sunday Reflection", parsed.title)
        assertEquals("Typed this from a laptop browser tab while traveling.", parsed.body)
        assertEquals(2026, parsed.year)
        assertEquals(12, parsed.month)
        assertEquals(6, parsed.dayOfMonth)
        assertEquals("gh:2026-12-06_sunday-reflection", parsed.externalId)
    }

    @Test
    fun gitBlobSha_matchesStandardGitSha1() {
        // Git hash-object for "hello\n" is ce013625030ba8dba906f756967f9e9ca394464a
        val sha = JournalGitHubSync.gitBlobSha("hello\n".toByteArray(Charsets.UTF_8))
        assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", sha)
    }

    @Test
    fun configAndAutoSyncThrottling_workAsExpected() {
        val empty = JournalSettings()
        assertFalse(JournalGitHubSync.isConfigured(empty))
        assertFalse(JournalGitHubSync.shouldAutoSync(empty, 1_000_000L))

        val configured = JournalSettings(
            githubRepo = "https://github.com/seth/my-journal.git",
            githubToken = "github_pat_1234567890abcdef",
            githubAutoSync = true,
            githubLastSyncEpochMs = 1_000_000L,
        )
        assertEquals("seth/my-journal", JournalGitHubSync.normalizeRepoSlug(configured.githubRepo))
        assertTrue(JournalGitHubSync.isConfigured(configured))
        assertFalse(JournalGitHubSync.shouldAutoSync(configured, 1_060_000L)) // only 1m elapsed
        assertTrue(JournalGitHubSync.shouldAutoSync(configured, 1_130_000L)) // > 2m elapsed
        assertEquals("gith…cdef", JournalGitHubSync.maskToken(configured.githubToken))
    }

    @Test
    fun syncSummaryFormatting_isConcise() {
        assertEquals("Up to date", JournalGitHubSyncSummary().toShortLine())
        assertEquals(
            "Synced (↓2 · ↑1)",
            JournalGitHubSyncSummary(pulled = 2, pushed = 1).toShortLine(),
        )
    }

    @Test
    fun sanitizeToken_stripsQuotesBearerPrefixAndWhitespace() {
        assertEquals(
            "github_pat_abc123XYZ",
            JournalGitHubSync.sanitizeToken("  \"Bearer github_pat_abc123XYZ\n\"  "),
        )
        assertEquals(
            "ghp_99887766",
            JournalGitHubSync.sanitizeToken("token ghp_9988\u200B7766 "),
        )
    }

    @Test
    fun uniqueRelativePathForEntry_disambiguatesLongExternalIdCollisions() {
        val longPrefix = "imported-journal-backup-2026-12-07-very-long-identifier"
        val e1 = JournalEntry(
            id = 10L,
            externalId = "${longPrefix}-one",
            createdAtEpochMs = 1796684400000L,
            updatedAtEpochMs = 1796684400000L,
            year = 2026,
            month = 12,
            dayOfMonth = 7,
        )
        val e2 = e1.copy(id = 11L, externalId = "${longPrefix}-two")
        val used = mutableSetOf<String>()
        val p1 = JournalGitHubSync.uniqueRelativePathForEntry(e1, e1.externalId, used)
        used += p1
        val p2 = JournalGitHubSync.uniqueRelativePathForEntry(e2, e2.externalId, used)
        assertFalse(p1 == p2)
        assertTrue(p2.endsWith("-e11.md"))
    }

    @Test
    fun stepCursorPosition_movesCleanlyAcrossLettersBoundariesAndSurrogatePairs() {
        val text = "Hi \uD83D\uDE0A!" // H(0) i(1) ' '(2) emoji(3..4) !(5), len = 6
        assertEquals(5, com.setholson.journal.ui.stepCursorPosition(text, 6, -1))
        assertEquals(3, com.setholson.journal.ui.stepCursorPosition(text, 5, -1)) // jumps whole emoji
        assertEquals(2, com.setholson.journal.ui.stepCursorPosition(text, 3, -1))
        assertEquals(0, com.setholson.journal.ui.stepCursorPosition(text, 2, -10)) // clamps at 0
        assertEquals(5, com.setholson.journal.ui.stepCursorPosition(text, 3, 1)) // jumps whole emoji forward
        assertEquals(6, com.setholson.journal.ui.stepCursorPosition(text, 5, 10)) // clamps at end
    }

    @Test
    fun wheelAccidentalBumpDetector_promptsOnRepeatedTinyBumpsWhileTyping() {
        val detector = com.setholson.journal.ui.WheelAccidentalBumpDetector()
        // 3 isolated 1-2 tick bumps interrupted by typing should not trigger yet
        assertFalse(detector.onWheelTick(1, 1_000L))
        assertFalse(detector.onTypingActivity(1_200L))
        assertFalse(detector.onWheelTick(1, 5_000L))
        assertFalse(detector.onWheelTick(1, 5_100L))
        assertFalse(detector.onTypingActivity(5_400L))
        assertFalse(detector.onWheelTick(1, 12_000L))
        assertFalse(detector.onTypingActivity(12_300L))
        // 4th tiny bump followed by typing triggers the quick toggle prompt
        assertFalse(detector.onWheelTick(1, 20_000L))
        assertTrue(detector.onTypingActivity(20_300L))
        // Dismissing for the session suppresses further prompts
        detector.dismissForSession()
        assertFalse(detector.onWheelTick(1, 25_000L))
        assertFalse(detector.onTypingActivity(25_200L))
    }

    @Test
    fun wheelAccidentalBumpDetector_ignoresIntentionalContinuousScrollingAndStaleBumps() {
        val detector = com.setholson.journal.ui.WheelAccidentalBumpDetector()
        // 2 small bumps followed by a deliberate 5-tick cursor roll resets suspicion
        assertFalse(detector.onWheelTick(1, 1_000L))
        assertFalse(detector.onTypingActivity(1_200L))
        assertFalse(detector.onWheelTick(1, 3_000L))
        assertFalse(detector.onTypingActivity(3_200L))
        assertFalse(detector.onWheelTick(1, 5_000L))
        assertFalse(detector.onWheelTick(1, 5_100L))
        assertFalse(detector.onWheelTick(1, 5_200L))
        assertFalse(detector.onWheelTick(1, 5_300L))
        assertFalse(detector.onWheelTick(1, 5_400L))
        assertFalse(detector.onTypingActivity(5_600L))
        // Stale bumps older than 45s expire before reaching threshold
        assertFalse(detector.onWheelTick(1, 10_000L))
        assertFalse(detector.onTypingActivity(10_200L))
        assertFalse(detector.onWheelTick(1, 60_000L))
        assertFalse(detector.onTypingActivity(60_200L))
        assertFalse(detector.onWheelTick(1, 70_000L))
        assertFalse(detector.onTypingActivity(70_200L))
        assertFalse(detector.onWheelTick(1, 80_000L))
        assertFalse(detector.onTypingActivity(80_200L))
    }
}
