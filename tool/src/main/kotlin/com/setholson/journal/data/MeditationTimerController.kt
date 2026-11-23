package com.setholson.journal.data

import com.setholson.journal.model.BreathingPattern
import com.setholson.journal.model.JournalSettings
import com.thelightphone.sdk.LightVibrationUsage
import com.thelightphone.sdk.LightVibrationWaveform
import com.thelightphone.sdk.LightVibrator
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.audio.LightAudioItem
import com.thelightphone.sdk.audio.LightAudioPlayback
import com.thelightphone.sdk.audio.LightAudioPlayer
import com.thelightphone.sdk.audio.LightAudioPlayerAvailability
import com.thelightphone.sdk.audio.LightAudioSource
import com.thelightphone.sdk.audio.LightAudioUsage
import com.thelightphone.sdk.audio.LightMediaMetadata
import com.thelightphone.sdk.audio.LightPlayerSpec
import com.thelightphone.sdk.vibrationAmplitudesOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

/**
 * A single timed segment inside a screen-off meditation or breathing→meditation routine.
 * [breathCue] triggers a distinct LightVibrator pulse when the segment begins, even while
 * the phone screen is locked.
 */
data class MeditationQueueSegment(
    val durationSec: Int,
    val phaseLabel: String,
    val breathCue: String? = null, // "Inhale", "Hold", "Exhale", "TRANSITION", or null
)

/**
 * Process-scoped Meditation Timer & Custom Breathing-to-Meditation Routine Controller
 * backed by Light SDK Detached Audio (`LightAudioService`).
 *
 * Continues running seamlessly when the phone screen is turned off:
 * - Fires distinct `LightVibrator` (`LightVibrationUsage.Alarm`) breath-phase pulses
 *   during breathing cycles.
 * - Transitions gently into silent meditation.
 * - Chimes and/or vibrates on completion and logs the mindfulness session.
 */
object MeditationTimerController {

    private const val END_CHIME_ITEM_ID = "journal_meditation_end_chime"
    private const val END_SILENT_ITEM_ID = "journal_meditation_end_silent"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _selectedMinutes = MutableStateFlow(5)
    val selectedMinutes: StateFlow<Int> = _selectedMinutes.asStateFlow()

    private val _remainingSeconds = MutableStateFlow(5 * 60)
    val remainingSeconds: StateFlow<Int> = _remainingSeconds.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isCompleted = MutableStateFlow(false)
    val isCompleted: StateFlow<Boolean> = _isCompleted.asStateFlow()

    private val _activePhaseLabel = MutableStateFlow("")
    val activePhaseLabel: StateFlow<String> = _activePhaseLabel.asStateFlow()

    private val _isCustomSession = MutableStateFlow(false)
    val isCustomSession: StateFlow<Boolean> = _isCustomSession.asStateFlow()

    private var player: LightAudioPlayer? = null
    private var monitorJob: Job? = null
    private var stopAfterChimeJob: Job? = null
    private var activePlannedSeconds: Int = 5 * 60
    private var activeSessionTitle: String = "Meditation"
    private var endItemIndex: Int = -1
    private var activeSegments: List<MeditationQueueSegment> = emptyList()
    private var lastCuedSegmentIndex: Int = -1
    private var activeSettings: JournalSettings = JournalSettings()
    private val completionHandled = AtomicBoolean(false)

    private var latestVibrator: LightVibrator? = null
    private var latestLightContext: SealedLightContext? = null
    private var latestRepository: JournalRepository? = null

    private val startCueWaveform = LightVibrationWaveform(
        durations = listOf(90.milliseconds, 70.milliseconds, 110.milliseconds),
        amplitudes = vibrationAmplitudesOf(180, 0, 210),
    )

    private val pauseCueWaveform = LightVibrationWaveform(
        durations = listOf(75.milliseconds),
        amplitudes = vibrationAmplitudesOf(165),
    )

    private val inhaleCueWaveform = LightVibrationWaveform(
        durations = listOf(85.milliseconds, 55.milliseconds, 115.milliseconds),
        amplitudes = vibrationAmplitudesOf(180, 0, 225),
    )

