package com.setholson.journal.ui

import android.Manifest
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.JournalReminderScheduler
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.MeditationTimerController
import com.setholson.journal.data.ReminderAlarmController
import com.setholson.journal.model.BreathingPattern
import com.setholson.journal.model.JournalSettings
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightVibrationUsage
import com.thelightphone.sdk.LightVibrationWaveform
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.shared.getOrNull
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import com.thelightphone.sdk.vibrationAmplitudesOf
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

enum class WellnessTab(val label: String) {
    MEDITATE("Meditate"),
    BREATHE("Breathe"),
    REMINDERS("Schedule"),
}

class WellnessViewModel(
    private val repository: JournalRepository,
    private val lightContext: SealedLightContext,
    private val sealedActivity: SealedLightActivity,
) : LightViewModel<Unit>() {

    private val _tab = MutableStateFlow(WellnessTab.MEDITATE)
    val tab: StateFlow<WellnessTab> = _tab.asStateFlow()

    val meditationMinutes: StateFlow<Int> = MeditationTimerController.selectedMinutes
    val remainingSeconds: StateFlow<Int> = MeditationTimerController.remainingSeconds
    val timerRunning: StateFlow<Boolean> = MeditationTimerController.isRunning
    val timerCompleted: StateFlow<Boolean> = MeditationTimerController.isCompleted
    val activePhaseLabel: StateFlow<String> = MeditationTimerController.activePhaseLabel

    val alarmRinging: StateFlow<Boolean> = ReminderAlarmController.isRinging

    private val _pattern = MutableStateFlow(BreathingPattern.BOX)
    val pattern: StateFlow<BreathingPattern> = _pattern.asStateFlow()

    private val _breathingActive = MutableStateFlow(false)
    val breathingActive: StateFlow<Boolean> = _breathingActive.asStateFlow()

    private val _breathPhase = MutableStateFlow("Ready")
    val breathPhase: StateFlow<String> = _breathPhase.asStateFlow()

    private val _breathCountdown = MutableStateFlow(0)
    val breathCountdown: StateFlow<Int> = _breathCountdown.asStateFlow()

    private val _breathCycles = MutableStateFlow(0)
    val breathCycles: StateFlow<Int> = _breathCycles.asStateFlow()

    private val _settings = MutableStateFlow(JournalSettings())
    val settings: StateFlow<JournalSettings> = _settings.asStateFlow()

    private val _totalCalmMinutes = MutableStateFlow(0)
    val totalCalmMinutes: StateFlow<Int> = _totalCalmMinutes.asStateFlow()

    private val _notificationsGranted = MutableStateFlow(true)
    val notificationsGranted: StateFlow<Boolean> = _notificationsGranted.asStateFlow()

    private var breathJob: Job? = null

    private val countdownWaveform = LightVibrationWaveform(
        durations = listOf(110.milliseconds),
        amplitudes = vibrationAmplitudesOf(195),
    )

    private val inhaleWaveform = LightVibrationWaveform(
        durations = listOf(115.milliseconds, 70.milliseconds, 145.milliseconds),
        amplitudes = vibrationAmplitudesOf(195, 0, 240),
    )

    private val exhaleWaveform = LightVibrationWaveform(
        durations = listOf(210.milliseconds),
        amplitudes = vibrationAmplitudesOf(205),
    )

    private val holdWaveform = LightVibrationWaveform(
        durations = listOf(120.milliseconds),
        amplitudes = vibrationAmplitudesOf(190),
    )

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        MeditationTimerController.attachContext(sealedActivity, lightContext, repository)
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        ReminderAlarmController.stopAlarm(lightContext.notifications)
        viewModelScope.launch {
            val loaded = repository.getSettings()
            _settings.value = loaded
            MeditationTimerController.updateSettings(loaded)
            _totalCalmMinutes.value = repository.getStats().totalMeditationMinutes
            refreshNotificationPermission()
        }
    }

    fun refreshNotificationPermission() {
        viewModelScope.launch {
            val granted = runCatching {
                checkPermission(Manifest.permission.POST_NOTIFICATIONS)
                    .getOrNull()?.permissionResult == LightServiceMethod.GetPermission.Result.Granted
            }.getOrDefault(false)
            _notificationsGranted.value = granted
        }
    }

    fun selectTab(newTab: WellnessTab) {
        if (_tab.value != newTab) {
            stopBreathing()
            _tab.value = newTab
        }
    }

    // ---- Meditation ----

    fun setMeditationMinutes(mins: Int) {
        runCatching { sealedActivity.vibrator.click() }
        MeditationTimerController.selectMinutes(mins)
    }

    fun toggleMeditation() {
        MeditationTimerController.startOrPause(
            sealedActivity = sealedActivity,
            lightContext = lightContext,
            repository = repository,
            settings = _settings.value,
        )
    }

    fun resetMeditation() {
        runCatching { sealedActivity.vibrator.click() }
        MeditationTimerController.reset()
        viewModelScope.launch {
            _totalCalmMinutes.value = repository.getStats().totalMeditationMinutes
        }
    }

    fun toggleMeditationChime() {
        updateSettings { it.copy(meditationChimeSound = !it.meditationChimeSound) }
    }

    fun toggleMeditationStartTone() {
        updateSettings { it.copy(meditationStartTone = !it.meditationStartTone) }
    }

    fun toggleMeditationVibrate() {
        val turningOn = !_settings.value.meditationVibrate
        updateSettings { it.copy(meditationVibrate = turningOn) }
        if (turningOn) {
            MeditationTimerController.pulseTestBuzz(sealedActivity.vibrator)
        }
    }

    // ---- Custom Meditation Routine (Breathing -> Timer) ----

    fun setCustomBreathPattern(patternName: String) {
        runCatching { sealedActivity.vibrator.click() }
        updateSettings { it.copy(customBreathPattern = patternName) }
    }

    fun stepCustomBreathCycles(delta: Int) {
        runCatching { sealedActivity.vibrator.click() }
        updateSettings { s ->
            s.copy(customBreathCycles = (s.customBreathCycles + delta).coerceIn(1, 20))
        }
    }

    fun setCustomMeditationMinutes(mins: Int) {
        runCatching { sealedActivity.vibrator.click() }
        updateSettings { it.copy(customMeditationMinutes = mins) }
    }

    fun startCustomRoutine() {
        val s = _settings.value
        val pat = BreathingPattern.fromIdOrNull(s.customBreathPattern)
        val cycles = if (pat != null) s.customBreathCycles else 0
        if (cycles == 0 && s.customMeditationMinutes == 0) return
        MeditationTimerController.startCustomSession(
            sealedActivity = sealedActivity,
            lightContext = lightContext,
            repository = repository,
            settings = s,
            breathPattern = pat,
            breathCycles = cycles,
            meditationMinutes = s.customMeditationMinutes,
        )
    }

    // ---- Guided Breathing ----

    fun selectPattern(p: BreathingPattern) {
        stopBreathing()
        _pattern.value = p
    }

    fun toggleBreathing() {
        if (_breathingActive.value) {
            stopBreathing()
            return
        }
        _breathingActive.value = true
        _breathCycles.value = 0
        breathJob?.cancel()
        breathJob = viewModelScope.launch {
            val pat = _pattern.value
            // 3-2-1 haptic countdown so the user can settle in before the first inhale
            for (c in 3 downTo 1) {
                _breathPhase.value = "Get Ready"
                _breathCountdown.value = c
                if (_settings.value.meditationVibrate) {
                    runCatching { sealedActivity.vibrator.vibrate(countdownWaveform, LightVibrationUsage.Alarm) }
                }
                delay(1000L)
            }
            val phases = buildList {
                add("Inhale" to pat.inhaleSec)
                if (pat.holdAfterInhaleSec > 0) add("Hold" to pat.holdAfterInhaleSec)
                add("Exhale" to pat.exhaleSec)
                if (pat.holdAfterExhaleSec > 0) add("Hold" to pat.holdAfterExhaleSec)
            }
            var totalSec = 0
            while (isActive) {
                for ((label, seconds) in phases) {
                    _breathPhase.value = label
                    if (_settings.value.meditationVibrate) {
                        pulseBreathPhase(label)
                    }
                    for (s in seconds downTo 1) {
                        _breathCountdown.value = s
                        delay(1000L)
                        totalSec++
                    }
                }
                _breathCycles.value += 1
                if (_breathCycles.value == 3 || _breathCycles.value % 5 == 0) {
                    repository.logWellnessSession("Breathing", totalSec, pat.label)
                    totalSec = 0
                    _totalCalmMinutes.value = repository.getStats().totalMeditationMinutes
                }
            }
        }
    }

    private fun pulseBreathPhase(phase: String) {
        val wf = when (phase) {
            "Inhale" -> inhaleWaveform
            "Exhale" -> exhaleWaveform
            else -> holdWaveform
        }
        runCatching {
            sealedActivity.vibrator.vibrate(wf, LightVibrationUsage.Alarm)
        }
    }

    fun stopBreathing() {
        breathJob?.cancel()
        breathJob = null
        _breathingActive.value = false
        _breathPhase.value = "Ready"
        _breathCountdown.value = 0
    }

    // ---- Scheduled Daily Reminders ----

    private fun updateSettings(transform: (JournalSettings) -> JournalSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        MeditationTimerController.updateSettings(next)
        viewModelScope.launch {
            repository.saveSettings(next)
            JournalReminderScheduler.sync(lightContext, next, forceUpdate = true)
        }
    }

    fun toggleJournalReminder(): Boolean {
        val enabling = !_settings.value.journalReminderEnabled
        updateSettings { s ->
            s.copy(
                journalReminderEnabled = enabling,
                lastJournalReminderDate = if (enabling) "" else s.lastJournalReminderDate,
            )
        }
        return enabling
    }

    fun stepJournalReminder(deltaMinutes: Int) {
        updateSettings { s ->
            val total = (s.journalReminderHour * 60 + s.journalReminderMinute + deltaMinutes + 1440) % 1440
            s.copy(
                journalReminderHour = total / 60,
                journalReminderMinute = total % 60,
                lastJournalReminderDate = "",
            )
        }
    }

    fun toggleMeditationReminder(): Boolean {
        val enabling = !_settings.value.meditationReminderEnabled
        updateSettings { s ->
            s.copy(
                meditationReminderEnabled = enabling,
                lastMeditationReminderDate = if (enabling) "" else s.lastMeditationReminderDate,
            )
        }
        return enabling
    }

    fun stepMeditationReminder(deltaMinutes: Int) {
        updateSettings { s ->
            val total = (s.meditationReminderHour * 60 + s.meditationReminderMinute + deltaMinutes + 1440) % 1440
            s.copy(
                meditationReminderHour = total / 60,
                meditationReminderMinute = total % 60,
                lastMeditationReminderDate = "",
            )
        }
    }

    fun toggleTestReminderAlert() {
        if (ReminderAlarmController.isRinging.value) {
            ReminderAlarmController.stopAlarm(lightContext.notifications)
        } else {
            val s = _settings.value
            ReminderAlarmController.triggerReminderAlert(
                filesDir = lightContext.filesDir,
                playChime = s.meditationChimeSound,
                vibrate = s.meditationVibrate,
                notifications = lightContext.notifications,
                notificationTitle = "Journal Reminder",
                notificationText = "Screen-off alerts are working.",
            )
        }
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        stopBreathing()
        super.onScreenHide(screen)
    }

    override fun onAppPause() {
        stopBreathing()
        super.onAppPause()
    }

    override fun onCleared() {
        stopBreathing()
        super.onCleared()
    }
}

