package com.setholson.journal.ui

import android.Manifest
import android.view.KeyEvent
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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

/**
 * One-tap common breathing + stillness combinations so users can launch a favorite
 * routine immediately while still keeping full custom control below.
 */
data class MeditationQuickPreset(
    val id: String,
    val title: String,
    val subtitle: String,
    val breathPatternId: String,
    val breathCycles: Int,
    val meditationMinutes: Int,
) {
    fun totalSeconds(): Int {
        val pat = BreathingPattern.fromIdOrNull(breathPatternId)
        val breathSec = (pat?.cycleDurationSec() ?: 0) * (if (pat != null) breathCycles else 0)
        return breathSec + meditationMinutes * 60
    }
}

val COMMON_MEDITATION_PRESETS: List<MeditationQuickPreset> = listOf(
    MeditationQuickPreset(
        id = "box_2m_still_5m",
        title = "Box + 5m",
        subtitle = "2m breath · 5m still",
        breathPatternId = BreathingPattern.BOX.name,
        breathCycles = 8,
        meditationMinutes = 5,
    ),
    MeditationQuickPreset(
        id = "calm_478_still_5m",
        title = "4-7-8 + 5m",
        subtitle = "4 cycles · 5m still",
        breathPatternId = BreathingPattern.CALM_478.name,
        breathCycles = 4,
        meditationMinutes = 5,
    ),
    MeditationQuickPreset(
        id = "deep_55_still_10m",
        title = "5-5 + 10m",
        subtitle = "1m breath · 10m still",
        breathPatternId = BreathingPattern.DEEP_55.name,
        breathCycles = 6,
        meditationMinutes = 10,
    ),
    MeditationQuickPreset(
        id = "box_3m_still_15m",
        title = "Box + 15m",
        subtitle = "3m breath · 15m still",
        breathPatternId = BreathingPattern.BOX.name,
        breathCycles = 11,
        meditationMinutes = 15,
    ),
    MeditationQuickPreset(
        id = "still_10m",
        title = "Still 10m",
        subtitle = "Quiet stillness",
        breathPatternId = "NONE",
        breathCycles = 0,
        meditationMinutes = 10,
    ),
    MeditationQuickPreset(
        id = "still_25m",
        title = "Still 25m",
        subtitle = "Deep stillness",
        breathPatternId = "NONE",
        breathCycles = 0,
        meditationMinutes = 25,
    ),
)

internal const val MIN_CUSTOM_MEDITATION_MINUTES = 0
internal const val MAX_CUSTOM_MEDITATION_MINUTES = 180
internal const val MIN_CUSTOM_BREATH_CYCLES = 1
internal const val MAX_CUSTOM_BREATH_CYCLES = 30

internal fun clampCustomMeditationMinutes(minutes: Int): Int =
    minutes.coerceIn(MIN_CUSTOM_MEDITATION_MINUTES, MAX_CUSTOM_MEDITATION_MINUTES)