    private val holdCueWaveform = LightVibrationWaveform(
        durations = listOf(65.milliseconds),
        amplitudes = vibrationAmplitudesOf(160),
    )

    private val exhaleCueWaveform = LightVibrationWaveform(
        durations = listOf(155.milliseconds),
        amplitudes = vibrationAmplitudesOf(185),
    )

    private val transitionCueWaveform = LightVibrationWaveform(
        durations = listOf(130.milliseconds, 90.milliseconds, 130.milliseconds),
        amplitudes = vibrationAmplitudesOf(205, 0, 205),
    )

    private val alarmFinishWaveform = LightVibrationWaveform(
        durations = listOf(
            400.milliseconds,
            240.milliseconds,
            400.milliseconds,
            240.milliseconds,
            650.milliseconds,
        ),
        amplitudes = vibrationAmplitudesOf(225, 0, 235, 0, 250),
    )

    fun attachContext(
        sealedActivity: SealedLightActivity,
        lightContext: SealedLightContext,
        repository: JournalRepository,
    ) {
        latestVibrator = sealedActivity.vibrator
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        latestLightContext = lightContext
        latestRepository = repository
    }

    fun updateSettings(settings: JournalSettings) {
        activeSettings = settings
    }

    fun pulseTestBuzz(vibrator: LightVibrator) {
        runCatching {
            vibrator.vibrate(
                LightVibrationWaveform(
                    durations = listOf(100.milliseconds),
                    amplitudes = vibrationAmplitudesOf(190),
                ),
                LightVibrationUsage.Alarm,
            )
        }
    }

    fun selectMinutes(minutes: Int) {
        stopAndResetInternal(newMinutes = minutes)
    }

    /**
     * Builds the ordered segment list for a breathing-then-meditation routine (pure Kotlin,
     * deterministic, unit-tested).
     */
    internal fun buildSessionPlan(
        breathPattern: BreathingPattern?,
        breathCycles: Int,
        meditationMinutes: Int,
    ): List<MeditationQueueSegment> {
        val segments = mutableListOf<MeditationQueueSegment>()
        val cycles = if (breathPattern != null) breathCycles.coerceAtLeast(0) else 0
        val medMins = meditationMinutes.coerceAtLeast(0)

        if (breathPattern != null && cycles > 0) {
            val phases = breathPattern.phases()
            for (cycle in 1..cycles) {
                for ((phaseName, seconds) in phases) {
                    if (seconds > 0) {
                        segments += MeditationQueueSegment(
                            durationSec = seconds,
                            phaseLabel = "$phaseName · $cycle/$cycles",
                            breathCue = phaseName,
                        )
                    }
                }
            }
        }

        if (medMins > 0) {
            val hadBreathing = segments.isNotEmpty()
            repeat(medMins) { idx ->
                segments += MeditationQueueSegment(
                    durationSec = 60,
                    phaseLabel = "Meditating",
                    breathCue = if (idx == 0 && hadBreathing) "TRANSITION" else null,
                )
            }
        }

        return segments
    }

    fun customSummaryLabel(
        breathPattern: BreathingPattern?,
        breathCycles: Int,
        meditationMinutes: Int,
    ): String {
        val parts = mutableListOf<String>()
        if (breathPattern != null && breathCycles > 0) {
            parts += "${breathPattern.shortLabel} ×$breathCycles"
        }
        if (meditationMinutes > 0) {
            parts += "${meditationMinutes}m"
        }
        return if (parts.isEmpty()) "Select time" else parts.joinToString(" → ")
    }

