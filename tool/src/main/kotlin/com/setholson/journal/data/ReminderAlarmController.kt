package com.setholson.journal.data

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.MediaPlayer
import com.thelightphone.sdk.LightNotifications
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
 * Triggers scheduled daily Journal & Meditation reminders reliably even when the phone
 * screen is off and Android has cold-started the app in the background:
 *
 * 1. Posts a real LightOS system notification via [LightNotifications] (`IMPORTANCE_DEFAULT`),
 *    which triggers LightOS's native lock-screen buzz/alert and notification indicator even
 *    when `LightActivity` was killed overnight (`latestVibrator == null`).
 * 2. When `latestVibrator == null` (cold background wakeup) and vibration is enabled, pulses
 *    the system notification 3 times over ~9 seconds so the user clearly feels the buzzes in
 *    their pocket while leaving a single notification posted cleanly on the lock screen.
 * 3. When `latestVibrator != null` (warm process), runs the full 30-second Alarm-channel
 *    vibration waveform alongside the lock-screen notification.
 * 4. When chime sound is enabled, plays the 30-second gentle Alarm-channel chime via
 *    `MediaPlayer(USAGE_ALARM)` while holding WorkManager's wake lock.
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

    private var activeAlertJob: Job? = null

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
     * Triggers a ~30-second reminder alert (non-blocking, for the UI Test Alert button).
     */
    fun triggerReminderAlert(
        filesDir: File,
        playChime: Boolean = true,
        vibrate: Boolean = true,
        notifications: LightNotifications? = null,
        notificationTitle: String = "Journal Reminder",
        notificationText: String = "Test screen-off reminder alert.",
    ) {
        stopAlarm(notifications)
        activeAlertJob = scope.launch {
            triggerReminderAlertAndWait(
                filesDir = filesDir,
                playChime = playChime,
                vibrate = vibrate,
                notifications = notifications,
                notificationTitle = notificationTitle,
                notificationText = notificationText,
            )
        }
    }

    /**
     * Triggers the reminder alert AND suspends until it finishes or is silenced via [stopAlarm].
     *
     * Suspending here is critical when invoked from a background `@LightJob`: WorkManager keeps
     * the device's partial wake lock held only while `doWork()` is actively running.
     */
    suspend fun triggerReminderAlertAndWait(
        filesDir: File,
        playChime: Boolean = true,
        vibrate: Boolean = true,
        notifications: LightNotifications? = null,
        notificationTitle: String = "Time to Journal",
        notificationText: String = "Take a quiet moment for your daily reflection.",
    ) {
        releasePlayerAndVibrator()
        if (!playChime && !vibrate && notifications == null) return

        _isRinging.value = true

        // 1. Always post a real LightOS system notification first — guarantees lock-screen
        //    indicator + native system buzz even when Android cold-started the background worker!
        if (notifications != null) {
            postNotificationSafe(notifications, notificationTitle, notificationText)
        }

        // 2. If vibrator is attached (process warm), fire the 30-second Alarm-channel waveform
        val vibrator = latestVibrator
        if (vibrate && vibrator != null) {
            runCatching {
                vibrator.vibrate(thirtySecondBuzzWaveform, LightVibrationUsage.Alarm)
            }
        }

        // 3. Start 30-second Alarm-channel chime via zero-Context MediaPlayer (prepared off main thread)
        if (playChime) {
            val preparedPlayer = withContext(Dispatchers.IO) {
                val wavFile = WellnessAudioSynth.ensureReminderAlarm30sWav(filesDir)
                if (!_isRinging.value) return@withContext null
                runCatching {
                    MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build(),
                        )
                        setDataSource(wavFile.absolutePath)
                        setOnCompletionListener {
                            releasePlayerAndVibrator()
                        }
                        setOnErrorListener { _, _, _ ->
                            releasePlayerAndVibrator()
                            true
                        }
                        prepare()
                    }
                }.getOrNull()
            }
            if (preparedPlayer != null) {
                if (!_isRinging.value) {
                    runCatching { preparedPlayer.release() }
                    return
                }
                withContext(Dispatchers.Main.immediate) {
                    if (!_isRinging.value) {
                        runCatching { preparedPlayer.release() }
                    } else {
                        activePlayer = preparedPlayer
                        runCatching { preparedPlayer.start() }
                            .onFailure { releasePlayerAndVibrator() }
                    }
                }
            }
        }

        // 4. Cold-process screen-off vibration fallback: if LightActivity wasn't alive
        //    (vibrator == null) and Buzz is enabled, pulse LightOS's system notification 2 more
        //    times (~4.5s apart) so the user clearly feels the buzzes in their pocket!
        val needsColdNotifPulses = vibrate && vibrator == null && notifications != null
        val startMs = System.currentTimeMillis()
        var pulsesRemaining = if (needsColdNotifPulses) 2 else 0
        var nextPulseAtMs = startMs + 4_500L

        val holdDurationMs = if (playChime || vibrator != null) {
            ALERT_DURATION_MS + 500L
        } else if (needsColdNotifPulses) {
            10_500L
        } else {
            1_000L
        }
        val deadlineMs = startMs + holdDurationMs

        while (_isRinging.value && System.currentTimeMillis() < deadlineMs) {
            if (pulsesRemaining > 0 && System.currentTimeMillis() >= nextPulseAtMs) {
                if (notifications != null) {
                    runCatching { notifications.cancel() }
                    delay(200L)
                    if (_isRinging.value) {
                        postNotificationSafe(notifications, notificationTitle, notificationText)
                    }
                }
                pulsesRemaining--
                nextPulseAtMs = System.currentTimeMillis() + 4_500L
            }
            delay(250L)
        }
        releasePlayerAndVibrator()
    }

    /**
     * Immediately silences both the reminder chime and alarm vibration, and optionally
     * clears the LightOS lock-screen notification when the user opens Journal.
     */
    fun stopAlarm(notifications: LightNotifications? = null) {
        activeAlertJob?.cancel()
        activeAlertJob = null
        releasePlayerAndVibrator()
        if (notifications != null) {
            runCatching { notifications.cancel() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun postNotificationSafe(
        notifications: LightNotifications,
        title: String,
        text: String,
    ) {
        runCatching { notifications.post(title, text) }
    }

    private fun releasePlayerAndVibrator() {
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
