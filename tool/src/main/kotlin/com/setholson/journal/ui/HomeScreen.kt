package com.setholson.journal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import com.setholson.journal.data.JournalEntryPoint
import com.setholson.journal.data.JournalGitHubSync
import com.setholson.journal.data.JournalReminderScheduler
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.JournalUsbSync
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

internal enum class HomeSlotSeeMoreKind {
    NONE,
    PREVIOUS_YEARS,
    ALL_ENTRIES,
}

internal data class HomeEntrySlot(
    val entry: JournalEntry?,
    val isPreviousYear: Boolean = false,
    val seeMoreKind: HomeSlotSeeMoreKind = HomeSlotSeeMoreKind.NONE,
    val totalCountForSeeMore: Int = 0,
)

/**
 * Builds the exact 4 Home journal entry slots (Rows 4–7 of the 7-row Home screen):
 * - 0 previous-year entries: Recent[0], Recent[1], Recent[2], Recent[3] + "See more" (All)
 * - 1 previous-year entry:   Prev[0], Recent[0], Recent[1], Recent[2] + "See more" (All)
 * - 2 previous-year entries: Prev[0], Prev[1], Recent[0], Recent[1] + "See more" (All)
 * - 3+ previous-year entries:
 *     Prev[0], Prev[1] + "See more" (Previous Years), Recent[0], Recent[1] + "See more" (All)
 *
 * The bottom slot (index 3) ALWAYS includes the "See more journal entries" action.
 */
