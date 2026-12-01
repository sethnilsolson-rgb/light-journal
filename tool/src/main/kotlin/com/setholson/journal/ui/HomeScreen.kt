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
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.designVerticalPxToSp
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
            val dividerColor = content.copy(alpha = 0.16f)
            val sidePad = 1.5f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    BatteryTopBar(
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
                        modifier = Modifier.padding(bottom = 4.dp),
                    )

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = sidePad),
                    ) {
                        Spacer(modifier = Modifier.height(6.dp))

                        // 1. Matching Voice & Write buttons (calm dark outlined — no glowing white)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = sidePad),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HomeActionButton(
                                label = "Voice",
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
                                modifier = Modifier.weight(1f),
                            )
                            HomeActionButton(
                                label = "Write",
                                onClick = {
                                    navigateTo(screenFactory = { act ->
                                        EntryEditorScreen(act, entryId = null, initialPrompt = null)
                                    })
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = dividerColor,
                            modifier = Modifier.padding(end = sidePad),
                        )

                        // 2. Meditate row matching E-Reader & Gospel Library row style
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = sidePad)
                                .lightClickable {
                                    navigateTo(screenFactory = { act ->
                                        WellnessScreen(act, initialTab = WellnessTab.MEDITATE)
                                    })
                                }
                                .padding(vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            val leftLabel = if (medRunning) {
                                val m = medRemainingSec / 60
                                val s = medRemainingSec % 60
                                String.format(Locale.US, "Meditating · %d:%02d", m, s)
                            } else {
                                "Meditate"
                            }
                            LightText(
                                text = leftLabel,
                                variant = LightTextVariant.Subheading,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            LightText(
                                text = if (medRunning) "In progress" else routineSummary,
                                variant = LightTextVariant.Superfine,
                                lighten = true,
                                maxLines = 1,
                                modifier = Modifier.padding(start = 10.dp),
                            )
                        }
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = dividerColor,
                            modifier = Modifier.padding(end = sidePad),
                        )

                        // Pending photo transcriptions banner (only when present, calm outlined style)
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
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad, top = 10.dp, bottom = 10.dp)
                                    .border(1.dp, content.copy(alpha = 0.32f), RoundedCornerShape(6.dp))
                                    .lightClickable {
                                        navigateTo(screenFactory = { act -> TranscriptionReviewScreen(act) })
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    LightText(
                                        text = bannerHeadline,
                                        variant = LightTextVariant.Detail,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    LightText(
                                        text = "Review",
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                        modifier = Modifier.padding(start = 8.dp),
                                    )
                                }
                                if (readyCount > 1) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    HomeActionButton(
                                        label = "Confirm All ($readyCount)",
                                        onClick = { viewModel.confirmAllReadyTranscriptions() },
                                    )
                                }
                            }
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = dividerColor,
                                modifier = Modifier.padding(end = sidePad),
                            )
                        }

                        // Active reminder banner (only when triggered)
                        if (settings.lastReminderBannerTitle.isNotBlank()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad, top = 10.dp, bottom = 10.dp)
                                    .border(1.dp, content.copy(alpha = 0.32f), RoundedCornerShape(6.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    LightText(
                                        text = settings.lastReminderBannerTitle,
                                        variant = LightTextVariant.Detail,
                                        modifier = Modifier.weight(1f),
                                    )
                                    LightText(
                                        text = "Dismiss",
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                        modifier = Modifier
                                            .lightClickable { viewModel.dismissReminderBanner() }
                                            .padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
                                    )
                                }
                                if (settings.lastReminderBannerBody.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    LightText(
                                        text = settings.lastReminderBannerBody,
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                val isMeditation = settings.lastReminderBannerKind == "meditation"
                                HomeActionButton(
                                    label = if (isMeditation) "Meditate" else "Voice Note",
                                    onClick = {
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
                                    },
                                )
                            }
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = dividerColor,
                                modifier = Modifier.padding(end = sidePad),
                            )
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
                                variant = LightTextVariant.Superfine,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, top = 10.dp, bottom = 10.dp),
                            )
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = dividerColor,
                                modifier = Modifier.padding(end = sidePad),
                            )
                        }

                        // 3. Previous year same-day journal entry ("On This Day") right below Meditate
                        if (onThisDay.isNotEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad, top = 12.dp, bottom = 12.dp),
                            ) {
                                LightText(
                                    text = "ON THIS DAY",
                                    variant = LightTextVariant.Superfine,
                                    lighten = true,
                                    modifier = Modifier.padding(bottom = 8.dp),
                                )

                                onThisDay.forEachIndexed { idx, past ->
                                    val yearsAgo = (currentYear - past.year).coerceAtLeast(1)
                                    val yrsLabel = if (yearsAgo == 1) "1 year ago" else "$yearsAgo years ago"
                                    val headline = past.title.ifBlank {
                                        past.body.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
                                    }.ifBlank {
                                        when {
                                            past.audioFiles.isNotEmpty() -> "Voice Memo"
                                            past.photoFiles.isNotEmpty() -> "Photo Entry"
                                            else -> "Untitled"
                                        }
                                    }
                                    val bodyPreview = if (past.title.isNotBlank() && past.body.isNotBlank()) {
                                        past.body.replace('\n', ' ').trim()
                                    } else {
                                        ""
                                    }

                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .border(
                                                width = 1.dp,
                                                color = content.copy(alpha = 0.28f),
                                                shape = RoundedCornerShape(6.dp),
                                            )
                                            .lightClickable {
                                                navigateTo(screenFactory = { act ->
                                                    EntryDetailScreen(act, entryId = past.id)
                                                })
                                            }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            LightText(
                                                text = "$yrsLabel · ${past.year}",
                                                variant = LightTextVariant.Superfine,
                                                lighten = true,
                                            )
                                            if (past.locationName.isNotBlank()) {
                                                LightText(
                                                    text = past.locationName.take(22),
                                                    variant = LightTextVariant.Superfine,
                                                    lighten = true,
                                                    maxLines = 1,
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(4.dp))
                                        LightText(
                                            text = headline,
                                            variant = LightTextVariant.Subheading,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (bodyPreview.isNotBlank()) {
                                            Spacer(modifier = Modifier.height(2.dp))
                                            LightText(
                                                text = bodyPreview,
                                                variant = LightTextVariant.Superfine,
                                                lighten = true,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    if (idx < onThisDay.lastIndex) {
                                        Spacer(modifier = Modifier.height(8.dp))
                                    }
                                }
                            }
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = dividerColor,
                                modifier = Modifier.padding(end = sidePad),
                            )
                        }

                        // Optional Daily Prompt (OFF by default unless toggled in Settings)
                        if (settings.showPromptOnHome) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad, top = 12.dp, bottom = 12.dp)
                                    .border(
                                        width = 1.dp,
                                        color = content.copy(alpha = 0.24f),
                                        shape = RoundedCornerShape(6.dp),
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    LightText(
                                        text = "PROMPT · ${dailyPrompt.category.uppercase(Locale.US)}",
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                    )
                                    LightText(
                                        text = "Shuffle",
                                        variant = LightTextVariant.Superfine,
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
                                Spacer(modifier = Modifier.height(10.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    HomeActionButton(
                                        label = "Voice",
                                        onClick = {
                                            navigateTo(screenFactory = { act ->
                                                EntryEditorScreen(
                                                    act,
                                                    entryId = null,
                                                    initialPrompt = dailyPrompt.text,
                                                    startWithVoiceRecorder = true,
                                                )
                                            })
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                    HomeActionButton(
                                        label = "Write",
                                        onClick = {
                                            navigateTo(screenFactory = { act ->
                                                EntryEditorScreen(
                                                    act,
                                                    entryId = null,
                                                    initialPrompt = dailyPrompt.text,
                                                )
                                            })
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = dividerColor,
                                modifier = Modifier.padding(end = sidePad),
                            )
                        }

                        // 4. All other journal entries in chronological order
                        Spacer(modifier = Modifier.height(12.dp))
                        LightText(
                            text = "ENTRIES",
                            variant = LightTextVariant.Superfine,
                            lighten = true,
                            modifier = Modifier.padding(end = sidePad, bottom = 4.dp),
                        )

                        if (entries.isEmpty()) {
                            LightText(
                                text = "No entries yet. Tap Voice or Write above to begin.",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, top = 6.dp, bottom = 20.dp),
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
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad, top = 10.dp, bottom = 2.dp),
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
                                    color = dividerColor,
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
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background
    Box(
        modifier = modifier
            .background(bg, RoundedCornerShape(5.dp))
            .border(
                width = 1.dp,
                color = content.copy(alpha = 0.42f),
                shape = RoundedCornerShape(5.dp),
            )
            .lightClickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        LightText(
            text = label,
            variant = LightTextVariant.Detail,
            lineHeight = 20f.designVerticalPxToSp(),
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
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
            .padding(vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LightText(
                text = dateLabel,
                variant = LightTextVariant.Superfine,
                lighten = true,
                modifier = Modifier.weight(1f),
            )
            if (entry.starred) {
                LightText(text = "★", variant = LightTextVariant.Superfine)
                Spacer(modifier = Modifier.width(6.dp))
            }
            if (entry.audioFiles.isNotEmpty()) {
                LightText(
                    text = "${entry.audioFiles.size} voice",
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                )
                if (entry.photoFiles.isNotEmpty()) Spacer(modifier = Modifier.width(6.dp))
            }
            if (entry.photoFiles.isNotEmpty()) {
                LightText(
                    text = "${entry.photoFiles.size} photo",
                    variant = LightTextVariant.Superfine,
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
            modifier = Modifier.padding(top = 3.dp),
        )

        if (entry.title.isNotBlank() && entry.body.isNotBlank()) {
            LightText(
                text = entry.body.replace('\n', ' ').trim(),
                variant = LightTextVariant.Superfine,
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
                variant = LightTextVariant.Superfine,
                lighten = true,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}
