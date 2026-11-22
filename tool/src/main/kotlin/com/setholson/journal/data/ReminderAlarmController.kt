package com.setholson.journal.data

import android.media.AudioAttributes
import android.media.MediaPlayer
import com.thelightphone.sdk.LightVibrationUsage
import com.thelightphone.sdk.LightVibrationWaveform
import com.thelightphone.sdk.LightVibrator
import com.thelightphone.sdk.VibrationAmplitude
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Plays a gentle ~30-second alarm chime + pulsing alarm vibration for scheduled daily
 * Journal and Meditation reminders — works even while the phone screen is off, and
 * stops immediately when the user opens Journal or taps Silence.
 */
object ReminderAlarmController {

    private const val ALERT_DURATION_MS = 30_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _isRinging = MutableStateFlow(false)
    val isRinging: StateFlow<Boolean> = _isRinging.asStateFlow()

    @Volatile
    private var latestVibrator: LightVibrator? = null

    @Volatile
    private var activePlayer: MediaPlayer? = null

    private var autoStopJob: Job? = null

    private val thirtySecondBuzzWaveform: LightVibrationWaveform by lazy {
        // 10 gentle double-buzz cycles across ~30 seconds
        val durations = mutableListOf<Duration>()
        val amplitudes = mutableListOf<VibrationAmplitude>()
        repeat(10) {
            durations += 420.milliseconds
            amplitudes += VibrationAmplitude(225)
            durations += 240.milliseconds
            amplitudes += VibrationAmplitude(0)
            durations += 420.milliseconds
            amplitudes += VibrationAmplitude(235)
            durations += 1_920.milliseconds
            amplitudes += VibrationAmplitude(0)
        }
        LightVibrationWaveform(durations = durations, amplitudes = amplitudes)
    }

    fun attachVibrator(vibrator: LightVibrator) {
        latestVibrator = vibrator
    }

    /**
     * Triggers a ~30-second chime + pulsing alarm vibration.
     * Safe to call from both UI screens and background `@LightJob` workers.
     */
    fun triggerReminderAlert(
        filesDir: File,
        playChime: Boolean = true,
        vibrate: Boolean = true,
    ) {
        stopAlarm()
        if (!playChime && !vibrate) return

        _isRinging.value = true

        // 1. Start 30-second pulsing Alarm vibration (works while screen is off)
        if (vibrate) {
            runCatching {
                latestVibrator?.vibrate(thirtySecondBuzzWaveform, LightVibrationUsage.Alarm)
            }
        }

        // 2. Start 30-second Alarm-channel chime via zero-Context MediaPlayer
        scope.launch {
            if (playChime) {
                val wavFile = withContext(Dispatchers.IO) {
                    WellnessAudioSynth.ensureReminderAlarm30sWav(filesDir)
                }
                if (!_isRinging.value) return@launch
                runCatching {
                    val mp = MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build(),
                        )
                        setDataSource(wavFile.absolutePath)
                        setOnCompletionListener {
                            stopAlarm()
                        }
                        prepare()
                        start()
                    }
                    activePlayer = mp
                }
            }

            // Guarantee automatic stop after 30 seconds even if only vibrating
            autoStopJob?.cancel()
            autoStopJob = launch {
                delay(ALERT_DURATION_MS + 500L)
                stopAlarm()
            }
        }
    }

    /**
     * Immediately silences both the reminder chime and alarm vibration.
     * Called automatically whenever the user opens Journal.
     */
    fun stopAlarm() {
        autoStopJob?.cancel()
        autoStopJob = null
        _isRinging.value = false
        runCatching { latestVibrator?.cancel() }
        val mp = activePlayer
        activePlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
            }
            runCatching { mp.release() }
        }
    }
}