class WellnessScreen(
    private val sealedActivity: SealedLightActivity,
    private val initialTab: WellnessTab = WellnessTab.MEDITATE,
) : LightScreen<Unit, WellnessViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)

    override val viewModelClass: Class<WellnessViewModel>
        get() = WellnessViewModel::class.java

    override fun createViewModel() = WellnessViewModel(repository, lightContext, sealedActivity).also {
        if (initialTab != WellnessTab.MEDITATE) {
            it.selectTab(initialTab)
        }
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val tab by viewModel.tab.collectAsState()
        val medMinutes by viewModel.meditationMinutes.collectAsState()
        val remainingSec by viewModel.remainingSeconds.collectAsState()
        val timerRunning by viewModel.timerRunning.collectAsState()
        val timerCompleted by viewModel.timerCompleted.collectAsState()
        val activePhaseLabel by viewModel.activePhaseLabel.collectAsState()
        val alarmRinging by viewModel.alarmRinging.collectAsState()
        val pattern by viewModel.pattern.collectAsState()
        val breathActive by viewModel.breathingActive.collectAsState()
        val breathPhase by viewModel.breathPhase.collectAsState()
        val breathCountdown by viewModel.breathCountdown.collectAsState()
        val breathCycles by viewModel.breathCycles.collectAsState()
        val settings by viewModel.settings.collectAsState()
        val totalCalmMinutes by viewModel.totalCalmMinutes.collectAsState()
        val notificationsGranted by viewModel.notificationsGranted.collectAsState()
        val notifPermissionLauncher = rememberPermissionRequestLauncher(Manifest.permission.POST_NOTIFICATIONS)

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val sidePad = 1.5f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .swipeToBack { goBack() },
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    LightTopBar(
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.BACK,
                            onClick = { goBack() },
                        ),
                        center = LightTopBarCenter.Text("Wellness"),
                        modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = sidePad, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        WellnessTab.entries.forEach { t ->
                            val selected = t == tab
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .background(if (selected) content else bg, RoundedCornerShape(5.dp))
                                    .border(
                                        1.dp,
                                        content.copy(alpha = if (selected) 1f else 0.45f),
                                        RoundedCornerShape(5.dp),
                                    )
                                    .lightClickable { viewModel.selectTab(t) }
                                    .padding(vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = t.label,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) bg else content,
                                )
                            }
                        }
                    }

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = sidePad),
                    ) {
                        when (tab) {
                            WellnessTab.MEDITATE -> {
                                Spacer(modifier = Modifier.height(12.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad)
                                        .border(
                                            width = if (timerRunning) 2.dp else 1.dp,
                                            color = content.copy(alpha = if (timerRunning) 0.9f else 0.4f),
                                            shape = RoundedCornerShape(8.dp),
                                        )
                                        .padding(vertical = 26.dp, horizontal = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        val mins = remainingSec / 60
                                        val secs = remainingSec % 60
                                        Text(
                                            text = String.format(Locale.US, "%d:%02d", mins, secs),
                                            fontSize = 54.sp,
                                            fontWeight = FontWeight.Light,
                                            color = content,
                                        )
                                        if (timerCompleted || timerRunning) {
                                            Spacer(modifier = Modifier.height(6.dp))
                                            LightText(
                                                text = when {
                                                    timerCompleted -> "Complete"
                                                    activePhaseLabel.isNotBlank() -> activePhaseLabel
                                                    else -> "Running"
                                                },
                                                variant = LightTextVariant.Detail,
                                                lighten = true,
                                            )
                                        }
                                    }
                                }

                                Spacer(modifier = Modifier.height(12.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(2, 5, 10, 15, 20, 30).forEach { m ->
                                        val sel = medMinutes == m
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .background(if (sel) content else bg, RoundedCornerShape(5.dp))
                                                .border(1.dp, content.copy(alpha = if (sel) 1f else 0.45f), RoundedCornerShape(5.dp))
                                                .lightClickable { viewModel.setMeditationMinutes(m) }
                                                .padding(vertical = 7.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = "${m}m",
                                                fontSize = 12.sp,
                                                color = if (sel) bg else content,
                                            )
                                        }
                                    }
                                }

                                Spacer(modifier = Modifier.height(12.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .weight(1.3f)
                                            .background(content, RoundedCornerShape(6.dp))
                                            .lightClickable { viewModel.toggleMeditation() }
                                            .padding(vertical = 12.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = if (timerRunning) "Pause" else "Start",
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = bg,
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                                            .lightClickable { viewModel.resetMeditation() }
                                            .padding(vertical = 12.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LightText(text = "Reset", variant = LightTextVariant.Detail)
                                    }
                                }

                                Spacer(modifier = Modifier.height(10.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    AlertToggleChip(
                                        label = "Chime",
                                        enabled = settings.meditationChimeSound,
                                        onClick = { viewModel.toggleMeditationChime() },
                                        modifier = Modifier.weight(1f),
                                    )
                                    AlertToggleChip(
                                        label = "Tones",
                                        enabled = settings.meditationStartTone,
                                        onClick = { viewModel.toggleMeditationStartTone() },
                                        modifier = Modifier.weight(1f),
                                    )
                                    AlertToggleChip(
                                        label = "Buzz",
                                        enabled = settings.meditationVibrate,
                                        onClick = { viewModel.toggleMeditationVibrate() },
                                        modifier = Modifier.weight(1f),
                                    )
                                }

                                // Custom Routine: Breathing cycles -> Silent Meditation Timer (1-tap start)
                                Spacer(modifier = Modifier.height(14.dp))
                                val customPat = BreathingPattern.fromIdOrNull(settings.customBreathPattern)
                                val customCycles = if (customPat != null) settings.customBreathCycles else 0
                                val customSummary = MeditationTimerController.customSummaryLabel(
                                    breathPattern = customPat,
                                    breathCycles = customCycles,
                                    meditationMinutes = settings.customMeditationMinutes,
                                )
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad)
                                        .border(1.dp, content.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                                        .padding(10.dp),
                                ) {
                                    LightText(
                                        text = "CUSTOM ROUTINE",
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))

                                    // Breathing pattern selector
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        val breathOptions = listOf("NONE" to "No Breath") +
                                            BreathingPattern.entries.map { it.name to it.shortLabel }
                                        breathOptions.forEach { (id, label) ->
                                            val sel = settings.customBreathPattern.equals(id, ignoreCase = true)
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .background(if (sel) content else bg, RoundedCornerShape(4.dp))
                                                    .border(
                                                        1.dp,
                                                        content.copy(alpha = if (sel) 1f else 0.45f),
                                                        RoundedCornerShape(4.dp),
                                                    )
                                                    .lightClickable { viewModel.setCustomBreathPattern(id) }
                                                    .padding(vertical = 6.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = label,
                                                    fontSize = 11.sp,
                                                    fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                                    color = if (sel) bg else content,
                                                )
                                            }
                                        }
                                    }

                                    // Cycle count stepper (shown when a breathing pattern is active)
                                    if (customPat != null) {
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = "Cycles",
                                                fontSize = 12.sp,
                                                color = content.copy(alpha = 0.78f),
                                                modifier = Modifier.weight(1f),
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .border(1.dp, content.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                                                    .lightClickable { viewModel.stepCustomBreathCycles(-1) }
                                                    .padding(horizontal = 12.dp, vertical = 5.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(text = "−", fontSize = 13.sp, color = content)
                                            }
                                            Text(
                                                text = "${settings.customBreathCycles}",
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = content,
                                                modifier = Modifier.padding(horizontal = 6.dp),
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .border(1.dp, content.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                                                    .lightClickable { viewModel.stepCustomBreathCycles(1) }
                                                    .padding(horizontal = 12.dp, vertical = 5.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(text = "+", fontSize = 13.sp, color = content)
                                            }
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(8.dp))
                                    // Timer duration selector for custom routine
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        listOf(0, 2, 5, 10, 15, 20, 30).forEach { m ->
                                            val sel = settings.customMeditationMinutes == m
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .background(if (sel) content else bg, RoundedCornerShape(4.dp))
                                                    .border(
                                                        1.dp,
                                                        content.copy(alpha = if (sel) 1f else 0.45f),
                                                        RoundedCornerShape(4.dp),
                                                    )
                                                    .lightClickable { viewModel.setCustomMeditationMinutes(m) }
                                                    .padding(vertical = 6.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = if (m == 0) "0m" else "${m}m",
                                                    fontSize = 11.sp,
                                                    color = if (sel) bg else content,
                                                )
                                            }
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(10.dp))
                                    val canStartCustom = customCycles > 0 || settings.customMeditationMinutes > 0
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(
                                                if (canStartCustom) content else content.copy(alpha = 0.25f),
                                                RoundedCornerShape(5.dp),
                                            )
                                            .lightClickable {
                                                if (canStartCustom) viewModel.startCustomRoutine()
                                            }
                                            .padding(vertical = 11.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = if (canStartCustom) "Start · $customSummary" else "Select Routine",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = bg,
                                        )
                                    }
                                }

                                if (timerCompleted) {
                                    Spacer(modifier = Modifier.height(12.dp))
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = sidePad)
                                            .border(1.dp, content.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
                                            .lightClickable {
                                                navigateTo(screenFactory = { act ->
                                                    EntryEditorScreen(
                                                        act,
                                                        entryId = null,
                                                        initialPrompt = "What surfaced during your $medMinutes-minute quiet session?",
                                                    )
                                                })
                                            }
                                            .padding(vertical = 11.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LightText(text = "Reflect in Journal", variant = LightTextVariant.Paragraph)
                                    }
                                }

                                if (totalCalmMinutes > 0) {
                                    Spacer(modifier = Modifier.height(14.dp))
                                    LightText(
                                        text = "$totalCalmMinutes min logged",
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad, bottom = 18.dp),
                                    )
                                } else {
                                    Spacer(modifier = Modifier.height(18.dp))
                                }
                            }

                            WellnessTab.BREATHE -> {
                                Spacer(modifier = Modifier.height(14.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad)
                                        .border(
                                            width = if (breathActive) 2.dp else 1.dp,
                                            color = content.copy(alpha = if (breathActive) 0.9f else 0.4f),
                                            shape = RoundedCornerShape(8.dp),
                                        )
                                        .padding(vertical = 28.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                            text = breathPhase,
                                            fontSize = 34.sp,
                                            fontWeight = FontWeight.Light,
                                            color = content,
                                        )
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = if (breathActive) "$breathCountdown" else pattern.subtitle,
                                            fontSize = if (breathActive) 38.sp else 13.sp,
                                            fontWeight = if (breathActive) FontWeight.Normal else FontWeight.Light,
                                            color = content.copy(alpha = if (breathActive) 1f else 0.7f),
                                        )
                                        if (breathCycles > 0) {
                                            Spacer(modifier = Modifier.height(6.dp))
                                            LightText(
                                                text = "$breathCycles cycles",
                                                variant = LightTextVariant.Detail,
                                                lighten = true,
                                            )
                                        }
                                    }
                                }

                                Spacer(modifier = Modifier.height(14.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    BreathingPattern.entries.forEach { p ->
                                        val sel = p == pattern
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .background(if (sel) content else bg, RoundedCornerShape(5.dp))
                                                .border(1.dp, content.copy(alpha = if (sel) 1f else 0.45f), RoundedCornerShape(5.dp))
                                                .lightClickable { viewModel.selectPattern(p) }
                                                .padding(vertical = 8.dp, horizontal = 4.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = p.label,
                                                fontSize = 11.sp,
                                                color = if (sel) bg else content,
                                            )
                                        }
                                    }
                                }

                                Spacer(modifier = Modifier.height(14.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad)
                                        .background(content, RoundedCornerShape(6.dp))
                                        .lightClickable { viewModel.toggleBreathing() }
                                        .padding(vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (breathActive) "Stop" else "Begin",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = bg,
                                    )
                                }

                                Spacer(modifier = Modifier.height(18.dp))
                            }

                            WellnessTab.REMINDERS -> {
                                Spacer(modifier = Modifier.height(10.dp))

                                if (!notificationsGranted) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = sidePad, bottom = 10.dp)
                                            .border(1.dp, content.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
                                            .padding(10.dp),
                                    ) {
                                        LightText(
                                            text = "Allow Notifications for Screen-Off Buzzes",
                                            variant = LightTextVariant.Detail,
                                        )
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(content, RoundedCornerShape(5.dp))
                                                .lightClickable { notifPermissionLauncher?.launch() }
                                                .padding(vertical = 8.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = "Allow Alerts",
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = bg,
                                            )
                                        }
                                    }
                                }

                                ReminderScheduleCard(
                                    title = "Journal",
                                    enabled = settings.journalReminderEnabled,
                                    timeLabel = formatTime12h(settings.journalReminderHour, settings.journalReminderMinute),
                                    onToggle = {
                                        val enabledNow = viewModel.toggleJournalReminder()
                                        if (enabledNow && !notificationsGranted) {
                                            notifPermissionLauncher?.launch()
                                        }
                                    },
                                    onStep = { delta -> viewModel.stepJournalReminder(delta) },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                Spacer(modifier = Modifier.height(10.dp))

                                ReminderScheduleCard(
                                    title = "Meditation",
                                    enabled = settings.meditationReminderEnabled,
                                    timeLabel = formatTime12h(settings.meditationReminderHour, settings.meditationReminderMinute),
                                    onToggle = {
                                        val enabledNow = viewModel.toggleMeditationReminder()
                                        if (enabledNow && !notificationsGranted) {
                                            notifPermissionLauncher?.launch()
                                        }
                                    },
                                    onStep = { delta -> viewModel.stepMeditationReminder(delta) },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                Spacer(modifier = Modifier.height(10.dp))

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    AlertToggleChip(
                                        label = "Chime",
                                        enabled = settings.meditationChimeSound,
                                        onClick = { viewModel.toggleMeditationChime() },
                                        modifier = Modifier.weight(1f),
                                    )
                                    AlertToggleChip(
                                        label = "Buzz",
                                        enabled = settings.meditationVibrate,
                                        onClick = { viewModel.toggleMeditationVibrate() },
                                        modifier = Modifier.weight(1f),
                                    )
                                }

                                Spacer(modifier = Modifier.height(10.dp))

                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad, bottom = 18.dp)
                                        .background(if (alarmRinging) content else bg, RoundedCornerShape(6.dp))
                                        .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                                        .lightClickable {
                                            if (!notificationsGranted) notifPermissionLauncher?.launch()
                                            viewModel.toggleTestReminderAlert()
                                        }
                                        .padding(vertical = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (alarmRinging) "Stop Alert" else "Test Alert",
                                        fontSize = 13.sp,
                                        fontWeight = if (alarmRinging) FontWeight.Bold else FontWeight.Normal,
                                        color = if (alarmRinging) bg else content,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AlertToggleChip(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background
    Row(
        modifier = modifier
            .border(1.dp, content.copy(alpha = if (enabled) 0.85f else 0.35f), RoundedCornerShape(5.dp))
            .lightClickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            color = content,
        )
        Box(
            modifier = Modifier
                .background(if (enabled) content else bg, RoundedCornerShape(3.dp))
                .border(1.dp, content.copy(alpha = 0.6f), RoundedCornerShape(3.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Text(
                text = if (enabled) "ON" else "OFF",
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = if (enabled) bg else content,
            )
        }
    }
}

@Composable
private fun ReminderScheduleCard(
    title: String,
    enabled: Boolean,
    timeLabel: String,
    onToggle: () -> Unit,
    onStep: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background

    Column(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, content.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
            .padding(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LightText(
                text = title,
                variant = LightTextVariant.Paragraph,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = timeLabel,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = content,
                modifier = Modifier.padding(end = 10.dp),
            )
            Box(
                modifier = Modifier
                    .background(if (enabled) content else bg, RoundedCornerShape(4.dp))
                    .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = if (enabled) "ON" else "OFF",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (enabled) bg else content,
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf(
                "−1h" to -60,
                "−15m" to -15,
                "+15m" to 15,
                "+1h" to 60,
            ).forEach { (label, delta) ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .border(1.dp, content.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                        .lightClickable { onStep(delta) }
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        fontSize = 12.sp,
                        color = content,
                    )
                }
            }
        }
    }
}

internal fun formatTime12h(hour24: Int, minute: Int): String {
    val amPm = if (hour24 < 12) "AM" else "PM"
    val h = when {
        hour24 == 0 -> 12
        hour24 > 12 -> hour24 - 12
        else -> hour24
    }
    return String.format(Locale.US, "%d:%02d %s", h, minute, amPm)
}