    /**
     * Starts a 1-tap custom routine (breathing cycles followed seamlessly by silent meditation)
     * that keeps running when the user locks their phone immediately after tapping Start.
     */
    fun startCustomSession(
        sealedActivity: SealedLightActivity,
        lightContext: SealedLightContext,
        repository: JournalRepository,
        settings: JournalSettings,
        breathPattern: BreathingPattern?,
        breathCycles: Int,
        meditationMinutes: Int,
    ) {
        attachContext(sealedActivity, lightContext, repository)
        activeSettings = settings

        val plan = buildSessionPlan(breathPattern, breathCycles, meditationMinutes)
        if (plan.isEmpty()) return

        val totalSec = plan.sumOf { it.durationSec }
        val summary = customSummaryLabel(breathPattern, breathCycles, meditationMinutes)

        _isCustomSession.value = true
        activePlannedSeconds = totalSec
        activeSessionTitle = summary
        _activePhaseLabel.value = plan.first().phaseLabel
        _remainingSeconds.value = totalSec
        _isCompleted.value = false
        _isRunning.value = true
        completionHandled.set(false)
        lastCuedSegmentIndex = -1
        stopAfterChimeJob?.cancel()
        stopAfterChimeJob = null

        // If starting with a breath phase, cue the first breath immediately; otherwise normal start buzz
        if (activeSettings.meditationVibrate) {
            val firstCue = plan.first().breathCue
            if (firstCue != null) {
                fireCue(firstCue)
                lastCuedSegmentIndex = 0
            } else {
                runCatching { sealedActivity.vibrator.vibrate(startCueWaveform, LightVibrationUsage.Alarm) }
            }
        }

        launchDetachedQueue(
            sealedActivity = sealedActivity,
            lightContext = lightContext,
            segments = plan,
            metadataTitle = summary,
            playChimeSound = settings.meditationChimeSound,
        )
    }

    fun startOrPause(
        sealedActivity: SealedLightActivity,
        lightContext: SealedLightContext,
        repository: JournalRepository,
        settings: JournalSettings,
    ) {
        attachContext(sealedActivity, lightContext, repository)
        activeSettings = settings

        if (_isRunning.value) {
            if (activeSettings.meditationVibrate) {
                runCatching { sealedActivity.vibrator.vibrate(pauseCueWaveform, LightVibrationUsage.Alarm) }
            }
            pause()
            return
        }

        if (activeSettings.meditationVibrate) {
            runCatching { sealedActivity.vibrator.vibrate(startCueWaveform, LightVibrationUsage.Alarm) }
        }

        val totalSec = if (_remainingSeconds.value <= 0) {
            _selectedMinutes.value * 60
        } else {
            _remainingSeconds.value
        }

        if (_remainingSeconds.value <= 0 || _isCompleted.value) {
            activePlannedSeconds = _selectedMinutes.value * 60
        } else if (activePlannedSeconds < totalSec) {
            activePlannedSeconds = _selectedMinutes.value * 60
        }

        _isCustomSession.value = false
        activeSessionTitle = "Meditation (${_selectedMinutes.value} min)"
        _activePhaseLabel.value = "Meditating"
        _remainingSeconds.value = totalSec
        _isCompleted.value = false
        _isRunning.value = true
        completionHandled.set(false)
        lastCuedSegmentIndex = -1
        stopAfterChimeJob?.cancel()
        stopAfterChimeJob = null

        val segments = buildPlainCountdownSegments(totalSec)
        launchDetachedQueue(
            sealedActivity = sealedActivity,
            lightContext = lightContext,
            segments = segments,
            metadataTitle = activeSessionTitle,
            playChimeSound = settings.meditationChimeSound,
        )
    }

    private fun buildPlainCountdownSegments(remainingSec: Int): List<MeditationQueueSegment> {
        val out = mutableListOf<MeditationQueueSegment>()
        val remSec = remainingSec % 60
        val fullMins = remainingSec / 60
        if (remSec > 0) {
            out += MeditationQueueSegment(durationSec = remSec, phaseLabel = "Meditating")
        }
        repeat(fullMins) {
            out += MeditationQueueSegment(durationSec = 60, phaseLabel = "Meditating")
        }
        return out
    }