internal fun buildHomeEntrySlots(
    allEntries: List<JournalEntry>,
    onThisDay: List<JournalEntry>,
): List<HomeEntrySlot> {
    val prevShown = onThisDay.take(2)
    val prevShownIds = prevShown.map { it.id }.toSet()
    val recentPool = allEntries.filterNot { it.id in prevShownIds }
    val hasMorePrevYears = onThisDay.size > 2

    val slots = ArrayList<HomeEntrySlot>(4)
    var recentCursor = 0

    // Slot 0 (Row 4)
    if (prevShown.isNotEmpty()) {
        slots.add(
            HomeEntrySlot(
                entry = prevShown[0],
                isPreviousYear = true,
            ),
        )
    } else {
        slots.add(
            HomeEntrySlot(
                entry = recentPool.getOrNull(recentCursor++),
                isPreviousYear = false,
            ),
        )
    }

    // Slot 1 (Row 5)
    if (prevShown.size >= 2) {
        slots.add(
            HomeEntrySlot(
                entry = prevShown[1],
                isPreviousYear = true,
                seeMoreKind = if (hasMorePrevYears) HomeSlotSeeMoreKind.PREVIOUS_YEARS else HomeSlotSeeMoreKind.NONE,
                totalCountForSeeMore = onThisDay.size,
            ),
        )
    } else {
        slots.add(
            HomeEntrySlot(
                entry = recentPool.getOrNull(recentCursor++),
                isPreviousYear = false,
            ),
        )
    }

    // Slot 2 (Row 6)
    slots.add(
        HomeEntrySlot(
            entry = recentPool.getOrNull(recentCursor++),
            isPreviousYear = false,
        ),
    )

    // Slot 3 (Row 7 — bottom row ALWAYS offers "See more journal entries" alongside the next recent entry)
    slots.add(
        HomeEntrySlot(
            entry = recentPool.getOrNull(recentCursor),
            isPreviousYear = false,
            seeMoreKind = HomeSlotSeeMoreKind.ALL_ENTRIES,
            totalCountForSeeMore = allEntries.size,
        ),
    )

    return slots
}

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

    private var usbListenerStarted = false

    private var autoSyncRunning = false

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        if (!appliedDefaultOledDark) {
            appliedDefaultOledDark = true
            LightThemeController.setDarkTheme()
        }
        ReminderAlarmController.stopAlarm(lightContext.notifications)
        PhotoTranscriptionQueue.ensureLoaded(repository)
        if (!usbListenerStarted) {
            usbListenerStarted = true
            viewModelScope.launch {
                JournalEntryPoint.usbUpdateCount.collect { tick ->
                    if (tick > 0L) {
                        refresh()
                    }
                }
            }
        }
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            JournalUsbSync.processUsbImportFolder(repository)
            JournalUsbSync.syncSharedBackupMirror(repository)
            _entries.value = repository.getAllEntries()
            _onThisDay.value = repository.getOnThisDayEntries()
            val s = repository.getSettings()
            _settings.value = s
            JournalReminderScheduler.sync(lightContext, s)
            val hasUnsyncedLegacyEntries = _entries.value.any { it.externalId.isBlank() }
            if (!autoSyncRunning &&
                s.githubAutoSync &&
                JournalGitHubSync.isConfigured(s) &&
                (JournalGitHubSync.shouldAutoSync(s) || hasUnsyncedLegacyEntries)
            ) {
                autoSyncRunning = true
                launch {
                    try {
                        val res = JournalGitHubSync.sync(repository, s)
                        val summary = res.getOrNull()
                        if (summary != null && (summary.pulled > 0 || summary.deletedLocal > 0 || summary.conflicts > 0)) {
                            _entries.value = repository.getAllEntries()
                            _onThisDay.value = repository.getOnThisDayEntries()
                        }
                        _settings.value = repository.getSettings()
                    } finally {
                        autoSyncRunning = false
                    }
                }
            }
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

    private val isForegroundFlow = MutableStateFlow(true)

    override val viewModelClass: Class<HomeViewModel>
        get() = HomeViewModel::class.java

    override fun willShow() {
        super.willShow()
        isForegroundFlow.value = true
    }

    override fun willHide() {
        isForegroundFlow.value = false
        super.willHide()
    }

    override fun onAppPause() {
        isForegroundFlow.value = false
        super.onAppPause()
    }

    override fun createViewModel(): HomeViewModel {
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        return HomeViewModel(repository, lightContext)
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val isForeground by isForegroundFlow.collectAsState()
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

        val homeSlots = buildHomeEntrySlots(allEntries = entries, onThisDay = onThisDay)

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val dividerColor = content.copy(alpha = 0.16f)
            val sidePad = 1.5f.gridUnitsAsDp()
            val shortDateFmt = SimpleDateFormat("EEE, MMM d", Locale.US)
            val prevYearDateFmt = SimpleDateFormat("MMM d, yyyy", Locale.US)

            // Strictly non-scrolling 7-row Home — header stays fixed height even when a reminder fires
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg),
            ) {
                // Header: shows active schedule notification in-place (exact same height as BatteryTopBar)
                if (settings.lastReminderBannerTitle.isNotBlank()) {
                    ReminderHeaderBar(
                        title = settings.lastReminderBannerTitle,
                        body = settings.lastReminderBannerBody,
                        onOpen = {
                            val kind = settings.lastReminderBannerKind
                            viewModel.dismissReminderBanner()
                            when (kind) {
                                "meditation" -> navigateTo(screenFactory = { act ->
                                    WellnessScreen(act, initialTab = WellnessTab.MEDITATE)
                                })
                                "meditation_done" -> Unit
                                else -> navigateTo(screenFactory = { act ->
                                    EntryEditorScreen(
                                        act,
                                        entryId = null,
                                        initialPrompt = null,
                                        startWithVoiceRecorder = false,
                                    )
                                })
                            }
                        },
                        onDismiss = { viewModel.dismissReminderBanner() },
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                } else {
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
                        isForeground = isForeground,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                }

                // ROW 1: Voice & Write equal dark-outlined buttons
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

                Spacer(modifier = Modifier.height(4.dp))
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = dividerColor,
                    modifier = Modifier.padding(horizontal = sidePad),
                )

                // ROW 2: Meditate
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = sidePad)
                        .lightClickable {
                            navigateTo(screenFactory = { act ->
                                WellnessScreen(act, initialTab = WellnessTab.MEDITATE)
                            })
                        }
                        .padding(vertical = 8.dp),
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

                // ROW 3: Import (also houses a right-side Review pill when photo transcriptions are pending)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = sidePad),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .lightClickable {
                                navigateTo(screenFactory = { act -> ImportExportScreen(act) })
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        LightText(
                            text = "Import",
                            variant = LightTextVariant.Subheading,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (pendingTranscriptions.isEmpty()) {
                            LightText(
                                text = "Photos · Backup",
                                variant = LightTextVariant.Superfine,
                                lighten = true,
                                maxLines = 1,
                                modifier = Modifier.padding(start = 10.dp),
                            )
                        }
                    }
                    if (pendingTranscriptions.isNotEmpty()) {
                        val totalPending = pendingTranscriptions.size
                        val readyCount = pendingTranscriptions.count {
                            it.status == PendingTranscriptionStatus.READY
                        }
                        val reviewText = if (transcribingQueueActive) {
                            "Transcribing $readyCount/$totalPending"
                        } else {
                            "Review ($totalPending)"
                        }
                        Box(
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .border(
                                    width = 1.dp,
                                    color = content.copy(alpha = 0.36f),
                                    shape = RoundedCornerShape(5.dp),
                                )
                                .lightClickable {
                                    navigateTo(screenFactory = { act -> TranscriptionReviewScreen(act) })
                                }
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            LightText(
                                text = reviewText,
                                variant = LightTextVariant.Superfine,
                                color = content,
                                maxLines = 1,
                            )
                        }
                    }
                }
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = dividerColor,
                    modifier = Modifier.padding(horizontal = sidePad),
                )

                // ROWS 4–7: Exact 4 equally weighted entry slots — mathematically guaranteed never to clip
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = sidePad),
                ) {
                    homeSlots.forEachIndexed { idx, slot ->
                        HomeJournalSlotRow(
                            slot = slot,
                            slotIndex = idx,
                            hasAnyEntries = entries.isNotEmpty(),
                            currentYear = currentYear,
                            shortDateFmt = shortDateFmt,
                            prevYearDateFmt = prevYearDateFmt,
                            onOpenEntry = { entryId ->
                                navigateTo(screenFactory = { act ->
                                    EntryDetailScreen(act, entryId = entryId)
                                })
                            },
                            onSeeMorePreviousYears = {
                                navigateTo(screenFactory = { act ->
                                    AllEntriesScreen(act, onlyOnThisDay = true)
                                })
                            },
                            onSeeMoreAllEntries = {
                                navigateTo(screenFactory = { act ->
                                    AllEntriesScreen(act, onlyOnThisDay = false)
                                })
                            },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        )
                        if (idx < homeSlots.lastIndex) {
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = dividerColor,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReminderHeaderBar(
    title: String,
    body: String,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val barHeight = 3f.gridUnitsAsDp()
    val sidePad = 1.5f.gridUnitsAsDp()

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(barHeight)
                .padding(horizontal = sidePad),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .lightClickable(onClick = onOpen)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                LightText(
                    text = "● $title",
                    variant = LightTextVariant.Detail,
                    lineHeight = 20f.designVerticalPxToSp(),
                    color = content,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (body.isNotBlank()) {
                    LightText(
                        text = body,
                        variant = LightTextVariant.Superfine,
                        lighten = true,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .border(
                        width = 1.dp,
                        color = content.copy(alpha = 0.34f),
                        shape = RoundedCornerShape(5.dp),
                    )
                    .lightClickable(onClick = onDismiss)
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                LightText(
                    text = "Dismiss",
                    variant = LightTextVariant.Superfine,
                    color = content,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun HomeJournalSlotRow(
    slot: HomeEntrySlot,
    slotIndex: Int,
    hasAnyEntries: Boolean,
    currentYear: Int,
    shortDateFmt: SimpleDateFormat,
    prevYearDateFmt: SimpleDateFormat,
    onOpenEntry: (Long) -> Unit,
    onSeeMorePreviousYears: () -> Unit,
    onSeeMoreAllEntries: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val entry = slot.entry

    if (entry == null) {
        Box(
            modifier = modifier,
            contentAlignment = Alignment.CenterStart,
        ) {
            when {
                slot.seeMoreKind == HomeSlotSeeMoreKind.ALL_ENTRIES -> {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .lightClickable(onClick = onSeeMoreAllEntries),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        LightText(
                            text = "See more journal entries",
                            variant = LightTextVariant.Detail,
                            color = content,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        LightText(
                            text = "${slot.totalCountForSeeMore} total",
                            variant = LightTextVariant.Superfine,
                            lighten = true,
                            maxLines = 1,
                            modifier = Modifier.padding(start = 10.dp),
                        )
                    }
                }
                !hasAnyEntries && slotIndex == 0 -> {
                    LightText(
                        text = "No entries yet. Tap Voice or Write above.",
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        return
    }

    val kicker = if (slot.isPreviousYear) {
        val yearsAgo = (currentYear - entry.year).coerceAtLeast(1)
        val yrsText = if (yearsAgo == 1) "1 YR AGO" else "$yearsAgo YRS AGO"
        "$yrsText · ${prevYearDateFmt.format(entry.createdAtEpochMs)}"
    } else {
        shortDateFmt.format(entry.createdAtEpochMs)
    }

    val rightMeta = if (slot.seeMoreKind == HomeSlotSeeMoreKind.NONE) {
        buildList {
            if (entry.starred) add("★")
            if (entry.tags.isNotEmpty()) add("#${entry.tags.first()}")
            if (entry.audioFiles.isNotEmpty()) add("${entry.audioFiles.size} voice")
            if (entry.photoFiles.isNotEmpty()) add("${entry.photoFiles.size} photo")
        }.take(2).joinToString(" · ")
    } else {
        ""
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left side: entry tap zone (with a subtle vertical bar when from a previous year)
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .lightClickable { onOpenEntry(entry.id) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (slot.isPreviousYear) {
                Box(
                    modifier = Modifier
                        .width(2.dp)
                        .height(32.dp)
                        .background(content.copy(alpha = 0.72f)),
                )
                Spacer(modifier = Modifier.width(8.dp))
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LightText(
                        text = kicker,
                        variant = LightTextVariant.Superfine,
                        lighten = !slot.isPreviousYear,
                        color = if (slot.isPreviousYear) content.copy(alpha = 0.85f) else null,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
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
                    lineHeight = 27f.designVerticalPxToSp(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }

        // Right side: dedicated "See more" action button on hybrid slots (Prev Years overflow OR bottom row)
        if (slot.seeMoreKind != HomeSlotSeeMoreKind.NONE) {
            val isPrev = slot.seeMoreKind == HomeSlotSeeMoreKind.PREVIOUS_YEARS
            val subLabel = if (isPrev) {
                "prev years"
            } else {
                "all (${slot.totalCountForSeeMore})"
            }
            val onAction = if (isPrev) onSeeMorePreviousYears else onSeeMoreAllEntries

            Spacer(modifier = Modifier.width(8.dp))
            Column(
                modifier = Modifier
                    .border(
                        width = 1.dp,
                        color = content.copy(alpha = 0.34f),
                        shape = RoundedCornerShape(5.dp),
                    )
                    .lightClickable(onClick = onAction)
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                LightText(
                    text = "See more",
                    variant = LightTextVariant.Detail,
                    lineHeight = 19f.designVerticalPxToSp(),
                    color = content,
                    maxLines = 1,
                )
                LightText(
                    text = subLabel,
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                    maxLines = 1,
                )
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
            .padding(horizontal = 8.dp, vertical = 8.dp),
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
