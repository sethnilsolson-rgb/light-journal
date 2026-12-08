package com.setholson.journal

import com.setholson.journal.data.JOURNAL_EXPORT_JOB_KEY
import com.setholson.journal.data.JOURNAL_REPAIR_JOB_KEY
import com.setholson.journal.data.JournalEntryPoint
import com.setholson.journal.data.JournalUsbSync
import com.setholson.journal.ui.COMMON_MEDITATION_PRESETS
import com.setholson.journal.ui.MAX_CUSTOM_BREATH_CYCLES
import com.setholson.journal.ui.MAX_CUSTOM_MEDITATION_MINUTES
import com.setholson.journal.ui.SmoothWheelScrollEngine
import com.setholson.journal.ui.WheelMultiClickClassifier
import com.setholson.journal.ui.WheelPressDecision
import com.setholson.journal.ui.clampCustomBreathCycles
import com.setholson.journal.ui.clampCustomMeditationMinutes
import com.thelightphone.toolmanager.ClientLeafNode
import com.thelightphone.toolmanager.FileBrowserSpec
import com.thelightphone.toolmanager.JobSpec
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WellnessAndUsbTest {

    @Test
    fun commonMeditationPresetsIncludeBreathingCombosAnd25MinStillness() {
        assertTrue(COMMON_MEDITATION_PRESETS.size >= 6)
        assertTrue(COMMON_MEDITATION_PRESETS.any { it.breathCycles > 0 && it.meditationMinutes > 0 })
        assertTrue(COMMON_MEDITATION_PRESETS.any { it.meditationMinutes == 25 })
        COMMON_MEDITATION_PRESETS.forEach { preset ->
            assertTrue(preset.totalSeconds() > 0, "Preset ${preset.id} must have positive duration")
        }
    }

    @Test
    fun customMeditationMinutesAndCyclesClampCleanly() {
        assertEquals(0, clampCustomMeditationMinutes(-5))
        assertEquals(25, clampCustomMeditationMinutes(25))
        assertEquals(47, clampCustomMeditationMinutes(47))
        assertEquals(MAX_CUSTOM_MEDITATION_MINUTES, clampCustomMeditationMinutes(999))

        assertEquals(1, clampCustomBreathCycles(0))
        assertEquals(12, clampCustomBreathCycles(12))
        assertEquals(MAX_CUSTOM_BREATH_CYCLES, clampCustomBreathCycles(100))
    }

    @Test
    fun journalEntryPointManifestExposesImportBackupAndExportJob() {
        val manifest = JournalEntryPoint.getToolManagerManifest()
        assertEquals("Journal", manifest.title)
        val leaves = manifest.roots.filterIsInstance<ClientLeafNode>()
        val browsers = leaves.mapNotNull { it.spec as? FileBrowserSpec }
        val jobs = leaves.mapNotNull { it.spec as? JobSpec }

        assertTrue(browsers.any { it.path == "import" })
        assertTrue(browsers.any { it.path == "entries" })
        assertTrue(leaves.any { (it.spec as? FileBrowserSpec)?.path == "entries" && it.canBeBackedUp })
        assertTrue(jobs.any { it.path == JOURNAL_EXPORT_JOB_KEY })
        assertTrue(jobs.any { it.path == JOURNAL_REPAIR_JOB_KEY })
    }

    @Test
    fun usbSharedDirectoriesResolveUnderFilesShared() {
        val tmp = createTempDirectory("journal-usb-test").toFile()
        try {
            val importDir = JournalUsbSync.importDir(tmp)
            val entriesDir = JournalUsbSync.entriesBackupDir(tmp)
            assertTrue(importDir.isDirectory)
            assertTrue(entriesDir.isDirectory)
            assertEquals(File(File(tmp, "shared"), "import").canonicalPath, importDir.canonicalPath)
            assertEquals(File(File(tmp, "shared"), "entries").canonicalPath, entriesDir.canonicalPath)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun journalWheelClassifierAndSmoothScrollWorkDeterministically() {
        val c = WheelMultiClickClassifier()
        assertTrue(c.onPress(100L) is WheelPressDecision.ScheduleSingle)
        assertTrue(c.onPress(250L) is WheelPressDecision.ScheduleDouble)
        assertEquals(WheelPressDecision.TriggerTripleNow, c.onPress(400L))

        val engine = SmoothWheelScrollEngine()
        var now = 1000L
        repeat(12) { i ->
            engine.onPulse(1, now, engine.currentPx, 10_000f, 32f, isGliding = i > 0, accelerationEnabled = true)
            now += 55L
        }
        assertTrue(engine.targetPx > 800f, "Expected Spin-to-Fly acceleration, got ${engine.targetPx}")
    }
}