    private fun launchDetachedQueue(
        sealedActivity: SealedLightActivity,
        lightContext: SealedLightContext,
        segments: List<MeditationQueueSegment>,
        metadataTitle: String,
        playChimeSound: Boolean,
    ) {
        val detachedPlayer = ensureDetachedPlayer(sealedActivity)
        val totalSec = segments.sumOf { it.durationSec }

        monitorJob?.cancel()
        monitorJob = scope.launch {
            val filesDir = lightContext.filesDir
            val items = withContext(Dispatchers.IO) {
                materializeAudioQueue(
                    filesDir = filesDir,
                    segments = segments,
                    metadataTitle = metadataTitle,
                    playChimeSound = playChimeSound,
                )
            }
            if (!isActive || !_isRunning.value) return@launch

            activeSegments = segments
            endItemIndex = items.lastIndex

            val ready = detachedPlayer.awaitReady()
            if (!ready || !isActive || !_isRunning.value) {
                runWallClockFallback(segments)
                return@launch
            }

            detachedPlayer.setMediaQueue(items, startIndex = 0)
            detachedPlayer.play()

            // Immediately react to ExoPlayer item transitions even during screen-off playback
            val transitionWatcher = launch {
                detachedPlayer.currentMediaItemIndex.collect { idx ->
                    if (endItemIndex >= 0 && idx >= endItemIndex) {
                        handleCompletion(playChimeSound = activeSettings.meditationChimeSound)
                    } else if (idx in activeSegments.indices) {
                        val seg = activeSegments[idx]
                        _activePhaseLabel.value = seg.phaseLabel
                        if (idx != lastCuedSegmentIndex) {
                            lastCuedSegmentIndex = idx
                            if (activeSettings.meditationVibrate && seg.breathCue != null) {
                                fireCue(seg.breathCue)
                            }
                        }
                    }
                }
            }

            var startedPlaying = false
            var graceTicks = 0
            try {
                while (isActive && !completionHandled.get()) {
                    val idx = detachedPlayer.currentMediaItemIndex.value
                    val playing = detachedPlayer.isPlaying.value
                    if (playing) startedPlaying = true

                    if (endItemIndex >= 0 && idx >= endItemIndex) {
                        handleCompletion(playChimeSound = activeSettings.meditationChimeSound)
                        break
                    }

                    if (idx in activeSegments.indices) {
                        val seg = activeSegments[idx]
                        _activePhaseLabel.value = seg.phaseLabel
                        val elapsedInCurrentSec = (detachedPlayer.positionMs.value / 1000L).toInt()
                        val remInCurrent = (seg.durationSec - elapsedInCurrentSec).coerceAtLeast(0)
                        var remAfter = 0
                        for (i in (idx + 1) until activeSegments.size) {
                            remAfter += activeSegments[i].durationSec
                        }
                        _remainingSeconds.value = (remInCurrent + remAfter).coerceAtLeast(0)
                    }

                    if (startedPlaying && !playing) {
                        graceTicks++
                        if (graceTicks >= 3) {
                            _isRunning.value = false
                            break
                        }
                    } else {
                        graceTicks = 0
                    }

                    delay(350L)
                }
            } finally {
                transitionWatcher.cancel()
            }
        }
    }

    private fun fireCue(cue: String) {
        val wf = when (cue) {
            "Inhale" -> inhaleCueWaveform
            "Exhale" -> exhaleCueWaveform
            "Hold" -> holdCueWaveform
            "TRANSITION" -> transitionCueWaveform
            else -> return
        }
        runCatching {
            latestVibrator?.vibrate(wf, LightVibrationUsage.Alarm)
        }
    }

    fun pause() {
        monitorJob?.cancel()
        monitorJob = null
        _isRunning.value = false
        runCatching { player?.pause() }
    }

    fun reset() {
        stopAndResetInternal(newMinutes = _selectedMinutes.value)
    }

    private fun stopAndResetInternal(newMinutes: Int) {
        monitorJob?.cancel()
        monitorJob = null
        stopAfterChimeJob?.cancel()
        stopAfterChimeJob = null
        completionHandled.set(false)
        _selectedMinutes.value = newMinutes
        activePlannedSeconds = newMinutes * 60
        _remainingSeconds.value = newMinutes * 60
        _isRunning.value = false
        _isCompleted.value = false
        _isCustomSession.value = false
        _activePhaseLabel.value = ""
        endItemIndex = -1
        lastCuedSegmentIndex = -1
        activeSegments = emptyList()
        runCatching {
            player?.stop()
            player?.setMediaQueue(emptyList())
        }
    }

