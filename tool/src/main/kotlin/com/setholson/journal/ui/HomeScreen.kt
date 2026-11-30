package com.setholson.journal.ui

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.JournalPrompt
import com.setholson.journal.data.JournalPrompts
import com.setholson.journal.data.JournalReminderScheduler
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.MeditationTimerController
import com.setholson.journal.data.PhotoTranscriptionQueue
import com.setholson.journal.data.ReminderAlarmController
import com.setholson.journal.model.BreathingPattern
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.setholson.journal.model.JournalSettings
import com.setholson.journal.model.JournalStats
import com.setholson.journal.model.PendingTranscription
import com.setholson.journal.model.PendingTranscriptionStatus
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.SimpleLightScreen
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
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class HomeViewModel(
    private val repository: JournalRepository,
    private val lightContext: SealedLightContext,
) : LightViewModel<Unit>() {

    private val _entries = MutableStateFlow<List<JournalEntry>>(emptyList())
    val entries: StateFlow<List<JournalEntry>> = _entries.asStateFlow()

    private val _onThisDay = MutableStateFlow<List<JournalEntry>>(emptyList())
    val onThisDay: StateFlow<List<JournalEntry>> = _onThisDay.asStateFlow()

    private val _stats = MutableStateFlow(JournalStats())
    val stats: StateFlow<JournalStats> = _stats.asStateFlow()

    private val _dailyPrompt = MutableStateFlow(todayPrompt())
    val dailyPrompt: StateFlow<JournalPrompt> = _dailyPrompt.asStateFlow()

    private val _settings = MutableStateFlow(JournalSettings())
    val settings: StateFlow<JournalSettings> = _settings.asStateFlow()

    val meditationRunning: StateFlow<Boolean> = MeditationTimerController.isRunning
    val meditationRemainingSec: StateFlow<Int> = MeditationTimerController.remainingSeconds
    val pendingTranscriptions: StateFlow<List<PendingTranscription>> = PhotoTranscriptionQueue.items
    val transcribingQueueActive: StateFlow<Boolean> = PhotoTranscriptionQueue.isProcessing

    private var appliedDefaultOledDark = false

    private fun todayPrompt(): JournalPrompt {
        val cal = Calendar.getInstance()
        return JournalPrompts.promptForDate(
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
        )
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        if (!appliedDefaultOledDark) {
            appliedDefaultOledDark = true
            LightThemeController.setDarkTheme()
        }
        ReminderAlarmController.stopAlarm(lightContext.notifications)
        PhotoTranscriptionQueue.ensureLoaded(repository)
        refresh()
    }

    fun confirmAllReadyTranscriptions() {
        viewModelScope.launch {
            PhotoTranscriptionQueue.confirmAllReady(repository)
            refresh()
        }
    }

    fun refresh() {
        viewModelScope.launch {
            _entries.value = repository.getAllEntries()
            _onThisDay.value = repository.getOnThisDayEntries()
            _stats.value = repository.getStats()
            val s = repository.getSettings()
            _settings.value = s
            JournalReminderScheduler.sync(lightContext, s)
        }
    }

    fun dismissReminderBanner() {
        viewModelScope.launch {
            val cleared = _settings.value.copy(
                lastReminderBannerTitle = "",
                lastReminderBannerBody = "",
                lastReminderBannerKind = "",
            )
            _settings.value = cleared
            repository.saveSettings(cleared)
        }
    }

    fun shufflePrompt() {
        _dailyPrompt.value = JournalPrompts.randomPrompt(excluding = _dailyPrompt.value)
    }
}

