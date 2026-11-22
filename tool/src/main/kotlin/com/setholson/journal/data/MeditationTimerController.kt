package com.setholson.journal.data

import android.annotation.SuppressLint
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
 * Process-scoped Meditation Timer backed by Light SDK Detached Audio (`LightAudioService`).
 *
 * Why detached audio?
 * - LightAudioService runs as an Android foreground MediaSessionService, so Android will NOT
 *   freeze or kill the meditation timer when the user locks the Light Phone III screen.
 * - At the exact second the timer finishes, playback seamlessly transitions to the synthesized
 *   singing-bowl chime (on `LightAudioUsage.Alarm`), triggers an Alarm-usage vibration
 *   (which explicitly vibrates while the screen is off), posts a LightOS notification
 *   (asterisk on standby screen + system notification alert), logs the session, and then stops
 *   the foreground service cleanly for zero idle battery drain.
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

    private var player: LightAudioPlayer? = null
    private var monitorJob: Job? = null
    private var stopAfterChimeJob: Job? = null
    private var activePlannedSeconds: Int = 5 * 60
    private var endItemIndex: Int = -1
    private var queueSegmentDurationsSec: List<Int> = emptyList()
    private var activeSettings: JournalSettings = JournalSettings()
    private val completionHandled = AtomicBoolean(false)

    private var latestVibrator: LightVibrator? = null
    private var latestLightContext: SealedLightContext? = null
    private var latestRepository: JournalRepository? = null

    private val alarmFinishWaveform = LightVibrationWaveform(
        durations = listOf(
            380.milliseconds,
            240.milliseconds,
            380.milliseconds,
            240.milliseconds,
            620.milliseconds,
        ),
        amplitudes = vibrationAmplitudesOf(215, 0, 225, 0, 240),
    )

    fun attachContext(
        sealedActivity: SealedLightActivity,
        lightContext: SealedLightContext,
        repository: JournalRepository,
    ) {
        latestVibrator = sealedActivity.vibrator
        latestLightContext = lightContext
        latestRepository = repository
    }

    fun selectMinutes(minutes: Int) {
        stopAndResetInternal(newMinutes = minutes)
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
            pause()
            return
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

        _remainingSeconds.value = totalSec
        _isCompleted.value = false
        _isRunning.value = true
        completionHandled.set(false)
        stopAfterChimeJob?.cancel()
        stopAfterChimeJob = null

        val detachedPlayer = ensureDetachedPlayer(sealedActivity)

        monitorJob?.cancel()
        monitorJob = scope.launch {
            val filesDir = lightContext.filesDir
            val (items, segmentSecs) = withContext(Dispatchers.IO) {
                buildCountdownQueue(
                    filesDir = filesDir,
                    remainingSec = totalSec,
                    sessionLabelMinutes = _selectedMinutes.value,
                    playChimeSound = settings.meditationChimeSound,
                )
            }
            if (!isActive || !_isRunning.value) return@launch

            queueSegmentDurationsSec = segmentSecs
            endItemIndex = items.lastIndex

            val ready = detachedPlayer.awaitReady()
            if (!ready || !isActive || !_isRunning.value) {
                // Fallback wall-clock timer if detached audio couldn't connect
                runWallClockFallback(totalSec)
                return@launch
            }

            detachedPlayer.setMediaQueue(items, startIndex = 0)
            detachedPlayer.play()

            // Give ExoPlayer a moment to transition to playing state before monitoring
            var startedPlaying = false
            var graceTicks = 0
            while (isActive) {
                val idx = detachedPlayer.currentMediaItemIndex.value
                val playing = detachedPlayer.isPlaying.value
                if (playing) startedPlaying = true

                // Reached the final completion item (chime or silent end marker)!
                if (endItemIndex >= 0 && idx >= endItemIndex) {
                    handleCompletion(playChimeSound = settings.meditationChimeSound)
                    break
                }

                // Update remaining seconds from queue index + item position
                if (idx in queueSegmentDurationsSec.indices) {
                    val elapsedInCurrentSec = (detachedPlayer.positionMs.value / 1000L).toInt()
                    val remInCurrent = (queueSegmentDurationsSec[idx] - elapsedInCurrentSec).coerceAtLeast(0)
                    var remAfter = 0
                    for (i in (idx + 1) until queueSegmentDurationsSec.size) {
                        remAfter += queueSegmentDurationsSec[i]
                    }
                    _remainingSeconds.value = (remInCurrent + remAfter).coerceAtLeast(0)
                }

                // Detect external pause (e.g., from LightOS lock-screen control or audio focus loss)
                if (startedPlaying && !playing) {
                    graceTicks++
                    if (graceTicks >= 3) {
                        _isRunning.value = false
                        break
                    }
                } else {
                    graceTicks = 0
                }

                delay(500L)
            }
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
        endItemIndex = -1
        queueSegmentDurationsSec = emptyList()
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

    private suspend fun runWallClockFallback(totalSec: Int) {
        val endMs = System.currentTimeMillis() + totalSec * 1000L
        while (true) {
            val left = ((endMs - System.currentTimeMillis() + 500L) / 1000L).toInt().coerceAtLeast(0)
            _remainingSeconds.value = left
            if (left <= 0) {
                handleCompletion(playChimeSound = false)
                break
            }
            delay(500L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleCompletion(playChimeSound: Boolean) {
        if (!completionHandled.compareAndSet(false, true)) return

        _remainingSeconds.value = 0
        _isRunning.value = false
        _isCompleted.value = true

        val plannedMins = (activePlannedSeconds / 60).coerceAtLeast(1)
        val title = "Meditation Complete"
        val body = "Your $plannedMins-minute meditation session is complete."

        // 1. Alarm-usage vibration (vibrates even while screen is OFF!)
        if (activeSettings.meditationVibrate) {
            runCatching {
                latestVibrator?.vibrate(alarmFinishWaveform, LightVibrationUsage.Alarm)
            }
        }

        // 2. Post LightOS Notification (alert + standby screen asterisk)
        runCatching {
            latestLightContext?.notifications?.post(title = title, text = body)
        }

        // 3. Log completed session & save gentle banner for next app open
        val repo = latestRepository
        if (repo != null) {
            scope.launch {
                runCatching {
                    repo.logWellnessSession("Meditation", activePlannedSeconds)
                    val cur = repo.getSettings()
                    repo.saveSettings(
                        cur.copy(
                            lastReminderBannerTitle = title,
                            lastReminderBannerBody = "Take a moment to reflect on your $plannedMins-min session.",
                            lastReminderBannerKind = "meditation_done",
                        ),
                    )
                }
            }
        }

        // 4. After the 6s chime finishes (or immediately if silent), stop detached playback
        //    so LightAudioService exits cleanly and uses zero idle battery.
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

    private fun buildCountdownQueue(
        filesDir: File,
        remainingSec: Int,
        sessionLabelMinutes: Int,
        playChimeSound: Boolean,
    ): Pair<List<LightAudioItem>, List<Int>> {
        val items = mutableListOf<LightAudioItem>()
        val segmentSecs = mutableListOf<Int>()

        val remSec = remainingSec % 60
        val fullMins = remainingSec / 60

        if (remSec > 0) {
            val remFile = WellnessAudioSynth.ensureSilenceWav(
                filesDir = filesDir,
                durationSec = remSec,
                fileName = "silence_rem_${remSec}s.wav",
            )
            items += LightAudioItem(
                id = "med_rem_${remSec}_${System.currentTimeMillis()}",
                source = LightAudioSource.FileSource(remFile),
                metadata = LightMediaMetadata(
                    title = "Meditation ($sessionLabelMinutes min)",
                    artist = "Journal",
                ),
            )
            segmentSecs += remSec
        }

        if (fullMins > 0) {
            val minuteFile = WellnessAudioSynth.ensureSilenceWav(
                filesDir = filesDir,
                durationSec = 60,
                fileName = "silence_60s_v1.wav",
            )
            repeat(fullMins) { idx ->
                items += LightAudioItem(
                    id = "med_min_${idx}_${System.currentTimeMillis()}",
                    source = LightAudioSource.FileSource(minuteFile),
                    metadata = LightMediaMetadata(
                        title = "Meditation ($sessionLabelMinutes min)",
                        artist = "Journal",
                    ),
                )
                segmentSecs += 60
            }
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

        return items to segmentSecs
    }
}