internal fun clampCustomBreathCycles(cycles: Int): Int =
    cycles.coerceIn(MIN_CUSTOM_BREATH_CYCLES, MAX_CUSTOM_BREATH_CYCLES)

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

    // ---- Custom Breathing + Meditation Routine & 1-Tap Quick Presets ----

    fun setCustomBreathPattern(patternName: String) {
        runCatching { sealedActivity.vibrator.click() }
        updateSettings { it.copy(customBreathPattern = patternName) }
    }

    fun stepCustomBreathCycles(delta: Int) {
        runCatching { sealedActivity.vibrator.click() }
        updateSettings { s ->
            s.copy(customBreathCycles = clampCustomBreathCycles(s.customBreathCycles + delta))
        }
    }

    fun setCustomMeditationMinutes(mins: Int) {
        runCatching { sealedActivity.vibrator.click() }
        updateSettings { it.copy(customMeditationMinutes = clampCustomMeditationMinutes(mins)) }
    }

    fun stepCustomMeditationMinutes(delta: Int) {
        runCatching { sealedActivity.vibrator.click() }
        updateSettings { s ->
            s.copy(customMeditationMinutes = clampCustomMeditationMinutes(s.customMeditationMinutes + delta))
        }
    }

    fun startQuickPreset(preset: MeditationQuickPreset) {
        runCatching { sealedActivity.vibrator.click() }
        val nextSettings = _settings.value.copy(
            customBreathPattern = preset.breathPatternId,
            customBreathCycles = if (preset.breathCycles > 0) preset.breathCycles else _settings.value.customBreathCycles,
            customMeditationMinutes = clampCustomMeditationMinutes(preset.meditationMinutes),
        )
        _settings.value = nextSettings
        MeditationTimerController.updateSettings(nextSettings)
        viewModelScope.launch {
            repository.saveSettings(nextSettings)
        }
        val pat = BreathingPattern.fromIdOrNull(preset.breathPatternId)
        val cycles = if (pat != null) preset.breathCycles else 0
        MeditationTimerController.startCustomSession(
            sealedActivity = sealedActivity,
            lightContext = lightContext,
            repository = repository,
            settings = nextSettings,
            breathPattern = pat,
            breathCycles = cycles,
            meditationMinutes = nextSettings.customMeditationMinutes,
        )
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

    fun startWheelRoutine(pattern: BreathingPattern?, cycles: Int, minutes: Int) {
        val nextSettings = _settings.value.copy(
            customBreathPattern = pattern?.name ?: "NONE",
            customBreathCycles = if (pattern != null) clampCustomBreathCycles(cycles) else _settings.value.customBreathCycles,
            customMeditationMinutes = clampCustomMeditationMinutes(minutes),
        )
        _settings.value = nextSettings
        MeditationTimerController.updateSettings(nextSettings)
        viewModelScope.launch { repository.saveSettings(nextSettings) }
        MeditationTimerController.startCustomSession(
            sealedActivity = sealedActivity,
            lightContext = lightContext,
            repository = repository,
            settings = nextSettings,
            breathPattern = pattern,
            breathCycles = if (pattern != null) clampCustomBreathCycles(cycles) else 0,
            meditationMinutes = clampCustomMeditationMinutes(minutes),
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

    fun setJournalReminderTime(hour24: Int, minute: Int) {
        updateSettings { s ->
            s.copy(
                journalReminderEnabled = true,
                journalReminderHour = hour24.coerceIn(0, 23),
                journalReminderMinute = minute.coerceIn(0, 59),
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

    fun setMeditationReminderTime(hour24: Int, minute: Int) {
        updateSettings { s ->
            s.copy(
                meditationReminderEnabled = true,
                meditationReminderHour = hour24.coerceIn(0, 23),
                meditationReminderMinute = minute.coerceIn(0, 59),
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
    private val wheelBridge = WheelHardwareBridge()

    override val viewModelClass: Class<WellnessViewModel>
        get() = WellnessViewModel::class.java

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (wheelBridge.onKeyDown(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        if (wheelBridge.onKeyMultiple(keyCode, repeatCount)) return true
        return super.onKeyMultiple(keyCode, repeatCount, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (wheelBridge.onKeyUp(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun willShow() {
        super.willShow()
        MeditationTimerController.setAppForeground(true)
    }

    override fun onAppPause() {
        MeditationTimerController.setAppForeground(false)
        super.onAppPause()
    }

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

        val wheelModeActive by WheelModeSession.active.collectAsState()
        var wheelStep by remember { mutableStateOf("PATTERN") } // PATTERN, CYCLES, MINUTES, ACTIVE
        var wheelSelectedIdx by remember { mutableIntStateOf(0) }
        var wheelPattern by remember { mutableStateOf<BreathingPattern?>(BreathingPattern.BOX) }
        var wheelCycles by remember { mutableIntStateOf(settings.customBreathCycles.coerceIn(1, 30)) }
        var wheelMinutes by remember { mutableIntStateOf(settings.customMeditationMinutes.coerceIn(0, 60)) }

        LaunchedEffect(wheelModeActive) {
            wheelBridge.captureTurns = wheelModeActive
        }

        val patternItems = remember(timerRunning, remainingSec, activePhaseLabel) {
            buildList {
                if (timerRunning) {
                    add(
                        WheelDialItem(
                            id = "resume",
                            title = "Active Session",
                            subtitle = activePhaseLabel.ifBlank { "In progress" },
                            trailing = String.format(Locale.US, "%d:%02d", remainingSec / 60, remainingSec % 60),
                        )
                    )
                }
                BreathingPattern.entries.forEach { pat ->
                    add(
                        WheelDialItem(
                            id = "pat_${pat.name}",
                            title = pat.label,
                            subtitle = "${pat.subtitle} · ${pat.cycleDurationSec()}s/cycle",
                            trailing = "›",
                        )
                    )
                }
                add(WheelDialItem("pat_NONE", "Stillness Only", subtitle = "Quiet timer without guided breath", trailing = "›"))
                COMMON_MEDITATION_PRESETS.forEach { preset ->
                    add(WheelDialItem("preset_${preset.id}", preset.title, subtitle = preset.subtitle, trailing = "Start"))
                }
            }
        }

        fun activatePatternItem(item: WheelDialItem) {
            when {
                item.id == "resume" -> wheelStep = "ACTIVE"
                item.id == "pat_NONE" -> {
                    wheelPattern = null
                    wheelMinutes = settings.customMeditationMinutes.coerceIn(1, 60)
                    wheelStep = "MINUTES"
                }
                item.id.startsWith("pat_") -> {
                    wheelPattern = BreathingPattern.fromIdOrNull(item.id.removePrefix("pat_")) ?: BreathingPattern.BOX
                    wheelCycles = settings.customBreathCycles.coerceIn(1, 30)
                    wheelStep = "CYCLES"
                }
                item.id.startsWith("preset_") -> {
                    val preset = COMMON_MEDITATION_PRESETS.firstOrNull { "preset_${it.id}" == item.id } ?: return
                    viewModel.startQuickPreset(preset)
                    wheelStep = "ACTIVE"
                }
            }
        }

        fun wheelGoBack() {
            when (wheelStep) {
                "ACTIVE" -> {
                    viewModel.resetMeditation()
                    wheelStep = "PATTERN"
                    wheelSelectedIdx = 0
                }
                "MINUTES" -> wheelStep = if (wheelPattern != null) "CYCLES" else "PATTERN"
                "CYCLES" -> wheelStep = "PATTERN"
                else -> WheelModeSession.set(false)
            }
        }

        WheelGestureEffect(
            bridge = wheelBridge,
            onTurnUp = {
                if (!wheelModeActive) return@WheelGestureEffect
                when (wheelStep) {
                    "CYCLES" -> wheelCycles = (wheelCycles - 1).coerceAtLeast(1)
                    "MINUTES" -> wheelMinutes = (wheelMinutes - 1).coerceAtLeast(if (wheelPattern == null) 1 else 0)
                    "PATTERN" -> if (patternItems.isNotEmpty()) wheelSelectedIdx = (wheelSelectedIdx - 1).coerceAtLeast(0)
                }
            },
            onTurnDown = {
                if (!wheelModeActive) return@WheelGestureEffect
                when (wheelStep) {
                    "CYCLES" -> wheelCycles = (wheelCycles + 1).coerceAtMost(30)
                    "MINUTES" -> wheelMinutes = (wheelMinutes + 1).coerceAtMost(60)
                    "PATTERN" -> if (patternItems.isNotEmpty()) wheelSelectedIdx = (wheelSelectedIdx + 1).coerceAtMost(patternItems.lastIndex)
                }
            },
            onSingleClick = {
                if (!wheelModeActive) return@WheelGestureEffect
                when (wheelStep) {
                    "CYCLES" -> {
                        wheelMinutes = settings.customMeditationMinutes.coerceIn(0, 60)
                        wheelStep = "MINUTES"
                    }
                    "MINUTES" -> {
                        viewModel.startWheelRoutine(wheelPattern, wheelCycles, wheelMinutes)
                        wheelStep = "ACTIVE"
                    }
                    "ACTIVE" -> {
                        if (timerCompleted) {
                            wheelStep = "PATTERN"
                            wheelSelectedIdx = 0
                        } else {
                            viewModel.startOrPauseRoutine()
                        }
                    }
                    else -> patternItems.getOrNull(wheelSelectedIdx.coerceIn(0, (patternItems.size - 1).coerceAtLeast(0)))
                        ?.let { activatePatternItem(it) }
                }
            },
            onDoubleClick = {
                if (WheelModeSession.toggle()) {
                    wheelStep = if (timerRunning) "ACTIVE" else "PATTERN"
                    wheelSelectedIdx = 0
                }
            },
        )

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
                                presets = listOf("7:30 AM" to (7 to 30), "8:30 PM" to (20 to 30), "9:30 PM" to (21 to 30)),
                                onToggle = {
                                    val enabledNow = viewModel.toggleJournalReminder()
                                    if (enabledNow && !notificationsGranted) {
                                        notifPermissionLauncher?.launch()
                                    }
                                },
                                onSelectPreset = { h, m ->
                                    viewModel.setJournalReminderTime(h, m)
                                    if (!notificationsGranted) notifPermissionLauncher?.launch()
                                },
                                onStep = { delta -> viewModel.stepJournalReminder(delta) },
                                modifier = Modifier.padding(end = sidePad),
                            )

                            Spacer(modifier = Modifier.height(10.dp))

                            ReminderScheduleCard(
                                title = "Meditation",
                                enabled = settings.meditationReminderEnabled,
                                timeLabel = formatTime12h(settings.meditationReminderHour, settings.meditationReminderMinute),
                                presets = listOf("7:00 AM" to (7 to 0), "12:30 PM" to (12 to 30), "9:00 PM" to (21 to 0)),
                                onToggle = {
                                    val enabledNow = viewModel.toggleMeditationReminder()
                                    if (enabledNow && !notificationsGranted) {
                                        notifPermissionLauncher?.launch()
                                    }
                                },
                                onSelectPreset = { h, m ->
                                    viewModel.setMeditationReminderTime(h, m)
                                    if (!notificationsGranted) notifPermissionLauncher?.launch()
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

                            // 1-Tap Quick Starts (Common Breathing + Stillness Combinations)
                            Spacer(modifier = Modifier.height(16.dp))
                            LightText(
                                text = "1-TAP QUICK START",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                            )

                            COMMON_MEDITATION_PRESETS.chunked(2).forEach { rowPresets ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad, bottom = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    rowPresets.forEach { preset ->
                                        val isCurrent = settings.customBreathPattern.equals(preset.breathPatternId, ignoreCase = true) &&
                                            settings.customMeditationMinutes == preset.meditationMinutes &&
                                            (preset.breathCycles == 0 || settings.customBreathCycles == preset.breathCycles)
                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .background(if (isCurrent && timerRunning) content else bg, RoundedCornerShape(6.dp))
                                                .border(
                                                    width = if (isCurrent) 1.5.dp else 1.dp,
                                                    color = content.copy(alpha = if (isCurrent) 0.9f else 0.45f),
                                                    shape = RoundedCornerShape(6.dp),
                                                )
                                                .lightClickable { viewModel.startQuickPreset(preset) }
                                                .padding(horizontal = 8.dp, vertical = 8.dp),
                                        ) {
                                            Text(
                                                text = preset.title,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (isCurrent && timerRunning) bg else content,
                                            )
                                            Spacer(modifier = Modifier.height(2.dp))
                                            Text(
                                                text = preset.subtitle,
                                                fontSize = 11.sp,
                                                color = (if (isCurrent && timerRunning) bg else content).copy(alpha = 0.72f),
                                            )
                                        }
                                    }
                                    if (rowPresets.size == 1) {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }

                            // Custom Routine Configuration: Breathing + Custom Stillness Time
                            Spacer(modifier = Modifier.height(12.dp))
                            LightText(
                                text = "CUSTOM BREATHING",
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
                                val breathSec = customPat.cycleDurationSec() * settings.customBreathCycles
                                val breathTimeLabel = String.format(Locale.US, "%d:%02d", breathSec / 60, breathSec % 60)
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Text(
                                        text = "${settings.customBreathCycles} cyc ($breathTimeLabel)",
                                        fontSize = 12.sp,
                                        color = content.copy(alpha = 0.82f),
                                        modifier = Modifier.weight(1f),
                                    )
                                    listOf("−5" to -5, "−1" to -1, "+1" to 1, "+5" to 5).forEach { (lbl, d) ->
                                        Box(
                                            modifier = Modifier
                                                .border(1.dp, content.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                                                .lightClickable { viewModel.stepCustomBreathCycles(d) }
                                                .padding(horizontal = 8.dp, vertical = 5.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(text = lbl, fontSize = 12.sp, color = content)
                                        }
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(14.dp))
                            LightText(
                                text = "CUSTOM STILLNESS TIME",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                            )

                            // Custom minute stepper (supports any exact time 0..180 min, e.g. 7m, 25m, 45m)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                listOf("−5m" to -5, "−1m" to -1).forEach { (lbl, d) ->
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .border(1.dp, content.copy(alpha = 0.5f), RoundedCornerShape(5.dp))
                                            .lightClickable { viewModel.stepCustomMeditationMinutes(d) }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(text = lbl, fontSize = 12.sp, color = content)
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1.3f)
                                        .border(1.dp, content.copy(alpha = 0.85f), RoundedCornerShape(5.dp))
                                        .padding(vertical = 7.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "${settings.customMeditationMinutes} min",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = content,
                                    )
                                }
                                listOf("+1m" to 1, "+5m" to 5).forEach { (lbl, d) ->
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .border(1.dp, content.copy(alpha = 0.5f), RoundedCornerShape(5.dp))
                                            .lightClickable { viewModel.stepCustomMeditationMinutes(d) }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(text = lbl, fontSize = 12.sp, color = content)
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                listOf(0, 5, 10, 15, 20, 25, 30).forEach { m ->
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

                if (wheelModeActive) {
                    when (wheelStep) {
                        "CYCLES" -> {
                            val pat = wheelPattern ?: BreathingPattern.BOX
                            val totalSec = pat.cycleDurationSec() * wheelCycles
                            val durStr = if (totalSec >= 60) "${totalSec / 60}m ${totalSec % 60}s total" else "${totalSec}s total"
                            WheelValueDial(
                                title = pat.label,
                                stepHint = "MEDITATION · STEP 2 OF 3 · CYCLES",
                                valueText = "$wheelCycles ${if (wheelCycles == 1) "Cycle" else "Cycles"}",
                                subtitle = durStr,
                                prevLabel = if (wheelCycles > 1) "${wheelCycles - 1} cycles" else null,
                                nextLabel = if (wheelCycles < 30) "${wheelCycles + 1} cycles" else null,
                                onConfirm = {
                                    wheelMinutes = settings.customMeditationMinutes.coerceIn(0, 60)
                                    wheelStep = "MINUTES"
                                },
                                onBack = { wheelGoBack() },
                                onExit = { WheelModeSession.set(false) },
                            )
                        }
                        "MINUTES" -> {
                            val minMins = if (wheelPattern == null) 1 else 0
                            WheelValueDial(
                                title = "Stillness Timer",
                                stepHint = if (wheelPattern != null) "MEDITATION · STEP 3 OF 3 · STILLNESS" else "MEDITATION · DURATION",
                                valueText = if (wheelMinutes == 0) "Breath Only" else "$wheelMinutes min",
                                subtitle = if (wheelPattern != null) "$wheelCycles cycles of ${wheelPattern!!.shortLabel}" else "Quiet stillness",
                                prevLabel = if (wheelMinutes > minMins) {
                                    if (wheelMinutes - 1 == 0) "Breath Only" else "${wheelMinutes - 1} min"
                                } else {
                                    null
                                },
                                nextLabel = if (wheelMinutes < 60) "${wheelMinutes + 1} min" else null,
                                onConfirm = {
                                    viewModel.startWheelRoutine(wheelPattern, wheelCycles, wheelMinutes)
                                    wheelStep = "ACTIVE"
                                },
                                onBack = { wheelGoBack() },
                                onExit = { WheelModeSession.set(false) },
                            )
                        }
                        "ACTIVE" -> {
                            val phaseText = when {
                                timerCompleted -> "Complete"
                                activePhaseLabel.isNotBlank() -> activePhaseLabel
                                timerRunning -> "Stillness"
                                else -> "Paused"
                            }
                            WheelMeditationActiveOverlay(
                                phaseText = phaseText,
                                timeText = String.format(Locale.US, "%d:%02d", remainingSec / 60, remainingSec % 60),
                                isRunning = timerRunning,
                                isCompleted = timerCompleted,
                                onTogglePause = {
                                    if (timerCompleted) {
                                        wheelStep = "PATTERN"
                                        wheelSelectedIdx = 0
                                    } else {
                                        viewModel.startOrPauseRoutine()
                                    }
                                },
                                onStopBack = { wheelGoBack() },
                                onExit = { WheelModeSession.set(false) },
                            )
                        }
                        else -> {
                            WheelModeScaffold(
                                title = "Meditation",
                                stepHint = "MEDITATION · STEP 1 OF 3 · PATTERN",
                                items = patternItems,
                                selectedIndex = wheelSelectedIdx,
                                onSelectIndex = { wheelSelectedIdx = it },
                                onActivate = { activatePatternItem(it) },
                                onBack = { wheelGoBack() },
                                onExit = { WheelModeSession.set(false) },
                            )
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
    presets: List<Pair<String, Pair<Int, Int>>> = emptyList(),
    onToggle: () -> Unit,
    onSelectPreset: (Int, Int) -> Unit = { _, _ -> },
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

        if (presets.isNotEmpty()) {
            Spacer(modifier = Modifier.height(7.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                presets.forEach { (label, hm) ->
                    val active = enabled && timeLabel == label
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .background(if (active) content else bg, RoundedCornerShape(4.dp))
                            .border(1.dp, content.copy(alpha = if (active) 0.9f else 0.4f), RoundedCornerShape(4.dp))
                            .lightClickable { onSelectPreset(hm.first, hm.second) }
                            .padding(vertical = 5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            fontSize = 11.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) bg else content,
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(7.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            listOf(
                "−1h" to -60,
                "−15m" to -15,
                "−5m" to -5,
                "+5m" to 5,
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
                        fontSize = 11.sp,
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
