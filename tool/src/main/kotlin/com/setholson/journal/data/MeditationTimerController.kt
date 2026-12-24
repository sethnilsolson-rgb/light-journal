package com.setholson.journal.data

import android.os.SystemClock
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.time.Duration.Companion.milliseconds

/**
 * A single timed segment inside a screen-off meditation or breathing→meditation routine.
 * [breathCue] triggers a distinct LightVibrator pulse and/or gentle baked-in tone when
 * the segment begins, even while the phone screen is locked.
 */
data class MeditationQueueSegment(
    val durationSec: Int,
    val phaseLabel: String,
    val breathCue: String? = null, // "COUNTDOWN_3", "COUNTDOWN_2", "COUNTDOWN_1", "BEGIN", "Inhale", "Hold", "Exhale", "TRANSITION", or null
    val isCountdown: Boolean = false,
)

/**
 * Computed timeline entry with exact cumulative offsets (in seconds from session start).
 */
internal data class SessionTimelineSlice(
    val startSec: Int,
    val endSec: Int,
    val segment: MeditationQueueSegment,
)

/**
 * Process-scoped Meditation Timer & Custom Breathing-to-Meditation Routine Controller
 * backed by Light SDK Detached Audio (`LightAudioService`).
 *
 * Key reliability guarantees:
 * 1. **Single Continuous Intro+Breathing WAV:** Synthesizes ONE unbroken WAV covering the
 *    3-2-1 start countdown + all breathing cycles + transition into meditation, with optional
 *    soft cue tones baked directly into the PCM stream. Eliminates tiny 4-second ExoPlayer item
 *    boundaries that caused timer jumps and audio-focus gaps while locked.
 * 2. **Monotonic Elapsed-Time Clock:** Drives the countdown display and `LightVibrator`
 *    (`LightVibrationUsage.Alarm`, >= 110ms pulses) from `SystemClock.elapsedRealtime()` so the
 *    timer never trips backward and haptic cues fire reliably even when the screen is off.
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
    private var activeTimeline: List<SessionTimelineSlice> = emptyList()
    private var activeTotalTimelineSec: Int = 0
    private var activeCountdownSec: Int = 0
    private var pausedRemainingTimelineSec: Int? = null
    private var activeSettings: JournalSettings = JournalSettings()
    private val completionHandled = AtomicBoolean(false)
    private val _isAppForeground = MutableStateFlow(true)

    private var latestVibrator: LightVibrator? = null
    private var latestFilesDir: File? = null
    private var latestRepository: JournalRepository? = null

    // Deliberately >= 110ms pulses on LightVibrationUsage.Alarm so LightOS haptic motor
    // wakes cleanly and never drops pulses when the phone screen is locked.
    private val countdownTickWaveform = LightVibrationWaveform(
        durations = listOf(110.milliseconds),
        amplitudes = vibrationAmplitudesOf(195),
    )

    private val countdownGoWaveform = LightVibrationWaveform(
        durations = listOf(120.milliseconds, 80.milliseconds, 180.milliseconds),
        amplitudes = vibrationAmplitudesOf(205, 0, 240),
    )

    private val pauseCueWaveform = LightVibrationWaveform(
        durations = listOf(100.milliseconds),
        amplitudes = vibrationAmplitudesOf(175),
    )

    private val inhaleCueWaveform = LightVibrationWaveform(
        durations = listOf(115.milliseconds, 70.milliseconds, 145.milliseconds),
        amplitudes = vibrationAmplitudesOf(195, 0, 240),
    )

    private val holdCueWaveform = LightVibrationWaveform(
        durations = listOf(120.milliseconds),
        amplitudes = vibrationAmplitudesOf(190),
    )

    private val exhaleCueWaveform = LightVibrationWaveform(
        durations = listOf(210.milliseconds),
        amplitudes = vibrationAmplitudesOf(205),
    )

    private val transitionCueWaveform = LightVibrationWaveform(
        durations = listOf(150.milliseconds, 95.milliseconds, 150.milliseconds, 95.milliseconds, 200.milliseconds),
        amplitudes = vibrationAmplitudesOf(215, 0, 225, 0, 245),
    )

    private val alarmFinishWaveform = LightVibrationWaveform(
        durations = listOf(
            420.milliseconds,
            240.milliseconds,
            420.milliseconds,
            240.milliseconds,
            680.milliseconds,
        ),
        amplitudes = vibrationAmplitudesOf(230, 0, 240, 0, 255),
    )

    fun attachContext(
        sealedActivity: SealedLightActivity,
        lightContext: SealedLightContext,
        repository: JournalRepository,
    ) {
        latestVibrator = sealedActivity.vibrator
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        latestFilesDir = lightContext.filesDir
        latestRepository = repository
    }

    fun setAppForeground(foreground: Boolean) {
        _isAppForeground.value = foreground
    }

    private fun releasePlayer() {
        val current = player
        player = null
        if (current != null) {
            runCatching { current.stop() }
            runCatching { current.setMediaQueue(emptyList()) }
            runCatching { current.release() }
        }
    }

    fun updateSettings(settings: JournalSettings) {
        activeSettings = settings
    }

    fun pulseTestBuzz(vibrator: LightVibrator) {
        runCatching {
            vibrator.vibrate(
                LightVibrationWaveform(
                    durations = listOf(130.milliseconds),
                    amplitudes = vibrationAmplitudesOf(210),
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
        includeCountdown: Boolean = false,
    ): List<MeditationQueueSegment> {
        val segments = mutableListOf<MeditationQueueSegment>()
        val cycles = if (breathPattern != null) breathCycles.coerceAtLeast(0) else 0
        val medMins = meditationMinutes.coerceAtLeast(0)

        if (cycles == 0 && medMins == 0) return emptyList()

        if (includeCountdown) {
            segments += MeditationQueueSegment(1, "Starting in 3", "COUNTDOWN_3", isCountdown = true)
            segments += MeditationQueueSegment(1, "Starting in 2", "COUNTDOWN_2", isCountdown = true)
            segments += MeditationQueueSegment(1, "Starting in 1", "COUNTDOWN_1", isCountdown = true)
        }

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
            val hadBreathing = breathPattern != null && cycles > 0
            repeat(medMins) { idx ->
                segments += MeditationQueueSegment(
                    durationSec = 60,
                    phaseLabel = "Meditating",
                    breathCue = when {
                        idx == 0 && hadBreathing -> "TRANSITION"
                        idx == 0 && includeCountdown -> "BEGIN"
                        else -> null
                    },
                )
            }
        }

        return segments
    }

    internal fun buildTimeline(segments: List<MeditationQueueSegment>): List<SessionTimelineSlice> {
        var cursor = 0
        return segments.map { seg ->
            val slice = SessionTimelineSlice(
                startSec = cursor,
                endSec = cursor + seg.durationSec,
                segment = seg,
            )
            cursor += seg.durationSec
            slice
        }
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
     * Starts a 1-tap custom routine (3-2-1 countdown -> breathing cycles -> silent meditation)
     * that keeps running accurately when the user locks their phone right after tapping Start.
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

        val plan = buildSessionPlan(
            breathPattern = breathPattern,
            breathCycles = breathCycles,
            meditationMinutes = meditationMinutes,
            includeCountdown = true,
        )
        if (plan.isEmpty()) return

        val countdownSec = plan.filter { it.isCountdown }.sumOf { it.durationSec }
        val practiceSec = plan.filterNot { it.isCountdown }.sumOf { it.durationSec }
        val summary = customSummaryLabel(breathPattern, breathCycles, meditationMinutes)

        _isCustomSession.value = true
        activePlannedSeconds = practiceSec
        activeCountdownSec = countdownSec
        pausedRemainingTimelineSec = null
        activeSessionTitle = summary
        _activePhaseLabel.value = plan.first().phaseLabel
        _remainingSeconds.value = practiceSec
        _isCompleted.value = false
        _isRunning.value = true
        completionHandled.set(false)
        stopAfterChimeJob?.cancel()
        stopAfterChimeJob = null

        launchContinuousDetachedSession(
            sealedActivity = sealedActivity,
            lightContext = lightContext,
            segments = plan,
            metadataTitle = summary,
            playChimeSound = settings.meditationChimeSound,
            playIntroTones = settings.meditationStartTone,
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

        val resumedRemaining = pausedRemainingTimelineSec
        val isFreshStart = resumedRemaining == null || _remainingSeconds.value <= 0 || _isCompleted.value

        val totalPracticeSec = if (isFreshStart) {
            _selectedMinutes.value * 60
        } else {
            _remainingSeconds.value.coerceAtLeast(1)
        }

        if (isFreshStart) {
            activePlannedSeconds = _selectedMinutes.value * 60
        }

        _isCustomSession.value = false
        activeSessionTitle = "Meditation (${_selectedMinutes.value} min)"
        _remainingSeconds.value = totalPracticeSec
        _isCompleted.value = false
        _isRunning.value = true
        completionHandled.set(false)
        stopAfterChimeJob?.cancel()
        stopAfterChimeJob = null

        val segments = buildPlainCountdownSegments(
            remainingSec = totalPracticeSec,
            includeCountdown = isFreshStart,
        )
        activeCountdownSec = segments.filter { it.isCountdown }.sumOf { it.durationSec }
        _activePhaseLabel.value = segments.firstOrNull()?.phaseLabel ?: "Meditating"
        pausedRemainingTimelineSec = null

        launchContinuousDetachedSession(
            sealedActivity = sealedActivity,
            lightContext = lightContext,
            segments = segments,
            metadataTitle = activeSessionTitle,
            playChimeSound = settings.meditationChimeSound,
            playIntroTones = settings.meditationStartTone,
        )
    }

    private fun buildPlainCountdownSegments(
        remainingSec: Int,
        includeCountdown: Boolean,
    ): List<MeditationQueueSegment> {
        val out = mutableListOf<MeditationQueueSegment>()
        if (includeCountdown) {
            out += MeditationQueueSegment(1, "Starting in 3", "COUNTDOWN_3", isCountdown = true)
            out += MeditationQueueSegment(1, "Starting in 2", "COUNTDOWN_2", isCountdown = true)
            out += MeditationQueueSegment(1, "Starting in 1", "COUNTDOWN_1", isCountdown = true)
        }
        val remSec = remainingSec % 60
        val fullMins = remainingSec / 60
        var firstMed = true
        if (remSec > 0) {
            out += MeditationQueueSegment(
                durationSec = remSec,
                phaseLabel = "Meditating",
                breathCue = if (includeCountdown) "BEGIN" else null,
            )
            firstMed = false
        }
        repeat(fullMins) {
            out += MeditationQueueSegment(
                durationSec = 60,
                phaseLabel = "Meditating",
                breathCue = if (firstMed && includeCountdown) "BEGIN" else null,
            )
            firstMed = false
        }
        return out
    }

    private fun launchContinuousDetachedSession(
        sealedActivity: SealedLightActivity,
        lightContext: SealedLightContext,
        segments: List<MeditationQueueSegment>,
        metadataTitle: String,
        playChimeSound: Boolean,
        playIntroTones: Boolean,
    ) {
        val detachedPlayer = ensureDetachedPlayer(sealedActivity)
        val timeline = buildTimeline(segments)
        val totalTimelineSec = timeline.lastOrNull()?.endSec ?: return

        activeTimeline = timeline
        activeTotalTimelineSec = totalTimelineSec

        monitorJob?.cancel()
        monitorJob = scope.launch {
            val filesDir = lightContext.filesDir
            val items = withContext(Dispatchers.IO) {
                materializeAudioQueue(
                    filesDir = filesDir,
                    timeline = timeline,
                    metadataTitle = metadataTitle,
                    playChimeSound = playChimeSound,
                    playIntroTones = playIntroTones,
                )
            }
            if (!isActive || !_isRunning.value) return@launch

            endItemIndex = items.lastIndex

            val ready = detachedPlayer.awaitReady()
            if (!ready || !isActive || !_isRunning.value) {
                runMonotonicWallClock(timeline, playChimeSound = false)
                return@launch
            }

            detachedPlayer.setMediaQueue(items, startIndex = 0)
            detachedPlayer.play()

            // Wait briefly (up to 1.5s) for ExoPlayer to begin outputting audio so our monotonic
            // clock and haptics line up tightly with the baked-in WAV cue tones.
            val waitStart = SystemClock.elapsedRealtime()
            while (isActive && _isRunning.value && !detachedPlayer.isPlaying.value &&
                SystemClock.elapsedRealtime() - waitStart < 1_500L
            ) {
                delay(40L)
            }
            if (!isActive || !_isRunning.value) return@launch

            val sessionStartElapsedMs = SystemClock.elapsedRealtime()
            var nextSliceIdx = 0

            // Backup completion watcher tied directly to the detached foreground audio service's
            // terminal queue item (chime or silent marker) in case Doze delays coroutine wakeups.
            val endItemWatcher = launch {
                detachedPlayer.currentMediaItemIndex.collect { idx ->
                    if (endItemIndex >= 0 && idx >= endItemIndex) {
                        handleCompletion(playChimeSound = activeSettings.meditationChimeSound)
                    }
                }
            }

            var startedPlaying = detachedPlayer.isPlaying.value
            var pausedSinceMs = 0L
            val practiceTotalSec = (totalTimelineSec - activeCountdownSec).coerceAtLeast(0)

            try {
                while (isActive && !completionHandled.get()) {
                    val nowMs = SystemClock.elapsedRealtime()
                    val elapsedMs = (nowMs - sessionStartElapsedMs).coerceAtLeast(0L)
                    val elapsedSecFloat = elapsedMs / 1000.0

                    // Fire any cue whose timestamp has been reached (never misses or double-fires)
                    while (nextSliceIdx < timeline.size && elapsedMs >= timeline[nextSliceIdx].startSec * 1000L) {
                        val slice = timeline[nextSliceIdx]
                        _activePhaseLabel.value = slice.segment.phaseLabel
                        val cue = slice.segment.breathCue
                        if (cue != null && activeSettings.meditationVibrate) {
                            fireCue(cue)
                        }
                        nextSliceIdx++
                    }

                    // Compute smooth, strictly non-jumping remaining display seconds
                    val remainingPracticeSec = if (elapsedSecFloat < activeCountdownSec) {
                        practiceTotalSec
                    } else {
                        val practiceElapsed = elapsedSecFloat - activeCountdownSec
                        ceil((practiceTotalSec - practiceElapsed).coerceAtLeast(0.0)).toInt()
                    }
                    _remainingSeconds.value = remainingPracticeSec
                    pausedRemainingTimelineSec = remainingPracticeSec

                    // Check completion via wall clock OR player end item
                    val playerIdx = detachedPlayer.currentMediaItemIndex.value
                    val playing = detachedPlayer.isPlaying.value
                    if (playing) startedPlaying = true

                    if ((endItemIndex >= 0 && playerIdx >= endItemIndex) || elapsedMs >= totalTimelineSec * 1000L) {
                        handleCompletion(playChimeSound = activeSettings.meditationChimeSound)
                        break
                    }

                    // Tolerate brief buffer transitions between 60s chunks without falsely stopping.
                    if (startedPlaying && !playing) {
                        if (pausedSinceMs == 0L) pausedSinceMs = nowMs
                        if (nowMs - pausedSinceMs >= 3_500L) {
                            _isRunning.value = false
                            break
                        }
                    } else {
                        pausedSinceMs = 0L
                    }

                    // While backgrounded with no remaining breath/transition haptics, suspend UI
                    // ticks completely: detached foreground audio + endItemWatcher still trigger
                    // the end chime and completion haptics at the exact second.
                    val hasUpcomingCue = (nextSliceIdx until timeline.size).any {
                        timeline[it].segment.breathCue != null
                    }
                    if (!_isAppForeground.value && !hasUpcomingCue && pausedSinceMs == 0L) {
                        _isAppForeground.first { it }
                        continue
                    }

                    // Align sleep to the next whole-second display flip or next haptic cue boundary
                    // (cuts wakeups by ~75% vs fixed 250ms polling while keeping haptic timing crisp).
                    val nextCueMs = if (nextSliceIdx < timeline.size) {
                        timeline[nextSliceIdx].startSec * 1000L - elapsedMs
                    } else {
                        totalTimelineSec * 1000L - elapsedMs
                    }
                    val nextSecFlipMs = (1000L - (elapsedMs % 1000L)).coerceAtLeast(50L) + 15L
                    val maxSleepMs = if (pausedSinceMs != 0L) 250L else 1000L
                    val sleepMs = minOf(nextCueMs, nextSecFlipMs).coerceIn(45L, maxSleepMs)
                    delay(sleepMs)
                }
            } finally {
                endItemWatcher.cancel()
            }
        }
    }

    private fun fireCue(cue: String) {
        val wf = when (cue) {
            "COUNTDOWN_3", "COUNTDOWN_2" -> countdownTickWaveform
            "COUNTDOWN_1", "BEGIN" -> countdownGoWaveform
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
        releasePlayer()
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
        activeCountdownSec = 0
        pausedRemainingTimelineSec = null
        _remainingSeconds.value = newMinutes * 60
        _isRunning.value = false
        _isCompleted.value = false
        _isCustomSession.value = false
        _activePhaseLabel.value = ""
        endItemIndex = -1
        activeTimeline = emptyList()
        activeTotalTimelineSec = 0
        releasePlayer()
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

    private suspend fun runMonotonicWallClock(
        timeline: List<SessionTimelineSlice>,
        playChimeSound: Boolean,
    ) {
        val totalTimelineSec = timeline.lastOrNull()?.endSec ?: return
        val practiceTotalSec = (totalTimelineSec - activeCountdownSec).coerceAtLeast(0)
        val startMs = SystemClock.elapsedRealtime()
        var nextSliceIdx = 0

        while (scope.isActive && _isRunning.value && !completionHandled.get()) {
            val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
            while (nextSliceIdx < timeline.size && elapsedMs >= timeline[nextSliceIdx].startSec * 1000L) {
                val slice = timeline[nextSliceIdx]
                _activePhaseLabel.value = slice.segment.phaseLabel
                val cue = slice.segment.breathCue
                if (cue != null && activeSettings.meditationVibrate) {
                    fireCue(cue)
                }
                nextSliceIdx++
            }

            val elapsedSecFloat = elapsedMs / 1000.0
            val remainingPracticeSec = if (elapsedSecFloat < activeCountdownSec) {
                practiceTotalSec
            } else {
                ceil((practiceTotalSec - (elapsedSecFloat - activeCountdownSec)).coerceAtLeast(0.0)).toInt()
            }
            _remainingSeconds.value = remainingPracticeSec
            pausedRemainingTimelineSec = remainingPracticeSec

            if (elapsedMs >= totalTimelineSec * 1000L) {
                handleCompletion(playChimeSound = playChimeSound)
                break
            }
            val nextCueMs = if (nextSliceIdx < timeline.size) {
                timeline[nextSliceIdx].startSec * 1000L - elapsedMs
            } else {
                totalTimelineSec * 1000L - elapsedMs
            }
            val nextSecFlipMs = (1000L - (elapsedMs % 1000L)).coerceAtLeast(50L) + 15L
            val sleepMs = minOf(nextCueMs, nextSecFlipMs).coerceIn(50L, 1000L)
            delay(sleepMs)
        }
    }

    private fun handleCompletion(playChimeSound: Boolean) {
        if (!completionHandled.compareAndSet(false, true)) return

        _remainingSeconds.value = 0
        pausedRemainingTimelineSec = null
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
            if (playChimeSound) {
                // Let the 6s singing bowl chime play through cleanly even if wall clock finished slightly ahead
                delay(1_500L)
                val waitLimit = SystemClock.elapsedRealtime() + 7_500L
                while (isActive && !_isRunning.value &&
                    player?.isPlaying?.value == true &&
                    SystemClock.elapsedRealtime() < waitLimit
                ) {
                    delay(300L)
                }
                delay(350L)
            } else {
                delay(600L)
            }
            if (!_isRunning.value) {
                releasePlayer()
            }
        }
    }

    /**
     * Builds the minimal, rock-solid detached audio queue:
     * - ONE continuous WAV covering `[3-2-1 Countdown + All Breathing Cycles + 2s Transition/Begin cue]`
     *   (zero tiny 4s track boundaries!).
     * - Remainder silent chunks (mostly 60s cached WAVs) for the silent meditation period.
     * - Terminal End Chime (6s singing bowl) or Silent End Marker (2s).
     */
    internal fun materializeAudioQueue(
        filesDir: File,
        timeline: List<SessionTimelineSlice>,
        metadataTitle: String,
        playChimeSound: Boolean,
        playIntroTones: Boolean,
    ): List<LightAudioItem> {
        val items = mutableListOf<LightAudioItem>()
        val ts = System.currentTimeMillis()
        val totalSec = timeline.lastOrNull()?.endSec ?: 0
        if (totalSec <= 0) return emptyList()

        // Find the last slice that needs a cue tone (countdown, breathing, TRANSITION, or BEGIN)
        val lastCuedSlice = timeline.lastOrNull { it.segment.breathCue != null }
        val continuousIntroSec = if (lastCuedSlice != null) {
            val cueTail = when (lastCuedSlice.segment.breathCue) {
                "TRANSITION", "BEGIN" -> 2 // Include full 1.35s singing-bowl transition note
                else -> lastCuedSlice.segment.durationSec
            }
            (lastCuedSlice.startSec + cueTail).coerceAtMost(totalSec)
        } else {
            0
        }

        if (continuousIntroSec > 0) {
            val markers = timeline
                .filter { it.segment.breathCue != null && it.startSec < continuousIntroSec }
                .map { AudioCueMarker(offsetSec = it.startSec, cue = it.segment.breathCue!!) }

            val introWav = WellnessAudioSynth.writeContinuousCueTrackWav(
                filesDir = filesDir,
                durationSec = continuousIntroSec,
                cues = markers,
                playTones = playIntroTones,
                fileName = "session_intro_active.wav",
            )
            items += LightAudioItem(
                id = "med_intro_${continuousIntroSec}_$ts",
                source = LightAudioSource.FileSource(introWav),
                metadata = LightMediaMetadata(
                    title = metadataTitle,
                    artist = "Guided Session",
                ),
            )
        }

        // Fill remaining silent meditation time with 60s cached chunks (+ one remainder chunk)
        var silentRemSec = (totalSec - continuousIntroSec).coerceAtLeast(0)
        var chunkIdx = 0
        val cachedSilence = mutableMapOf<Int, File>()
        while (silentRemSec > 0) {
            val chunkDur = minOf(60, silentRemSec)
            val wavFile = cachedSilence.getOrPut(chunkDur) {
                val fileName = if (chunkDur == 60) "silence_60s_v1.wav" else "silence_seg_${chunkDur}s.wav"
                WellnessAudioSynth.ensureSilenceWav(filesDir, chunkDur, fileName)
            }
            items += LightAudioItem(
                id = "med_sil_${chunkIdx}_${chunkDur}_$ts",
                source = LightAudioSource.FileSource(wavFile),
                metadata = LightMediaMetadata(
                    title = metadataTitle,
                    artist = "Meditating",
                ),
            )
            silentRemSec -= chunkDur
            chunkIdx++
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