@InitialScreen
class HomeScreen(
    private val sealedActivity: SealedLightActivity,
) : LightScreen<Unit, HomeViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)

    override val viewModelClass: Class<HomeViewModel>
        get() = HomeViewModel::class.java

    override fun createViewModel(): HomeViewModel {
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        return HomeViewModel(repository, lightContext)
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val entries by viewModel.entries.collectAsState()
        val onThisDay by viewModel.onThisDay.collectAsState()
        val stats by viewModel.stats.collectAsState()
        val dailyPrompt by viewModel.dailyPrompt.collectAsState()
        val settings by viewModel.settings.collectAsState()
        val medRunning by viewModel.meditationRunning.collectAsState()
        val medRemainingSec by viewModel.meditationRemainingSec.collectAsState()
        val pendingTranscriptions by viewModel.pendingTranscriptions.collectAsState()
        val transcribingQueueActive by viewModel.transcribingQueueActive.collectAsState()

        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        val routinePattern = BreathingPattern.fromIdOrNull(settings.customBreathPattern)
        val routineSummary = MeditationTimerController.customSummaryLabel(
            breathPattern = routinePattern,
            breathCycles = if (routinePattern != null) settings.customBreathCycles else 0,
            meditationMinutes = settings.customMeditationMinutes,
        )

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val sidePad = 1.5f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    LightTopBar(
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.SEARCH,
                            onClick = {
                                navigateTo(screenFactory = { act -> JournalSearchScreen(act) })
                            },
                        ),
                        center = LightTopBarCenter.Text("Journal"),
                        rightButton = LightBarButton.LightIcon(
                            icon = LightIcons.SETTINGS,
                            onClick = {
                                navigateTo(screenFactory = { act -> SettingsScreen(act) })
                            },
                        ),
                        modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
                    )

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = sidePad),
                    ) {
                        Spacer(modifier = Modifier.height(6.dp))

                        // Voice-first primary action row (+ Voice primary, + Write secondary)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = sidePad),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HomeActionButton(
                                label = "Voice Note",
                                primary = true,
                                onClick = {
                                    navigateTo(screenFactory = { act ->
                                        EntryEditorScreen(
                                            act,
                                            entryId = null,
                                            initialPrompt = null,
                                            startWithVoiceRecorder = true,
                                        )
                                    })
                                },
                                modifier = Modifier.weight(1.3f),
                            )
                            HomeActionButton(
                                label = "Write",
                                primary = false,
                                onClick = {
                                    navigateTo(screenFactory = { act ->
                                        EntryEditorScreen(act, entryId = null, initialPrompt = null)
                                    })
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // Quiet single-row Meditate entry (or live countdown when running)
                        if (medRunning) {
                            val m = medRemainingSec / 60
                            val s = medRemainingSec % 60
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad)
                                    .background(content, RoundedCornerShape(6.dp))
                                    .lightClickable {
                                        navigateTo(screenFactory = { act ->
                                            WellnessScreen(act, initialTab = WellnessTab.MEDITATE)
                                        })
                                    }
                                    .padding(horizontal = 10.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = String.format(Locale.US, "Meditating · %d:%02d", m, s),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = bg,
                                )
                                Text(
                                    text = "Open →",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = bg,
                                )
                            }
                        } else {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad)
                                    .border(1.dp, content.copy(alpha = 0.32f), RoundedCornerShape(6.dp))
                                    .lightClickable {
                                        navigateTo(screenFactory = { act ->
                                            WellnessScreen(act, initialTab = WellnessTab.MEDITATE)
                                        })
                                    }
                                    .padding(horizontal = 10.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Meditate",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = content,
                                )
                                Text(
                                    text = "$routineSummary →",
                                    fontSize = 11.sp,
                                    color = content.copy(alpha = 0.72f),
                                )
                            }
                        }

                        if (pendingTranscriptions.isNotEmpty()) {
                            val totalPending = pendingTranscriptions.size
                            val readyCount = pendingTranscriptions.count { it.status == PendingTranscriptionStatus.READY }
                            val failedCount = pendingTranscriptions.count { it.status == PendingTranscriptionStatus.FAILED }
                            val bannerHeadline = when {
                                transcribingQueueActive -> "Transcribing… $readyCount/$totalPending ready"
                                readyCount == totalPending -> "$readyCount transcription${if (readyCount == 1) "" else "s"} to review"
                                failedCount > 0 && readyCount == 0 -> "$failedCount transcription${if (failedCount == 1) "" else "s"} need retry"
                                else -> "$totalPending transcription${if (totalPending == 1) "" else "s"} ($readyCount ready)"
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad)
                                    .border(1.5.dp, content.copy(alpha = 0.85f), RoundedCornerShape(6.dp))
                                    .lightClickable {
                                        navigateTo(screenFactory = { act -> TranscriptionReviewScreen(act) })
                                    }
                                    .padding(horizontal = 10.dp, vertical = 9.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = bannerHeadline,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = content,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = "Review →",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = content,
                                    )
                                }
                                if (readyCount > 1) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Box(
                                            modifier = Modifier
                                                .background(content, RoundedCornerShape(4.dp))
                                                .lightClickable { viewModel.confirmAllReadyTranscriptions() }
                                                .padding(horizontal = 10.dp, vertical = 4.dp),
                                        ) {
                                            Text(
                                                text = "Confirm All ($readyCount)",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = bg,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (settings.lastReminderBannerTitle.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad)
                                    .border(1.5.dp, content.copy(alpha = 0.85f), RoundedCornerShape(6.dp))
                                    .padding(10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = settings.lastReminderBannerTitle,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = content,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .lightClickable { viewModel.dismissReminderBanner() }
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        LightText(text = "Dismiss", variant = LightTextVariant.Detail, lighten = true)
                                    }
                                }
                                if (settings.lastReminderBannerBody.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(3.dp))
                                    LightText(
                                        text = settings.lastReminderBannerBody,
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                val isMeditation = settings.lastReminderBannerKind == "meditation"
                                Box(
                                    modifier = Modifier
                                        .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                                        .lightClickable {
                                            viewModel.dismissReminderBanner()
                                            if (isMeditation) {
                                                navigateTo(screenFactory = { act ->
                                                    WellnessScreen(act, initialTab = WellnessTab.MEDITATE)
                                                })
                                            } else {
                                                navigateTo(screenFactory = { act ->
                                                    EntryEditorScreen(
                                                        act,
                                                        entryId = null,
                                                        initialPrompt = dailyPrompt.text,
                                                        startWithVoiceRecorder = true,
                                                    )
                                                })
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    LightText(
                                        text = if (isMeditation) "Meditate" else "Voice Note",
                                        variant = LightTextVariant.Detail,
                                    )
                                }
                            }
                        }

                        // Optional Home Stats (OFF by default, toggleable in Settings)
                        if (settings.showStatsOnHome && (stats.totalEntries > 0 || stats.totalMeditationMinutes > 0)) {
                            val statText = buildString {
                                append("${stats.totalEntries} ${if (stats.totalEntries == 1) "entry" else "entries"}")
                                if (stats.currentStreakDays > 0) append(" · ${stats.currentStreakDays}d streak")
                                if (stats.totalMeditationMinutes > 0) append(" · ${stats.totalMeditationMinutes}m calm")
                            }
                            LightText(
                                text = statText,
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, top = 8.dp),
                            )
                        }

                        if (onThisDay.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(12.dp))
                            LightText(
                                text = "ON THIS DAY",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                            )

                            onThisDay.forEach { past ->
                                val yearsAgo = (currentYear - past.year).coerceAtLeast(1)
                                val yrsLabel = if (yearsAgo == 1) "1 year ago" else "$yearsAgo years ago"
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad, bottom = 8.dp)
                                        .border(
                                            width = 1.dp,
                                            color = content.copy(alpha = 0.55f),
                                            shape = RoundedCornerShape(6.dp),
                                        )
                                        .lightClickable {
                                            navigateTo(screenFactory = { act ->
                                                EntryDetailScreen(act, entryId = past.id)
                                            })
                                        }
                                        .padding(10.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = "$yrsLabel · ${past.year}",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = content,
                                        )
                                        if (past.locationName.isNotBlank()) {
                                            Text(
                                                text = past.locationName.take(22),
                                                fontSize = 11.sp,
                                                color = content.copy(alpha = 0.65f),
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(4.dp))
                                    val preview = past.title.ifBlank { past.body.lineSequence().firstOrNull().orEmpty() }
                                    val fallback = when {
                                        past.audioFiles.isNotEmpty() -> "(Voice memo)"
                                        past.photoFiles.isNotEmpty() -> "(Photo entry)"
                                        else -> "Untitled"
                                    }
                                    LightText(
                                        text = preview.ifBlank { fallback },
                                        variant = LightTextVariant.Paragraph,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }

                        // Optional Daily Prompt (toggleable in Settings; supports Voice or Write)
                        if (settings.showPromptOnHome) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad)
                                    .border(
                                        width = 1.dp,
                                        color = content.copy(alpha = 0.28f),
                                        shape = RoundedCornerShape(6.dp),
                                    )
                                    .padding(10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    LightText(
                                        text = "PROMPT · ${dailyPrompt.category.uppercase(Locale.US)}",
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                    )
                                    LightText(
                                        text = "Shuffle",
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier
                                            .lightClickable { viewModel.shufflePrompt() }
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                                Spacer(modifier = Modifier.height(5.dp))
                                LightText(
                                    text = dailyPrompt.text,
                                    variant = LightTextVariant.Paragraph,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                                            .lightClickable {
                                                navigateTo(screenFactory = { act ->
                                                    EntryEditorScreen(
                                                        act,
                                                        entryId = null,
                                                        initialPrompt = dailyPrompt.text,
                                                        startWithVoiceRecorder = true,
                                                    )
                                                })
                                            }
                                            .padding(horizontal = 10.dp, vertical = 4.dp),
                                    ) {
                                        LightText(text = "Voice", variant = LightTextVariant.Detail)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .border(1.dp, content.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
                                            .lightClickable {
                                                navigateTo(screenFactory = { act ->
                                                    EntryEditorScreen(
                                                        act,
                                                        entryId = null,
                                                        initialPrompt = dailyPrompt.text,
                                                    )
                                                })
                                            }
                                            .padding(horizontal = 10.dp, vertical = 4.dp),
                                    ) {
                                        LightText(text = "Write", variant = LightTextVariant.Detail)
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))
                        LightText(
                            text = "ENTRIES",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                        )

                        if (entries.isEmpty()) {
                            LightText(
                                text = "No entries yet.",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, top = 4.dp, bottom = 20.dp),
                            )
                        } else {
                            var lastMonthHeader = ""
                            val monthFmt = SimpleDateFormat("MMMM yyyy", Locale.US)
                            val dayFmt = SimpleDateFormat("EEE, MMM d · h:mm a", Locale.US)

                            entries.forEach { entry ->
                                val monthHeader = monthFmt.format(entry.createdAtEpochMs)
                                if (monthHeader != lastMonthHeader) {
                                    lastMonthHeader = monthHeader
                                    LightText(
                                        text = monthHeader.uppercase(Locale.US),
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad, top = 10.dp, bottom = 4.dp),
                                    )
                                }

                                JournalEntryRow(
                                    entry = entry,
                                    dateLabel = dayFmt.format(entry.createdAtEpochMs),
                                    onClick = {
                                        navigateTo(screenFactory = { act ->
                                            EntryDetailScreen(act, entryId = entry.id)
                                        })
                                    },
                                    modifier = Modifier.padding(end = sidePad),
                                )
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = content.copy(alpha = 0.16f),
                                    modifier = Modifier.padding(end = sidePad),
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(20.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeActionButton(
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background
    Box(
        modifier = modifier
            .background(if (primary) content else bg, RoundedCornerShape(6.dp))
            .border(
                width = 1.dp,
                color = content.copy(alpha = if (primary) 1f else 0.55f),
                shape = RoundedCornerShape(6.dp),
            )
            .lightClickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Normal,
            color = if (primary) bg else content,
        )
    }
}

@Composable
internal fun JournalEntryRow(
    entry: JournalEntry,
    dateLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 9.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LightText(
                text = dateLabel,
                variant = LightTextVariant.Detail,
                lighten = true,
                modifier = Modifier.weight(1f),
            )
            if (entry.starred) {
                LightText(text = "★", variant = LightTextVariant.Detail)
                Spacer(modifier = Modifier.width(6.dp))
            }
            if (entry.audioFiles.isNotEmpty()) {
                LightText(
                    text = "[${entry.audioFiles.size} voice]",
                    variant = LightTextVariant.Detail,
                    lighten = true,
                )
                if (entry.photoFiles.isNotEmpty()) Spacer(modifier = Modifier.width(5.dp))
            }
            if (entry.photoFiles.isNotEmpty()) {
                LightText(
                    text = "[${entry.photoFiles.size} img]",
                    variant = LightTextVariant.Detail,
                    lighten = true,
                )
            }
        }

        val headline = entry.title.ifBlank {
            entry.body.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        }.ifBlank {
            when {
                entry.audioFiles.isNotEmpty() -> "Voice Memo"
                entry.photoFiles.isNotEmpty() -> "Photo Entry"
                else -> "Untitled"
            }
        }

        LightText(
            text = headline,
            variant = LightTextVariant.Subheading,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )

        if (entry.title.isNotBlank() && entry.body.isNotBlank()) {
            LightText(
                text = entry.body.replace('\n', ' ').trim(),
                variant = LightTextVariant.Detail,
                lighten = true,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        val meta = listOfNotNull(
            entry.mood.takeIf { it != JournalMood.NONE }?.label,
            entry.locationName.takeIf { it.isNotBlank() },
            entry.weatherSummary.takeIf { it.isNotBlank() },
            entry.circumstances.takeIf { it.isNotBlank() },
        ).joinToString(" · ")

        if (meta.isNotBlank()) {
            LightText(
                text = meta,
                variant = LightTextVariant.Detail,
                lighten = true,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}