    private fun ensureDetachedPlayer(sealedActivity: SealedLightActivity): LightAudioPlayer {
        val existing = player
        if (existing != null) {
            val state = existing.availability.value
            if (state == LightAudioPlayerAvailability.Initializing || state == LightAudioPlayerAvailability.Ready) {
                return existing
            }
            runCatching { existing.release() }
            player = null
        }
        val created = DefaultLightAudio(sealedActivity).newPlayer(
            LightPlayerSpec(
                usage = LightAudioUsage.Alarm,
                playback = LightAudioPlayback.Detached,
            ),
        )
        player = created
        return created
    }

    private suspend fun runWallClockFallback(segments: List<MeditationQueueSegment>) {
        var remaining = segments.sumOf { it.durationSec }
        for ((idx, seg) in segments.withIndex()) {
            _activePhaseLabel.value = seg.phaseLabel
            if (idx != lastCuedSegmentIndex) {
                lastCuedSegmentIndex = idx
                if (activeSettings.meditationVibrate && seg.breathCue != null) {
                    fireCue(seg.breathCue)
                }
            }
            repeat(seg.durationSec) {
                _remainingSeconds.value = remaining
                delay(1000L)
                remaining = (remaining - 1).coerceAtLeast(0)
            }
        }
        handleCompletion(playChimeSound = false)
    }

    private fun handleCompletion(playChimeSound: Boolean) {
        if (!completionHandled.compareAndSet(false, true)) return

        _remainingSeconds.value = 0
        _isRunning.value = false
        _isCompleted.value = true
        _activePhaseLabel.value = "Complete"

        val plannedMins = (activePlannedSeconds / 60).coerceAtLeast(1)
        val title = "Meditation Complete"

        if (activeSettings.meditationVibrate) {
            runCatching {
                latestVibrator?.vibrate(alarmFinishWaveform, LightVibrationUsage.Alarm)
            }
        }

        val repo = latestRepository
        if (repo != null) {
            scope.launch {
                runCatching {
                    val kind = if (_isCustomSession.value) "Custom Routine" else "Meditation"
                    repo.logWellnessSession(kind, activePlannedSeconds, activeSessionTitle)
                    val cur = repo.getSettings()
                    repo.saveSettings(
                        cur.copy(
                            lastReminderBannerTitle = title,
                            lastReminderBannerBody = "$plannedMins-minute session complete.",
                            lastReminderBannerKind = "meditation_done",
                        ),
                    )
                }
            }
        }

        stopAfterChimeJob?.cancel()
        stopAfterChimeJob = scope.launch {
            delay(if (playChimeSound) 6_500L else 600L)
            if (!_isRunning.value) {
                runCatching {
                    player?.stop()
                    player?.setMediaQueue(emptyList())
                }
            }
        }
    }

    private fun materializeAudioQueue(
        filesDir: File,
        segments: List<MeditationQueueSegment>,
        metadataTitle: String,
        playChimeSound: Boolean,
    ): List<LightAudioItem> {
        val items = mutableListOf<LightAudioItem>()
        val ts = System.currentTimeMillis()
        val cachedFiles = mutableMapOf<Int, File>()

        for ((idx, seg) in segments.withIndex()) {
            val wavFile = cachedFiles.getOrPut(seg.durationSec) {
                val fileName = if (seg.durationSec == 60) {
                    "silence_60s_v1.wav"
                } else {
                    "silence_seg_${seg.durationSec}s.wav"
                }
                WellnessAudioSynth.ensureSilenceWav(
                    filesDir = filesDir,
                    durationSec = seg.durationSec,
                    fileName = fileName,
                )
            }
            items += LightAudioItem(
                id = "med_seg_${idx}_${seg.durationSec}_$ts",
                source = LightAudioSource.FileSource(wavFile),
                metadata = LightMediaMetadata(
                    title = metadataTitle,
                    artist = seg.phaseLabel,
                ),
            )
        }

        val endFile = if (playChimeSound) {
            WellnessAudioSynth.ensureMeditationChimeWav(filesDir)
        } else {
            WellnessAudioSynth.ensureSilentEndMarkerWav(filesDir)
        }
        items += LightAudioItem(
            id = if (playChimeSound) END_CHIME_ITEM_ID else END_SILENT_ITEM_ID,
            source = LightAudioSource.FileSource(endFile),
            metadata = LightMediaMetadata(
                title = "Meditation Complete",
                artist = "Journal",
            ),
        )

        return items
    }
}
