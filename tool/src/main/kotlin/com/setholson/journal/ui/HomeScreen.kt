package com.setholson.journal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.JournalReminderScheduler
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.MeditationTimerController
import com.setholson.journal.data.PhotoTranscriptionQueue
import com.setholson.journal.data.ReminderAlarmController
import com.setholson.journal.model.BreathingPattern
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.setholson.journal.model.JournalSettings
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

    private val _settings = MutableStateFlow(JournalSettings())
    val settings: StateFlow<JournalSettings> = _settings.asStateFlow()

    val meditationRunning: StateFlow<Boolean> = MeditationTimerController.isRunning
    val meditationRemainingSec: StateFlow<Int> = MeditationTimerController.remainingSeconds
    val pendingTranscriptions: StateFlow<List<PendingTranscription>> = PhotoTranscriptionQueue.items
    val transcribingQueueActive: StateFlow<Boolean> = PhotoTranscriptionQueue.isProcessing

    private var appliedDefaultOledDark = false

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

    fun refresh() {
        viewModelScope.launch {
            _entries.value = repository.getAllEntries()
            _onThisDay.value = repository.getOnThisDayEntries()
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

            // Strictly non-scrolling Home matching E-Reader & Gospel Library
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg),
            ) {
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
                    modifier = Modifier.padding(bottom = 2.dp),
                )

                // 1. Matching dark-outlined Voice & Write buttons (zero glowing white fill)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = sidePad, vertical = 4.dp),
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

                Spacer(modifier = Modifier.height(6.dp))
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = dividerColor,
                    modifier = Modifier.padding(horizontal = sidePad),
                )

                // 2. Meditate row directly below Voice & Write
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = sidePad)
                        .lightClickable {
                            navigateTo(screenFactory = { act ->
                                WellnessScreen(act, initialTab = WellnessTab.MEDITATE)
                            })
                        }
                        .padding(vertical = 11.dp),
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
                    modifier = Modifier.padding(horizontal = sidePad),
                )

                // Compact single-line status row only if pending photo transcriptions exist
                if (pendingTranscriptions.isNotEmpty()) {
                    val totalPending = pendingTranscriptions.size
                    val readyCount = pendingTranscriptions.count { it.status == PendingTranscriptionStatus.READY }
                    val label = if (transcribingQueueActive) {
                        "Transcribing… $readyCount/$totalPending"
                    } else {
                        "$totalPending photo transcription${if (totalPending == 1) "" else "s"} to review"
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = sidePad)
                            .lightClickable {
                                navigateTo(screenFactory = { act -> TranscriptionReviewScreen(act) })
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        LightText(
                            text = label,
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
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = dividerColor,
                        modifier = Modifier.padding(horizontal = sidePad),
                    )
                } else if (settings.lastReminderBannerTitle.isNotBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = sidePad)
                            .lightClickable {
                                val isMeditation = settings.lastReminderBannerKind == "meditation"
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
                                            initialPrompt = null,
                                            startWithVoiceRecorder = true,
                                        )
                                    })
                                }
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        LightText(
                            text = settings.lastReminderBannerTitle,
                            variant = LightTextVariant.Detail,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        LightText(
                            text = "Dismiss",
                            variant = LightTextVariant.Superfine,
                            lighten = true,
                            modifier = Modifier
                                .lightClickable { viewModel.dismissReminderBanner() }
                                .padding(start = 8.dp),
                        )
                    }
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = dividerColor,
                        modifier = Modifier.padding(horizontal = sidePad),
                    )
                }

                // 3. Previous year same-day journal entry ("On This Day") right below Meditate
                val primaryOnThisDay = onThisDay.firstOrNull()
                if (primaryOnThisDay != null) {
                    val yearsAgo = (currentYear - primaryOnThisDay.year).coerceAtLeast(1)
                    val yrsLabel = if (yearsAgo == 1) "1 year ago" else "$yearsAgo years ago"
                    val extraCount = onThisDay.size - 1
                    val kicker = buildString {
                        append("ON THIS DAY · $yrsLabel")
                        if (extraCount > 0) append(" (+$extraCount)")
                    }
                    val headline = entryHeadline(primaryOnThisDay)

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = sidePad, vertical = 8.dp)
                            .border(
                                width = 1.dp,
                                color = content.copy(alpha = 0.28f),
                                shape = RoundedCornerShape(6.dp),
                            )
                            .lightClickable {
                                navigateTo(screenFactory = { act ->
                                    EntryDetailScreen(act, entryId = primaryOnThisDay.id)
                                })
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        LightText(
                            text = kicker,
                            variant = LightTextVariant.Superfine,
                            lighten = true,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        LightText(
                            text = headline,
                            variant = LightTextVariant.Subheading,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = dividerColor,
                        modifier = Modifier.padding(horizontal = sidePad),
                    )
                }

                // 4. Chronological entries budgeted cleanly to available height — zero scrolling, zero clipping
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = sidePad),
                ) {
                    if (entries.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            LightText(
                                text = "No entries yet. Tap Voice or Write above to begin.",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                            )
                        }
                    } else {
                        val availableDp = maxHeight.value
                        val rowSlotDp = 46f
                        val moreRowDp = 40f
                        val maxWithoutMore = (availableDp / rowSlotDp).toInt().coerceAtLeast(1)
                        val needsMoreRow = entries.size > maxWithoutMore
                        val visibleCount = if (needsMoreRow) {
                            ((availableDp - moreRowDp) / rowSlotDp).toInt().coerceIn(1, entries.size)
                        } else {
                            entries.size
                        }
                        val visibleEntries = entries.take(visibleCount)
                        val remainingCount = (entries.size - visibleEntries.size).coerceAtLeast(0)
                        val shortDateFmt = SimpleDateFormat("EEE, MMM d", Locale.US)

                        Column(modifier = Modifier.fillMaxSize()) {
                            visibleEntries.forEachIndexed { idx, entry ->
                                CompactHomeEntryRow(
                                    entry = entry,
                                    dateLabel = shortDateFmt.format(entry.createdAtEpochMs),
                                    onClick = {
                                        navigateTo(screenFactory = { act ->
                                            EntryDetailScreen(act, entryId = entry.id)
                                        })
                                    },
                                )
                                if (idx < visibleEntries.lastIndex || needsMoreRow) {
                                    HorizontalDivider(
                                        thickness = 0.5.dp,
                                        color = dividerColor,
                                    )
                                }
                            }

                            if (needsMoreRow) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .lightClickable {
                                            navigateTo(screenFactory = { act -> AllEntriesScreen(act) })
                                        }
                                        .padding(vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    LightText(
                                        text = "More Entries",
                                        variant = LightTextVariant.Subheading,
                                        maxLines = 1,
                                    )
                                    LightText(
                                        text = "$remainingCount more · ${entries.size} total",
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                        maxLines = 1,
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

internal fun entryHeadline(entry: JournalEntry): String =
    entry.title.ifBlank {
        entry.body.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
    }.ifBlank {
        when {
            entry.audioFiles.isNotEmpty() -> "Voice Memo"
            entry.photoFiles.isNotEmpty() -> "Photo Entry"
            else -> "Untitled"
        }
    }

@Composable
private fun CompactHomeEntryRow(
    entry: JournalEntry,
    dateLabel: String,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LightText(
                text = dateLabel,
                variant = LightTextVariant.Superfine,
                lighten = true,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            val rightMeta = buildList {
                if (entry.starred) add("★")
                if (entry.tags.isNotEmpty()) add("#${entry.tags.first()}")
                if (entry.audioFiles.isNotEmpty()) add("${entry.audioFiles.size} voice")
                if (entry.photoFiles.isNotEmpty()) add("${entry.photoFiles.size} photo")
            }.take(2).joinToString(" · ")
            if (rightMeta.isNotBlank()) {
                LightText(
                    text = rightMeta,
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
        LightText(
            text = entryHeadline(entry),
            variant = LightTextVariant.Subheading,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 1.dp),
        )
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
            .padding(horizontal = 8.dp, vertical = 9.dp),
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

        LightText(
            text = entryHeadline(entry),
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

        val tagLine = entry.tags.take(4).joinToString(" ") { "#$it" }
        val meta = listOfNotNull(
            tagLine.takeIf { it.isNotBlank() },
            entry.mood.takeIf { it != JournalMood.NONE }?.label,
            entry.locationName.takeIf { it.isNotBlank() },
            entry.weatherSummary.takeIf { it.isNotBlank() },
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
