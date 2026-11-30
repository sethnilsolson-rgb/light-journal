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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

enum class WellnessTab(val label: String) {
    MEDITATE("Meditate"),
    REMINDERS("Reminders"),
}

class WellnessViewModel(
    private val repository: JournalRepository,
    private val lightContext: SealedLightContext,
    private val sealedActivity: SealedLightActivity,
) : LightViewModel<Unit>() {

    private val _tab = MutableStateFlow(WellnessTab.MEDITATE)
    val tab: StateFlow<WellnessTab> = _tab.asStateFlow()

    val remainingSeconds: StateFlow<Int> = MeditationTimerController.remainingSeconds
    val timerRunning: StateFlow<Boolean> = MeditationTimerController.isRunning
    val timerCompleted: StateFlow<Boolean> = MeditationTimerController.isCompleted
    val activePhaseLabel: StateFlow<String> = MeditationTimerController.activePhaseLabel

    val alarmRinging: StateFlow<Boolean> = ReminderAlarmController.isRinging

    private val _settings = MutableStateFlow(JournalSettings())
    val settings: StateFlow<JournalSettings> = _settings.asStateFlow()

    private val _notificationsGranted = MutableStateFlow(true)
    val notificationsGranted: StateFlow<Boolean> = _notificationsGranted.asStateFlow()

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        MeditationTimerController.attachContext(sealedActivity, lightContext, repository)
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        ReminderAlarmController.stopAlarm(lightContext.notifications)
        viewModelScope.launch {
            val loaded = repository.getSettings()
            _settings.value = loaded
            MeditationTimerController.updateSettings(loaded)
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
        _tab.value = newTab
    }

    // ---- Custom Breathing + Meditation Routine ----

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

    fun startOrPauseRoutine() {
        if (timerRunning.value) {
            MeditationTimerController.startOrPause(
                sealedActivity = sealedActivity,
                lightContext = lightContext,
                repository = repository,
                settings = _settings.value,
            )
            return
        }
        val pausedMidSession = activePhaseLabel.value.isNotBlank() &&
            !timerCompleted.value &&
            remainingSeconds.value > 0
        if (pausedMidSession) {
            MeditationTimerController.startOrPause(
                sealedActivity = sealedActivity,
                lightContext = lightContext,
                repository = repository,
                settings = _settings.value,
            )
            return
        }
        startCustomRoutine()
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

    fun resetMeditation() {
        runCatching { sealedActivity.vibrator.click() }
        MeditationTimerController.reset()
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
        val remainingSec by viewModel.remainingSeconds.collectAsState()
        val timerRunning by viewModel.timerRunning.collectAsState()
        val timerCompleted by viewModel.timerCompleted.collectAsState()
        val activePhaseLabel by viewModel.activePhaseLabel.collectAsState()
        val alarmRinging by viewModel.alarmRinging.collectAsState()
        val settings by viewModel.settings.collectAsState()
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
                        center = LightTopBarCenter.Text(
                            if (tab == WellnessTab.REMINDERS) "Reminders" else "Meditate",
                        ),
                        modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
                    )

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = sidePad),
                    ) {
                        if (tab == WellnessTab.REMINDERS) {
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
                        } else {
                            // Unified Custom Breathing + Meditation Routine
                            val customPat = BreathingPattern.fromIdOrNull(settings.customBreathPattern)
                            val customCycles = if (customPat != null) settings.customBreathCycles else 0
                            val plannedTotalSec =
                                (customPat?.cycleDurationSec() ?: 0) * customCycles +
                                    settings.customMeditationMinutes * 60
                            val customSummary = MeditationTimerController.customSummaryLabel(
                                breathPattern = customPat,
                                breathCycles = customCycles,
                                meditationMinutes = settings.customMeditationMinutes,
                            )
                            val isPausedMid = !timerRunning && !timerCompleted && activePhaseLabel.isNotBlank() && remainingSec > 0
                            val displaySec = if (timerRunning || isPausedMid || timerCompleted) remainingSec else plannedTotalSec
                            val canStart = customCycles > 0 || settings.customMeditationMinutes > 0

                            Spacer(modifier = Modifier.height(10.dp))

                            // Clean Countdown Display
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad)
                                    .border(
                                        width = if (timerRunning) 2.dp else 1.dp,
                                        color = content.copy(alpha = if (timerRunning) 0.9f else 0.4f),
                                        shape = RoundedCornerShape(8.dp),
                                    )
                                    .padding(vertical = 24.dp, horizontal = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    val mins = displaySec / 60
                                    val secs = displaySec % 60
                                    Text(
                                        text = String.format(Locale.US, "%d:%02d", mins, secs),
                                        fontSize = 54.sp,
                                        fontWeight = FontWeight.Light,
                                        color = content,
                                    )
                                    Spacer(modifier = Modifier.height(5.dp))
                                    LightText(
                                        text = when {
                                            timerCompleted -> "Complete"
                                            timerRunning && activePhaseLabel.isNotBlank() -> activePhaseLabel
                                            timerRunning -> "Running"
                                            isPausedMid -> "Paused"
                                            else -> customSummary
                                        },
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(12.dp))

                            // Primary Start / Pause / Resume + Reset
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                val primaryLabel = when {
                                    timerRunning -> "Pause"
                                    isPausedMid -> "Resume"
                                    canStart -> "Start"
                                    else -> "Select Time"
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1.4f)
                                        .background(
                                            if (canStart || timerRunning || isPausedMid) content else content.copy(alpha = 0.25f),
                                            RoundedCornerShape(6.dp),
                                        )
                                        .lightClickable {
                                            if (canStart || timerRunning || isPausedMid) {
                                                viewModel.startOrPauseRoutine()
                                            }
                                        }
                                        .padding(vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = primaryLabel,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = bg,
                                    )
                                }
                                if (timerRunning || isPausedMid || timerCompleted) {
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
                            }

                            if (timerCompleted) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .border(1.dp, content.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
                                            .lightClickable {
                                                navigateTo(screenFactory = { act ->
                                                    EntryEditorScreen(
                                                        act,
                                                        entryId = null,
                                                        initialPrompt = "What surfaced during your quiet session?",
                                                        startWithVoiceRecorder = true,
                                                    )
                                                })
                                            }
                                            .padding(vertical = 10.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LightText(text = "Voice Reflection", variant = LightTextVariant.Detail)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .border(1.dp, content.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
                                            .lightClickable {
                                                navigateTo(screenFactory = { act ->
                                                    EntryEditorScreen(
                                                        act,
                                                        entryId = null,
                                                        initialPrompt = "What surfaced during your quiet session?",
                                                    )
                                                })
                                            }
                                            .padding(vertical = 10.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LightText(text = "Write", variant = LightTextVariant.Detail)
                                    }
                                }
                            }

                            // Routine Configuration: Breathing + Silent Meditation
                            Spacer(modifier = Modifier.height(16.dp))
                            LightText(
                                text = "BREATHING",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                            )

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                val breathOptions = listOf("NONE" to "None") +
                                    BreathingPattern.entries.map { it.name to it.shortLabel }
                                breathOptions.forEach { (id, label) ->
                                    val sel = settings.customBreathPattern.equals(id, ignoreCase = true)
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .background(if (sel) content else bg, RoundedCornerShape(5.dp))
                                            .border(
                                                1.dp,
                                                content.copy(alpha = if (sel) 1f else 0.45f),
                                                RoundedCornerShape(5.dp),
                                            )
                                            .lightClickable { viewModel.setCustomBreathPattern(id) }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = label,
                                            fontSize = 12.sp,
                                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (sel) bg else content,
                                        )
                                    }
                                }
                            }

                            if (customPat != null) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = "Cycles (${customPat.label})",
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

                            Spacer(modifier = Modifier.height(14.dp))
                            LightText(
                                text = "MEDITATION",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                            )

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                listOf(0, 2, 5, 10, 15, 20, 30).forEach { m ->
                                    val sel = settings.customMeditationMinutes == m
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .background(if (sel) content else bg, RoundedCornerShape(5.dp))
                                            .border(
                                                1.dp,
                                                content.copy(alpha = if (sel) 1f else 0.45f),
                                                RoundedCornerShape(5.dp),
                                            )
                                            .lightClickable { viewModel.setCustomMeditationMinutes(m) }
                                            .padding(vertical = 7.dp),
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

                            Spacer(modifier = Modifier.height(14.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad, bottom = 20.dp),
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
