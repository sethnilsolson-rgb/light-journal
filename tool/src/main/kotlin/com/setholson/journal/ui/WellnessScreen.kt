package com.setholson.journal.ui

import android.Manifest
import android.annotation.SuppressLint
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
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.JournalReminderScheduler
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.MeditationTimerController
import com.setholson.journal.db.JournalDatabase
import com.setholson.journal.model.BreathingPattern
import com.setholson.journal.model.JournalSettings
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.buildDatabase
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.shared.asKotlinResult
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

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

    // Screen-off capable Meditation Timer (backed by Detached LightAudioService)
    val meditationMinutes: StateFlow<Int> = MeditationTimerController.selectedMinutes
    val remainingSeconds: StateFlow<Int> = MeditationTimerController.remainingSeconds
    val timerRunning: StateFlow<Boolean> = MeditationTimerController.isRunning
    val timerCompleted: StateFlow<Boolean> = MeditationTimerController.isCompleted

    // Breathing Pacer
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

    // Schedule / Reminders & Alerts
    private val _settings = MutableStateFlow(JournalSettings())
    val settings: StateFlow<JournalSettings> = _settings.asStateFlow()

    private val _totalCalmMinutes = MutableStateFlow(0)
    val totalCalmMinutes: StateFlow<Int> = _totalCalmMinutes.asStateFlow()

    private val _testNoticeStatus = MutableStateFlow<String?>(null)
    val testNoticeStatus: StateFlow<String?> = _testNoticeStatus.asStateFlow()

    private var breathJob: Job? = null

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        MeditationTimerController.attachContext(sealedActivity, lightContext, repository)
        // Clear any pending LightOS standby asterisk once the user opens Wellness
        runCatching { lightContext.notifications.cancel() }
        viewModelScope.launch {
            _settings.value = repository.getSettings()
            _totalCalmMinutes.value = repository.getStats().totalMeditationMinutes
        }
    }

    fun selectTab(newTab: WellnessTab) {
        if (_tab.value != newTab) {
            stopBreathing()
            _testNoticeStatus.value = null
            _tab.value = newTab
        }
    }

    // ---- Meditation (runs while phone screen is OFF!) ----

    fun setMeditationMinutes(mins: Int) {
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
        MeditationTimerController.reset()
        viewModelScope.launch {
            _totalCalmMinutes.value = repository.getStats().totalMeditationMinutes
        }
    }

    fun toggleMeditationChime() {
        updateSettings { it.copy(meditationChimeSound = !it.meditationChimeSound) }
    }

    fun toggleMeditationVibrate() {
        updateSettings { it.copy(meditationVibrate = !it.meditationVibrate) }
    }

    // ---- Guided Breathing ----

    fun selectPattern(p: BreathingPattern) {
        stopBreathing()
        _pattern.value = p
    }

    fun toggleBreathing(onPhaseChangeHaptic: () -> Unit) {
        if (_breathingActive.value) {
            stopBreathing()
            return
        }
        _breathingActive.value = true
        _breathCycles.value = 0
        breathJob?.cancel()
        breathJob = viewModelScope.launch {
            val pat = _pattern.value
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
                    onPhaseChangeHaptic()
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
        viewModelScope.launch {
            repository.saveSettings(next)
            JournalReminderScheduler.sync(lightContext, next)
        }
    }

    fun toggleJournalReminder() {
        updateSettings { it.copy(journalReminderEnabled = !it.journalReminderEnabled) }
    }

    fun stepJournalReminder(deltaMinutes: Int) {
        updateSettings { s ->
            val total = (s.journalReminderHour * 60 + s.journalReminderMinute + deltaMinutes + 1440) % 1440
            s.copy(
                journalReminderHour = total / 60,
                journalReminderMinute = total % 60,
                // Reset today's delivered mark so adjusting to a new upcoming time today works
                lastJournalReminderDate = "",
            )
        }
    }

    fun toggleMeditationReminder() {
        updateSettings { it.copy(meditationReminderEnabled = !it.meditationReminderEnabled) }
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

    @SuppressLint("MissingPermission")
    fun sendTestNotification() {
        runCatching {
            lightContext.notifications.post(
                title = "Journal Reminder",
                text = "Screen-off notifications are ready. Lock phone to see the standby indicator.",
            )
            _testNoticeStatus.value = "Test notification sent! Check your LightOS alert / standby *."
        }.onFailure {
            _testNoticeStatus.value = "Could not send notification — please allow Notifications first."
        }
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        // IMPORTANT: Do NOT pause meditation on screen hide — it continues with screen off!
        stopBreathing()
        super.onScreenHide(screen)
    }

    override fun onAppPause() {
        // IMPORTANT: Do NOT pause meditation on screen lock / app pause!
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

    private var resumeCount by mutableIntStateOf(0)

    private val repository = JournalRepository.getInstance(
        dbProvider = {
            lightContext.buildDatabase(
                JournalDatabase::class.java,
                JournalRepository.DATABASE_NAME,
            ) {
                fallbackToDestructiveMigration(true)
            }
        },
        filesDir = lightContext.filesDir,
    )

    override val viewModelClass: Class<WellnessViewModel>
        get() = WellnessViewModel::class.java

    override fun createViewModel() = WellnessViewModel(repository, lightContext, sealedActivity).also {
        if (initialTab != WellnessTab.MEDITATE) {
            it.selectTab(initialTab)
        }
    }

    override fun willShow() {
        super.willShow()
        resumeCount++
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val tab by viewModel.tab.collectAsState()
        val medMinutes by viewModel.meditationMinutes.collectAsState()
        val remainingSec by viewModel.remainingSeconds.collectAsState()
        val timerRunning by viewModel.timerRunning.collectAsState()
        val timerCompleted by viewModel.timerCompleted.collectAsState()
        val pattern by viewModel.pattern.collectAsState()
        val breathActive by viewModel.breathingActive.collectAsState()
        val breathPhase by viewModel.breathPhase.collectAsState()
        val breathCountdown by viewModel.breathCountdown.collectAsState()
        val breathCycles by viewModel.breathCycles.collectAsState()
        val settings by viewModel.settings.collectAsState()
        val totalCalmMinutes by viewModel.totalCalmMinutes.collectAsState()
        val testNoticeStatus by viewModel.testNoticeStatus.collectAsState()
        val haptics = LocalHapticFeedback.current

        var notificationsGranted by remember { mutableStateOf(true) }
        val notificationPermissionLauncher =
            rememberPermissionRequestLauncher(Manifest.permission.POST_NOTIFICATIONS)

        LaunchedEffect(resumeCount) {
            notificationsGranted = checkPermission(Manifest.permission.POST_NOTIFICATIONS)
                .asKotlinResult
                .map { it.permissionResult == LightServiceMethod.GetPermission.Result.Granted }
                .getOrDefault(false)
        }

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
                                if (!notificationsGranted) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    NotificationPermissionBanner(
                                        onRequest = { notificationPermissionLauncher?.launch() },
                                        modifier = Modifier.padding(end = sidePad),
                                    )
                                }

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
                                        .padding(vertical = 24.dp, horizontal = 12.dp),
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
                                        Spacer(modifier = Modifier.height(6.dp))
                                        LightText(
                                            text = when {
                                                timerCompleted -> "Session complete • Logged"
                                                timerRunning -> "Running • Safe to turn screen off"
                                                else -> "Works with phone screen off"
                                            },
                                            variant = LightTextVariant.Detail,
                                            lighten = true,
                                        )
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
                                            .lightClickable {
                                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                if (!timerRunning && !notificationsGranted) {
                                                    notificationPermissionLauncher?.launch()
                                                }
                                                viewModel.toggleMeditation()
                                            }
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
                                // End-of-Session Alert Toggles
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    AlertToggleChip(
                                        label = "Bell Chime",
                                        enabled = settings.meditationChimeSound,
                                        onClick = { viewModel.toggleMeditationChime() },
                                        modifier = Modifier.weight(1f),
                                    )
                                    AlertToggleChip(
                                        label = "Vibrate",
                                        enabled = settings.meditationVibrate,
                                        onClick = { viewModel.toggleMeditationVibrate() },
                                        modifier = Modifier.weight(1f),
                                    )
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

                                Spacer(modifier = Modifier.height(14.dp))
                                LightText(
                                    text = "You can lock your phone while meditating — a singing-bowl chime, alarm vibration, and LightOS notification alert you when time is up.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                Spacer(modifier = Modifier.height(8.dp))
                                LightText(
                                    text = "Total logged mindfulness: $totalCalmMinutes min",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, bottom = 18.dp),
                                )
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
                                                text = "Cycles completed: $breathCycles",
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
                                        .lightClickable {
                                            viewModel.toggleBreathing {
                                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                        }
                                        .padding(vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (breathActive) "Stop" else "Begin Breathing",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = bg,
                                    )
                                }

                                Spacer(modifier = Modifier.height(10.dp))
                                LightText(
                                    text = "Gentle haptic pulses mark each phase so you can rest your eyes.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad),
                                )
                            }

                            WellnessTab.REMINDERS -> {
                                Spacer(modifier = Modifier.height(10.dp))

                                if (!notificationsGranted) {
                                    NotificationPermissionBanner(
                                        onRequest = { notificationPermissionLauncher?.launch() },
                                        modifier = Modifier.padding(end = sidePad, bottom = 10.dp),
                                    )
                                }

                                LightText(
                                    text = "DAILY ROUTINE REMINDERS",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, bottom = 8.dp),
                                )

                                ReminderScheduleCard(
                                    title = "Daily Journal Reminder",
                                    subtitle = "Notifies you with today's prompt even while screen is off",
                                    enabled = settings.journalReminderEnabled,
                                    timeLabel = formatTime12h(settings.journalReminderHour, settings.journalReminderMinute),
                                    onToggle = {
                                        if (!settings.journalReminderEnabled && !notificationsGranted) {
                                            notificationPermissionLauncher?.launch()
                                        }
                                        viewModel.toggleJournalReminder()
                                    },
                                    onStep = { delta -> viewModel.stepJournalReminder(delta) },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                Spacer(modifier = Modifier.height(12.dp))

                                ReminderScheduleCard(
                                    title = "Daily Meditation Reminder",
                                    subtitle = "Gentle daily alert for quiet stillness or breathing",
                                    enabled = settings.meditationReminderEnabled,
                                    timeLabel = formatTime12h(settings.meditationReminderHour, settings.meditationReminderMinute),
                                    onToggle = {
                                        if (!settings.meditationReminderEnabled && !notificationsGranted) {
                                            notificationPermissionLauncher?.launch()
                                        }
                                        viewModel.toggleMeditationReminder()
                                    },
                                    onStep = { delta -> viewModel.stepMeditationReminder(delta) },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                Spacer(modifier = Modifier.height(12.dp))

                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad)
                                        .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                                        .lightClickable {
                                            if (!notificationsGranted) {
                                                notificationPermissionLauncher?.launch()
                                            } else {
                                                viewModel.sendTestNotification()
                                            }
                                        }
                                        .padding(vertical = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    LightText(
                                        text = if (notificationsGranted) "Send Test Notification" else "Allow Notifications",
                                        variant = LightTextVariant.Detail,
                                    )
                                }

                                testNoticeStatus?.let { msg ->
                                    Spacer(modifier = Modifier.height(6.dp))
                                    LightText(
                                        text = msg,
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad),
                                    )
                                }

                                Spacer(modifier = Modifier.height(14.dp))
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = content.copy(alpha = 0.2f),
                                    modifier = Modifier.padding(end = sidePad),
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                LightText(
                                    text = "Works while the phone screen is off via LightOS notifications (asterisk on standby screen). Checks every ~15 min and stops completely when both reminders are OFF to protect battery.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, bottom = 18.dp),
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
private fun NotificationPermissionBanner(
    onRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(content, RoundedCornerShape(6.dp))
            .lightClickable(onClick = onRequest)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "Notifications OFF — Tap to enable screen-off alerts",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = bg,
            modifier = Modifier.weight(1f),
        )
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
    subtitle: String,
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
            Column(modifier = Modifier.weight(1f)) {
                LightText(text = title, variant = LightTextVariant.Paragraph)
                LightText(text = subtitle, variant = LightTextVariant.Detail, lighten = true)
            }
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

        Spacer(modifier = Modifier.height(10.dp))

        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = timeLabel,
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                color = content,
            )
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
