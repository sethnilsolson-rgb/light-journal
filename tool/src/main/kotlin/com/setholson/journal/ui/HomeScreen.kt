package com.setholson.journal.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.JournalEntryPoint
import com.setholson.journal.data.JournalGitHubSync
import com.setholson.journal.data.JournalPrompts
import com.setholson.journal.data.JournalReminderScheduler
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.JournalUsbSync
import com.setholson.journal.data.MeditationTimerController
import com.setholson.journal.data.PhotoTranscriptionQueue
import com.setholson.journal.data.ReminderAlarmController
import com.setholson.journal.data.WeeklySummaryEngine
import com.setholson.journal.model.BreathingPattern
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.setholson.journal.model.JournalSettings
import com.setholson.journal.model.JournalStats
import com.setholson.journal.model.PendingTranscription
import com.setholson.journal.model.PendingTranscriptionStatus
import com.setholson.journal.model.WeeklySummaryReport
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
import com.thelightphone.sdk.ui.designVerticalPxToDp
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

/**
 * Computes how many uncompressed, full-height pinned entry rows fit cleanly
 * above the fold without slicing any row across the bottom viewport edge.
 *
 * Returns 0 when even a single uncompressed entry row would clip at the fold
 * (in which case all entries start cleanly right below the fold divider).
 */
internal fun computePinnedHomeSlotCount(
    availableEntriesHeightDp: Float,
    minSlotHeightDp: Float = 62f,
    maxSlots: Int = 3,
): Int {
    if (availableEntriesHeightDp < minSlotHeightDp || maxSlots <= 0) return 0
    var count = 0
    for (candidate in 1..maxSlots) {
        val needed = candidate * minSlotHeightDp + (candidate - 1) * 0.5f
        if (needed <= availableEntriesHeightDp) {
            count = candidate
        } else {
            break
        }
    }
    return count
}

/**
 * Selects up to [maxSlots] above-the-fold Home slots, prioritizing On This Day
 * memories (and attaching the "See more / prev years" action on the last shown
 * previous-year row when additional On This Day memories exist).
 */
internal fun selectAboveFoldHomeSlots(
    allEntries: List<JournalEntry>,
    onThisDay: List<JournalEntry>,
    maxSlots: Int,
): List<HomeEntrySlot> {
    if (maxSlots <= 0) return emptyList()
    if (allEntries.isEmpty()) {
        return listOf(HomeEntrySlot(entry = null))
    }
    val prevLimit = minOf(2, maxSlots)
    val prevShown = onThisDay.take(prevLimit)
    val prevShownIds = prevShown.map { it.id }.toSet()
    val recentPool = allEntries.filterNot { it.id in prevShownIds }
    val hasMorePrevYears = onThisDay.size > prevShown.size

    val slots = ArrayList<HomeEntrySlot>(maxSlots)
    prevShown.forEachIndexed { idx, prevEntry ->
        val showPrevMore = hasMorePrevYears && idx == prevShown.lastIndex
        slots.add(
            HomeEntrySlot(
                entry = prevEntry,
                isPreviousYear = true,
                seeMoreKind = if (showPrevMore) HomeSlotSeeMoreKind.PREVIOUS_YEARS else HomeSlotSeeMoreKind.NONE,
                totalCountForSeeMore = if (showPrevMore) onThisDay.size else 0,
            ),
        )
    }
    var recentCursor = 0
    while (slots.size < maxSlots) {
        val next = recentPool.getOrNull(recentCursor++) ?: break
        slots.add(
            HomeEntrySlot(
                entry = next,
                isPreviousYear = false,
            ),
        )
    }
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

    private val _stats = MutableStateFlow(JournalStats())
    val stats: StateFlow<JournalStats> = _stats.asStateFlow()

    private val _weeklySummary = MutableStateFlow<WeeklySummaryReport?>(null)
    val weeklySummary: StateFlow<WeeklySummaryReport?> = _weeklySummary.asStateFlow()

    val meditationRunning: StateFlow<Boolean> = MeditationTimerController.isRunning
    val meditationRemainingSec: StateFlow<Int> = MeditationTimerController.remainingSeconds
    val meditationPhaseLabel: StateFlow<String> = MeditationTimerController.activePhaseLabel
    val meditationCompleted: StateFlow<Boolean> = MeditationTimerController.isCompleted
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
            JournalUsbSync.syncWithDashboard(repository)
            val loadedEntries = repository.getAllEntries()
            _entries.value = loadedEntries
            _onThisDay.value = repository.getOnThisDayEntries()
            val s = repository.getSettings()
            _settings.value = s
            _stats.value = repository.getStats()
            _weeklySummary.value = if (s.weeklySummaryEnabled && loadedEntries.isNotEmpty()) {
                val wellnessByDate = repository.getWellnessSecondsByDateIso()
                WeeklySummaryEngine.buildRecommendedHomeSummary(loadedEntries, wellnessByDate)
            } else {
                null
            }
            JournalReminderScheduler.sync(lightContext, s)
            val hasUnsyncedLegacyEntries = loadedEntries.any { it.externalId.isBlank() }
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
                            val updatedEntries = repository.getAllEntries()
                            _entries.value = updatedEntries
                            _onThisDay.value = repository.getOnThisDayEntries()
                            _stats.value = repository.getStats()
                            val latestS = repository.getSettings()
                            _settings.value = latestS
                            _weeklySummary.value = if (latestS.weeklySummaryEnabled && updatedEntries.isNotEmpty()) {
                                val wellnessByDate = repository.getWellnessSecondsByDateIso()
                                WeeklySummaryEngine.buildRecommendedHomeSummary(updatedEntries, wellnessByDate)
                            } else {
                                null
                            }
                        } else {
                            _settings.value = repository.getSettings()
                        }
                    } finally {
                        autoSyncRunning = false
                    }
                }
            }
        }
    }

    fun dismissReminderBanner() {
        ReminderAlarmController.stopAlarm(lightContext.notifications)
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

    fun startWheelMeditationSession(
        sealedActivity: SealedLightActivity,
        pattern: BreathingPattern?,
        cycles: Int,
        minutes: Int,
    ) {
        val nextSettings = _settings.value.copy(
            customBreathPattern = pattern?.name ?: "NONE",
            customBreathCycles = if (pattern != null) cycles.coerceIn(1, 30) else _settings.value.customBreathCycles,
            customMeditationMinutes = minutes.coerceIn(0, 180),
        )
        _settings.value = nextSettings
        MeditationTimerController.attachContext(sealedActivity, lightContext, repository)
        MeditationTimerController.updateSettings(nextSettings)
        viewModelScope.launch { repository.saveSettings(nextSettings) }
        MeditationTimerController.startCustomSession(
            sealedActivity = sealedActivity,
            lightContext = lightContext,
            repository = repository,
            settings = nextSettings,
            breathPattern = pattern,
            breathCycles = if (pattern != null) cycles.coerceIn(1, 30) else 0,
            meditationMinutes = minutes.coerceIn(0, 180),
        )
    }

    fun toggleWheelMeditationPause(sealedActivity: SealedLightActivity) {
        MeditationTimerController.startOrPause(
            sealedActivity = sealedActivity,
            lightContext = lightContext,
            repository = repository,
            settings = _settings.value,
        )
    }

    fun stopWheelMeditation() {
        MeditationTimerController.reset()
    }
}

@InitialScreen
class HomeScreen(
    private val sealedActivity: SealedLightActivity,
) : LightScreen<Unit, HomeViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)

    private val isForegroundFlow = MutableStateFlow(true)
    private val wheelBridge = WheelHardwareBridge()

    override val viewModelClass: Class<HomeViewModel>
        get() = HomeViewModel::class.java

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
        isForegroundFlow.value = true
        MeditationTimerController.setAppForeground(true)
    }

    override fun willHide() {
        isForegroundFlow.value = false
        super.willHide()
    }

    override fun onAppPause() {
        isForegroundFlow.value = false
        MeditationTimerController.setAppForeground(false)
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
        val stats by viewModel.stats.collectAsState()
        val weeklySummary by viewModel.weeklySummary.collectAsState()
        val medRunning by viewModel.meditationRunning.collectAsState()
        val medRemainingSec by viewModel.meditationRemainingSec.collectAsState()
        val medPhaseLabel by viewModel.meditationPhaseLabel.collectAsState()
        val medCompleted by viewModel.meditationCompleted.collectAsState()
        val pendingTranscriptions by viewModel.pendingTranscriptions.collectAsState()
        val transcribingQueueActive by viewModel.transcribingQueueActive.collectAsState()

        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        val routinePattern = BreathingPattern.fromIdOrNull(settings.customBreathPattern)
        val routineSummary = MeditationTimerController.customSummaryLabel(
            breathPattern = routinePattern,
            breathCycles = if (routinePattern != null) settings.customBreathCycles else 0,
            meditationMinutes = settings.customMeditationMinutes,
        )

        // Triple-click Wheel Mode with stepped Meditation Wizard (Pattern -> Cycles -> Minutes -> Active Session)
        val wheelModeActive by WheelModeSession.active.collectAsState()
        var wheelStep by remember { mutableStateOf("HOME") } // HOME, MED_PATTERN, MED_CYCLES, MED_MINUTES, MED_ACTIVE, ENTRIES, STARRED, PROMPTS
        var wheelSelectedIdx by remember { mutableIntStateOf(0) }
        var wheelMedPattern by remember { mutableStateOf<BreathingPattern?>(BreathingPattern.BOX) }
        var wheelMedCycles by remember { mutableIntStateOf(settings.customBreathCycles.coerceIn(1, 30)) }
        var wheelMedMinutes by remember { mutableIntStateOf(settings.customMeditationMinutes.coerceIn(0, 60)) }

        LaunchedEffect(wheelModeActive) {
            wheelBridge.captureTurns = wheelModeActive
        }

        val starredEntries = remember(entries) { entries.filter { it.starred } }
        val shortDateFmtWheel = remember { SimpleDateFormat("MMM d, yyyy", Locale.US) }

        val wheelItems: List<WheelDialItem> = when (wheelStep) {
            "MED_PATTERN" -> buildList {
                if (medRunning) {
                    val m = medRemainingSec / 60
                    val s = medRemainingSec % 60
                    add(
                        WheelDialItem(
                            id = "med_resume",
                            title = "Active Session",
                            subtitle = medPhaseLabel.ifBlank { "In progress" },
                            trailing = String.format(Locale.US, "%d:%02d", m, s),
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
                add(
                    WheelDialItem(
                        id = "pat_NONE",
                        title = "Stillness Only",
                        subtitle = "Quiet timer without guided breath",
                        trailing = "›",
                    )
                )
            }
            "ENTRIES" -> entries.take(60).map { e ->
                WheelDialItem(
                    id = "entry_${e.id}",
                    title = e.title.ifBlank { e.body.lineSequence().firstOrNull()?.take(36) ?: "Journal Entry" },
                    subtitle = shortDateFmtWheel.format(e.createdAtEpochMs),
                    trailing = if (e.starred) "★" else null,
                )
            }
            "STARRED" -> starredEntries.map { e ->
                WheelDialItem(
                    id = "entry_${e.id}",
                    title = e.title.ifBlank { e.body.lineSequence().firstOrNull()?.take(36) ?: "Journal Entry" },
                    subtitle = shortDateFmtWheel.format(e.createdAtEpochMs),
                    trailing = "★",
                )
            }
            "PROMPTS" -> JournalPrompts.ALL.mapIndexed { idx, p ->
                WheelDialItem(
                    id = "prompt_$idx",
                    title = p.category,
                    subtitle = p.text,
                    trailing = "›",
                )
            }
            else -> buildList {
                add(
                    WheelDialItem(
                        id = "meditate",
                        title = if (medRunning) "Meditation (Active)" else "Meditation",
                        subtitle = if (medRunning) {
                            String.format(Locale.US, "%d:%02d left · %s", medRemainingSec / 60, medRemainingSec % 60, medPhaseLabel)
                        } else {
                            "Pick breathing, cycles & timer"
                        },
                        trailing = "›",
                    )
                )
                add(WheelDialItem("voice", "Voice Entry", subtitle = "Start recording immediately", trailing = "●"))
                add(WheelDialItem("write", "Write Entry", subtitle = "Open blank journal entry", trailing = "›"))
                if (settings.weeklySummaryEnabled && weeklySummary != null) {
                    val ws = weeklySummary!!
                    add(
                        WheelDialItem(
                            id = "weekly_recap",
                            title = "Weekly Recap",
                            subtitle = "${ws.rangeLabel} · ${ws.entryCount} ${if (ws.entryCount == 1) "entry" else "entries"}",
                            trailing = "›",
                        ),
                    )
                }
                add(WheelDialItem("prompts", "Daily Prompts", subtitle = "${JournalPrompts.ALL.size} reflection prompts", trailing = "›"))
                add(WheelDialItem("entries", "Browse Entries", subtitle = "${entries.size} total entries", trailing = "›"))
                if (starredEntries.isNotEmpty()) {
                    add(WheelDialItem("starred", "Starred Entries", subtitle = "${starredEntries.size} favorites", trailing = "★"))
                }
                add(WheelDialItem("import", "Import & Backup", subtitle = "Photos, Wi-Fi & GitHub sync", trailing = "›"))
                add(WheelDialItem("settings", "Settings", subtitle = "Reminders, weather & sync", trailing = "›"))
            }
        }

        fun activateWheelItem(item: WheelDialItem) {
            when (wheelStep) {
                "HOME" -> when (item.id) {
                    "meditate" -> {
                        wheelStep = if (medRunning) "MED_ACTIVE" else "MED_PATTERN"
                        wheelSelectedIdx = 0
                    }
                    "voice" -> {
                        navigateTo(screenFactory = { act ->
                            EntryEditorScreen(act, entryId = null, initialPrompt = null, startWithVoiceRecorder = true)
                        })
                    }
                    "write" -> {
                        navigateTo(screenFactory = { act ->
                            EntryEditorScreen(act, entryId = null, initialPrompt = null)
                        })
                    }
                    "weekly_recap" -> {
                        val wk = weeklySummary?.weekKey
                        navigateTo(screenFactory = { act ->
                            WeeklySummaryScreen(act, initialWeekKey = wk)
                        })
                    }
                    "prompts" -> {
                        wheelStep = "PROMPTS"
                        wheelSelectedIdx = 0
                    }
                    "entries" -> {
                        wheelStep = "ENTRIES"
                        wheelSelectedIdx = 0
                    }
                    "starred" -> {
                        wheelStep = "STARRED"
                        wheelSelectedIdx = 0
                    }
                    "import" -> {
                        navigateTo(screenFactory = { act -> ImportExportScreen(act) })
                    }
                    "settings" -> {
                        navigateTo(screenFactory = { act -> SettingsScreen(act) })
                    }
                }
                "MED_PATTERN" -> {
                    if (item.id == "med_resume") {
                        wheelStep = "MED_ACTIVE"
                    } else if (item.id == "pat_NONE") {
                        wheelMedPattern = null
                        wheelMedMinutes = wheelMedMinutes.coerceAtLeast(1)
                        wheelStep = "MED_MINUTES"
                    } else {
                        val pat = BreathingPattern.fromIdOrNull(item.id.removePrefix("pat_")) ?: BreathingPattern.BOX
                        wheelMedPattern = pat
                        wheelMedCycles = settings.customBreathCycles.coerceIn(1, 30)
                        wheelStep = "MED_CYCLES"
                    }
                }
                "ENTRIES", "STARRED" -> {
                    val id = item.id.removePrefix("entry_").toLongOrNull() ?: return
                    // Stay in Wheel Mode so EntryDetailScreen opens straight in Wheel Reader!
                    navigateTo(screenFactory = { act -> EntryDetailScreen(act, entryId = id) })
                }
                "PROMPTS" -> {
                    val idx = item.id.removePrefix("prompt_").toIntOrNull() ?: return
                    val prompt = JournalPrompts.ALL.getOrNull(idx) ?: return
                    navigateTo(screenFactory = { act ->
                        EntryEditorScreen(act, entryId = null, initialPrompt = prompt.text)
                    })
                }
            }
        }

        fun wheelGoBack() {
            when (wheelStep) {
                "MED_ACTIVE" -> {
                    viewModel.stopWheelMeditation()
                    wheelStep = "MED_PATTERN"
                    wheelSelectedIdx = 0
                }
                "MED_MINUTES" -> {
                    wheelStep = if (wheelMedPattern != null) "MED_CYCLES" else "MED_PATTERN"
                }
                "MED_CYCLES" -> {
                    wheelStep = "MED_PATTERN"
                    wheelSelectedIdx = 0
                }
                "MED_PATTERN", "ENTRIES", "STARRED", "PROMPTS" -> {
                    wheelStep = "HOME"
                    wheelSelectedIdx = 0
                }
                else -> WheelModeSession.set(false)
            }
        }

        WheelGestureEffect(
            bridge = wheelBridge,
            onTurnUp = {
                if (!wheelModeActive) return@WheelGestureEffect
                when (wheelStep) {
                    "MED_CYCLES" -> wheelMedCycles = (wheelMedCycles - 1).coerceAtLeast(1)
                    "MED_MINUTES" -> {
                        val minMins = if (wheelMedPattern == null) 1 else 0
                        wheelMedMinutes = (wheelMedMinutes - 1).coerceAtLeast(minMins)
                    }
                    "MED_ACTIVE" -> Unit
                    else -> if (wheelItems.isNotEmpty()) {
                        wheelSelectedIdx = (wheelSelectedIdx - 1).coerceAtLeast(0)
                    }
                }
            },
            onTurnDown = {
                if (!wheelModeActive) return@WheelGestureEffect
                when (wheelStep) {
                    "MED_CYCLES" -> wheelMedCycles = (wheelMedCycles + 1).coerceAtMost(30)
                    "MED_MINUTES" -> wheelMedMinutes = (wheelMedMinutes + 1).coerceAtMost(60)
                    "MED_ACTIVE" -> Unit
                    else -> if (wheelItems.isNotEmpty()) {
                        wheelSelectedIdx = (wheelSelectedIdx + 1).coerceAtMost(wheelItems.lastIndex)
                    }
                }
            },
            onSingleClick = {
                if (!wheelModeActive) return@WheelGestureEffect
                when (wheelStep) {
                    "MED_CYCLES" -> {
                        wheelMedMinutes = settings.customMeditationMinutes.coerceIn(0, 60)
                        wheelStep = "MED_MINUTES"
                    }
                    "MED_MINUTES" -> {
                        viewModel.startWheelMeditationSession(
                            sealedActivity = sealedActivity,
                            pattern = wheelMedPattern,
                            cycles = wheelMedCycles,
                            minutes = wheelMedMinutes,
                        )
                        wheelStep = "MED_ACTIVE"
                    }
                    "MED_ACTIVE" -> {
                        if (medCompleted) {
                            wheelStep = "MED_PATTERN"
                            wheelSelectedIdx = 0
                        } else {
                            viewModel.toggleWheelMeditationPause(sealedActivity)
                        }
                    }
                    else -> {
                        wheelItems.getOrNull(wheelSelectedIdx.coerceIn(0, (wheelItems.size - 1).coerceAtLeast(0)))
                            ?.let { activateWheelItem(it) }
                    }
                }
            },
            onDoubleClick = {
                if (WheelModeSession.toggle()) {
                    wheelStep = "HOME"
                    wheelSelectedIdx = 0
                }
            },
        )

        val homeScrollState = rememberScrollState()
        val coroutineScope = rememberCoroutineScope()
        var allEntriesAnchorY by remember { mutableIntStateOf(0) }
        var selectedHomeTag by remember { mutableStateOf<String?>(null) }
        var filterOnThisDay by remember { mutableStateOf(false) }

        val usedTags = remember(entries) {
            entries
                .flatMap { it.tags }
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .groupingBy { it }
                .eachCount()
                .entries
                .sortedByDescending { it.value }
                .map { it.key }
        }
        val density = LocalDensity.current
        var measuredTopControlsPx by remember { mutableIntStateOf(0) }

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val dividerColor = content.copy(alpha = 0.16f)
            val sidePad = 1.5f.gridUnitsAsDp()
            val shortDateFmt = SimpleDateFormat("EEE, MMM d", Locale.US)
            val prevYearDateFmt = SimpleDateFormat("MMM d, yyyy", Locale.US)
            val monthFmt = SimpleDateFormat("MMMM yyyy", Locale.US)
            val detailDateFmt = SimpleDateFormat("EEE, MMM d, yyyy · h:mm a", Locale.US)

            // Hybrid Home: pinned top screen above the fold + subtle peek divider +
            // direct smooth scroll into all journal entries (wrapped in Box for Wheel Mode overlay).
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg),
            ) {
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

                val hasEntriesBelow = entries.isNotEmpty()
                val showScrollCue by remember {
                    derivedStateOf {
                        allEntriesAnchorY <= 0 || homeScrollState.value < allEntriesAnchorY / 2
                    }
                }
                val showWeeklyRow = settings.weeklySummaryEnabled && weeklySummary != null
                val rowVertPad = 12.dp
                val peekBarHeight = 39.dp
                val minSlotHeightDp = maxOf(62f, (57f.designVerticalPxToDp() + 22.dp).value)
                val recentHeaderReserveDp = (19.2f.designVerticalPxToDp() + 18.dp).value

                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    val aboveFoldMinHeight = if (hasEntriesBelow) {
                        (maxHeight - peekBarHeight).coerceAtLeast(0.dp)
                    } else {
                        0.dp
                    }
                    val estimatedTopControlsDp = 159f +
                        (if (settings.showStatsOnHome) 22f else 0f) +
                        (if (showWeeklyRow) 50f else 0f)
                    val topControlsHeightDp = if (measuredTopControlsPx > 0) {
                        with(density) { measuredTopControlsPx.toDp().value }
                    } else {
                        estimatedTopControlsDp
                    }
                    val availableEntriesHeightDp = (
                        aboveFoldMinHeight.value - topControlsHeightDp - recentHeaderReserveDp
                        ).coerceAtLeast(0f)
                    val pinnedSlotCount = if (entries.isEmpty()) {
                        1
                    } else {
                        computePinnedHomeSlotCount(
                            availableEntriesHeightDp = availableEntriesHeightDp,
                            minSlotHeightDp = minSlotHeightDp,
                            maxSlots = 3,
                        )
                    }
                    val visibleTopSlots = remember(entries, onThisDay, pinnedSlotCount) {
                        selectAboveFoldHomeSlots(
                            allEntries = entries,
                            onThisDay = onThisDay,
                            maxSlots = pinnedSlotCount,
                        )
                    }
                    val pinnedEntryIds = remember(visibleTopSlots) {
                        visibleTopSlots.mapNotNull { it.entry?.id }.toSet()
                    }
                    val belowFoldEntries = remember(
                        entries,
                        onThisDay,
                        pinnedEntryIds,
                        selectedHomeTag,
                        filterOnThisDay,
                    ) {
                        when {
                            filterOnThisDay -> onThisDay
                            selectedHomeTag != null -> entries.filter { e ->
                                e.tags.any { it.equals(selectedHomeTag, ignoreCase = true) }
                            }
                            else -> entries.filterNot { it.id in pinnedEntryIds }
                        }
                    }
                    val hasPinnedPreviousYear = visibleTopSlots.any { it.isPreviousYear }
                    val slotMinHeight = if (
                        entries.isNotEmpty() &&
                        visibleTopSlots.isNotEmpty() &&
                        visibleTopSlots.size == pinnedSlotCount
                    ) {
                        ((availableEntriesHeightDp - (pinnedSlotCount - 1) * 0.5f) / pinnedSlotCount)
                            .coerceIn(minSlotHeightDp, 76f)
                            .dp
                    } else {
                        minSlotHeightDp.dp
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(homeScrollState),
                    ) {
                        // Above-the-fold framing: spacious controls + only as many full,
                        // uncompressed entry rows as fit cleanly without bottom clipping.
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = aboveFoldMinHeight),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onSizeChanged { size ->
                                        if (size.height > 0 && size.height != measuredTopControlsPx) {
                                            measuredTopControlsPx = size.height
                                        }
                                    },
                            ) {
                    // ROW 1: Voice & Write equal dark-outlined buttons
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = sidePad, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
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

                    // Optional calm 1-line Home Stats strip (when toggled ON in Settings)
                    if (settings.showStatsOnHome) {
                        val statLine = buildList {
                            add("${stats.totalEntries} ${if (stats.totalEntries == 1) "entry" else "entries"}")
                            if (stats.currentStreakDays > 0) {
                                add("${stats.currentStreakDays}d streak")
                            } else if (stats.longestStreakDays > 0) {
                                add("best ${stats.longestStreakDays}d")
                            }
                            if (stats.totalMeditationMinutes > 0) {
                                add("${stats.totalMeditationMinutes}m calm")
                            }
                        }.joinToString(" · ")
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = sidePad)
                                .lightClickable {
                                    navigateTo(screenFactory = { act -> SettingsScreen(act) })
                                }
                                .padding(top = 2.dp, bottom = 10.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            LightText(
                                text = statLine,
                                variant = LightTextVariant.Superfine,
                                lighten = true,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.height(4.dp))
                    }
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
                            .padding(vertical = rowVertPad),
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
                                .padding(vertical = rowVertPad),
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

                            // Optional ROW: Weekly Recap (opt-in via Settings, same generous rhythm)
                            if (showWeeklyRow) {
                                val ws = weeklySummary!!
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = sidePad)
                                        .lightClickable {
                                            navigateTo(screenFactory = { act ->
                                                WeeklySummaryScreen(act, initialWeekKey = ws.weekKey)
                                            })
                                        }
                                        .padding(vertical = rowVertPad),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    LightText(
                                        text = "Weekly Recap",
                                        variant = LightTextVariant.Subheading,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    LightText(
                                        text = "${ws.rangeLabel} · ${ws.entryCount} ${if (ws.entryCount == 1) "entry" else "entries"}",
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
                            }
                            }

                            // Pinned Recent & On This Day section (only full, uncompressed rows that fit above the fold)
                            if (entries.isNotEmpty() && visibleTopSlots.isNotEmpty()) {
                                val sectionTitle = when {
                                    !hasPinnedPreviousYear -> "RECENT"
                                    visibleTopSlots.all { it.isPreviousYear } -> "ON THIS DAY"
                                    else -> "ON THIS DAY & RECENT"
                                }
                                LightText(
                                    text = sectionTitle,
                                    variant = LightTextVariant.Superfine,
                                    lighten = true,
                                    modifier = Modifier.padding(
                                        start = sidePad,
                                        end = sidePad,
                                        top = 12.dp,
                                        bottom = 2.dp,
                                    ),
                                )
                            }

                            if (visibleTopSlots.isNotEmpty()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = sidePad),
                                ) {
                                    visibleTopSlots.forEachIndexed { idx, slot ->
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
                                                coroutineScope.launch {
                                                    homeScrollState.animateScrollTo(allEntriesAnchorY)
                                                }
                                            },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = slotMinHeight)
                                                .padding(vertical = 8.dp),
                                        )
                                        if (idx < visibleTopSlots.lastIndex) {
                                            HorizontalDivider(
                                                thickness = 0.5.dp,
                                                color = dividerColor,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Subtle Divider & Direct Scrollable Entries Archive
                        if (hasEntriesBelow) {
                            HorizontalDivider(
                                thickness = 1.dp,
                                color = content.copy(alpha = 0.32f),
                                modifier = Modifier
                                    .padding(horizontal = sidePad)
                                    .onGloballyPositioned { coords ->
                                        allEntriesAnchorY = coords.positionInParent().y.toInt().coerceAtLeast(0)
                                    },
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(38.dp)
                                    .padding(horizontal = sidePad),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .lightClickable {
                                        coroutineScope.launch {
                                            homeScrollState.animateScrollTo(allEntriesAnchorY)
                                        }
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                LightText(
                                    text = "ALL ENTRIES (${entries.size})",
                                    variant = LightTextVariant.Superfine,
                                    lighten = true,
                                )
                                if (showScrollCue) {
                                    LightText(
                                        text = " ↓",
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                    )
                                }
                            }
                            LightText(
                                text = "By Month ›",
                                variant = LightTextVariant.Superfine,
                                color = content.copy(alpha = 0.85f),
                                modifier = Modifier
                                    .lightClickable {
                                        navigateTo(screenFactory = { act ->
                                            AllEntriesScreen(
                                                act,
                                                onlyOnThisDay = false,
                                                initialMode = ArchiveBrowseMode.BY_MONTH,
                                            )
                                        })
                                    }
                                    .padding(vertical = 4.dp, horizontal = 4.dp),
                            )
                        }

                            // Optional compact filter chips when tags or On This Day memories exist
                            if (usedTags.isNotEmpty() || onThisDay.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(horizontal = sidePad, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SelectableChip(
                                        label = "All",
                                        selected = selectedHomeTag == null && !filterOnThisDay,
                                        onClick = {
                                            selectedHomeTag = null
                                            filterOnThisDay = false
                                        },
                                    )
                                    if (onThisDay.isNotEmpty()) {
                                        SelectableChip(
                                            label = "On This Day (${onThisDay.size})",
                                            selected = filterOnThisDay,
                                            onClick = {
                                                filterOnThisDay = !filterOnThisDay
                                                if (filterOnThisDay) selectedHomeTag = null
                                            },
                                        )
                                    }
                                    usedTags.forEach { tag ->
                                        SelectableChip(
                                            label = "#$tag",
                                            selected = !filterOnThisDay && selectedHomeTag.equals(tag, ignoreCase = true),
                                            onClick = {
                                                filterOnThisDay = false
                                                selectedHomeTag = if (selectedHomeTag.equals(tag, ignoreCase = true)) null else tag
                                            },
                                        )
                                    }
                                }
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = dividerColor,
                                    modifier = Modifier.padding(horizontal = sidePad),
                                )
                            }

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = sidePad),
                            ) {
                                if (belowFoldEntries.isEmpty()) {
                                    LightText(
                                        text = if (selectedHomeTag != null || filterOnThisDay) {
                                            "No matching entries."
                                        } else {
                                            "All ${entries.size} ${if (entries.size == 1) "entry is" else "entries are"} shown above."
                                        },
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                                    )
                                } else {
                                    val inlineLimit = 50
                                    val renderedEntries = belowFoldEntries.take(inlineLimit)
                                    var lastSectionHeader = ""

                                    renderedEntries.forEachIndexed { idx, entry ->
                                        val sectionHeader = if (filterOnThisDay) {
                                            val yrsAgo = (currentYear - entry.year).coerceAtLeast(1)
                                            val yrsText = if (yrsAgo == 1) "1 YEAR AGO" else "$yrsAgo YEARS AGO"
                                            "${entry.year} · $yrsText"
                                        } else {
                                            monthFmt.format(entry.createdAtEpochMs).uppercase(Locale.US)
                                        }
                                        if (sectionHeader != lastSectionHeader) {
                                            lastSectionHeader = sectionHeader
                                            LightText(
                                                text = sectionHeader,
                                                variant = LightTextVariant.Superfine,
                                                lighten = true,
                                                modifier = Modifier.padding(top = 12.dp, bottom = 2.dp),
                                            )
                                        }

                                        JournalEntryRow(
                                            entry = entry,
                                            dateLabel = detailDateFmt.format(entry.createdAtEpochMs),
                                            onClick = {
                                                navigateTo(screenFactory = { act ->
                                                    EntryDetailScreen(act, entryId = entry.id)
                                                })
                                            },
                                        )
                                        if (idx < renderedEntries.lastIndex) {
                                            HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                                        }
                                    }

                                    HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .lightClickable {
                                                navigateTo(screenFactory = { act ->
                                                    AllEntriesScreen(
                                                        act,
                                                        onlyOnThisDay = filterOnThisDay,
                                                        initialMode = if (filterOnThisDay) {
                                                            ArchiveBrowseMode.RECENT
                                                        } else {
                                                            ArchiveBrowseMode.BY_MONTH
                                                        },
                                                    )
                                                })
                                            }
                                            .padding(vertical = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        LightText(
                                            text = if (belowFoldEntries.size > inlineLimit) {
                                                "Open Full Archive"
                                            } else {
                                                "Browse by Month & Day"
                                            },
                                            variant = LightTextVariant.Paragraph,
                                        )
                                        LightText(
                                            text = "All ${entries.size} entries ›",
                                            variant = LightTextVariant.Superfine,
                                            lighten = true,
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(28.dp))
                            }
                        }
                    }
                }
            }

            if (wheelModeActive) {
                when (wheelStep) {
                    "MED_CYCLES" -> {
                        val pat = wheelMedPattern ?: BreathingPattern.BOX
                        val totalSec = pat.cycleDurationSec() * wheelMedCycles
                        val m = totalSec / 60
                        val s = totalSec % 60
                        val durStr = if (m > 0) "${m}m ${s}s total" else "${s}s total"
                        WheelValueDial(
                            title = pat.label,
                            stepHint = "MEDITATION · STEP 2 OF 3 · CYCLES",
                            valueText = "$wheelMedCycles ${if (wheelMedCycles == 1) "Cycle" else "Cycles"}",
                            subtitle = durStr,
                            prevLabel = if (wheelMedCycles > 1) "${wheelMedCycles - 1} cycles" else null,
                            nextLabel = if (wheelMedCycles < 30) "${wheelMedCycles + 1} cycles" else null,
                            onConfirm = {
                                wheelMedMinutes = settings.customMeditationMinutes.coerceIn(0, 60)
                                wheelStep = "MED_MINUTES"
                            },
                            onBack = { wheelGoBack() },
                            onExit = { WheelModeSession.set(false) },
                        )
                    }
                    "MED_MINUTES" -> {
                        val minMins = if (wheelMedPattern == null) 1 else 0
                        val label = if (wheelMedMinutes == 0) "Breath Only" else "$wheelMedMinutes min"
                        val sub = if (wheelMedPattern != null && wheelMedMinutes > 0) {
                            "After $wheelMedCycles cycles of ${wheelMedPattern!!.shortLabel}"
                        } else if (wheelMedPattern != null) {
                            "$wheelMedCycles cycles of ${wheelMedPattern!!.shortLabel} · Click to begin"
                        } else {
                            "Quiet stillness · Click to begin"
                        }
                        WheelValueDial(
                            title = "Stillness Timer",
                            stepHint = if (wheelMedPattern != null) "MEDITATION · STEP 3 OF 3 · STILLNESS" else "MEDITATION · DURATION",
                            valueText = label,
                            subtitle = sub,
                            prevLabel = if (wheelMedMinutes > minMins) {
                                if (wheelMedMinutes - 1 == 0) "Breath Only" else "${wheelMedMinutes - 1} min"
                            } else {
                                null
                            },
                            nextLabel = if (wheelMedMinutes < 60) "${wheelMedMinutes + 1} min" else null,
                            onConfirm = {
                                viewModel.startWheelMeditationSession(
                                    sealedActivity = sealedActivity,
                                    pattern = wheelMedPattern,
                                    cycles = wheelMedCycles,
                                    minutes = wheelMedMinutes,
                                )
                                wheelStep = "MED_ACTIVE"
                            },
                            onBack = { wheelGoBack() },
                            onExit = { WheelModeSession.set(false) },
                        )
                    }
                    "MED_ACTIVE" -> {
                        val m = medRemainingSec / 60
                        val s = medRemainingSec % 60
                        val timeText = String.format(Locale.US, "%d:%02d", m, s)
                        val phaseText = when {
                            medCompleted -> "Complete"
                            medPhaseLabel.isNotBlank() -> medPhaseLabel
                            medRunning -> "Stillness"
                            else -> "Paused"
                        }
                        WheelMeditationActiveOverlay(
                            phaseText = phaseText,
                            timeText = timeText,
                            isRunning = medRunning,
                            isCompleted = medCompleted,
                            onTogglePause = {
                                if (medCompleted) {
                                    wheelStep = "MED_PATTERN"
                                    wheelSelectedIdx = 0
                                } else {
                                    viewModel.toggleWheelMeditationPause(sealedActivity)
                                }
                            },
                            onStopBack = { wheelGoBack() },
                            onExit = { WheelModeSession.set(false) },
                        )
                    }
                    else -> {
                        val headerTitle = when (wheelStep) {
                            "MED_PATTERN" -> "Breathing"
                            "ENTRIES" -> "Entries"
                            "STARRED" -> "Starred"
                            "PROMPTS" -> "Prompts"
                            else -> "Journal"
                        }
                        val stepHint = when (wheelStep) {
                            "MED_PATTERN" -> "MEDITATION · STEP 1 OF 3 · PATTERN"
                            "ENTRIES" -> "WHEEL MODE · PICK AN ENTRY"
                            "STARRED" -> "WHEEL MODE · STARRED ENTRIES"
                            "PROMPTS" -> "WHEEL MODE · PICK A PROMPT"
                            else -> "WHEEL MODE · 2× TO EXIT"
                        }
                        WheelModeScaffold(
                            title = headerTitle,
                            stepHint = stepHint,
                            items = wheelItems,
                            selectedIndex = wheelSelectedIdx,
                            onSelectIndex = { wheelSelectedIdx = it },
                            onActivate = { activateWheelItem(it) },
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
internal fun WheelMeditationActiveOverlay(
    phaseText: String,
    timeText: String,
    isRunning: Boolean,
    isCompleted: Boolean,
    onTogglePause: () -> Unit,
    onStopBack: () -> Unit,
    onExit: () -> Unit,
) {
    val colors = LightThemeTokens.colors
    val typography = LightThemeTokens.typography
    val pad = 1.25f.gridUnitsAsDp()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = pad, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "MEDITATION · WHEEL MODE",
                style = typography.detail.copy(
                    fontSize = 14.5f.designVerticalPxToSp(),
                    color = colors.content.copy(alpha = 0.60f),
                ),
            )
            Box(
                modifier = Modifier
                    .border(1.dp, colors.content.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                    .lightClickable(onClick = onExit)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    text = "Exit",
                    style = typography.detail.copy(
                        fontSize = 16f.designVerticalPxToSp(),
                        color = colors.content,
                    ),
                )
            }
        }

        HorizontalDivider(color = colors.content.copy(alpha = 0.18f), thickness = 1.dp)

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = pad)
                .lightClickable(onClick = onTogglePause),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = phaseText.uppercase(Locale.US),
                style = typography.detail.copy(
                    fontSize = 20f.designVerticalPxToSp(),
                    fontWeight = FontWeight.Medium,
                    color = colors.content.copy(alpha = 0.72f),
                ),
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = timeText,
                style = typography.heading.copy(
                    fontSize = 56f.designVerticalPxToSp(),
                    lineHeight = 62f.designVerticalPxToSp(),
                    fontWeight = FontWeight.Light,
                    color = colors.content,
                ),
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(20.dp))
            Box(
                modifier = Modifier
                    .background(
                        if (isRunning) colors.background else colors.content,
                        RoundedCornerShape(10.dp),
                    )
                    .border(1.5.dp, colors.content, RoundedCornerShape(10.dp))
                    .padding(horizontal = 24.dp, vertical = 10.dp),
            ) {
                Text(
                    text = when {
                        isCompleted -> "Done"
                        isRunning -> "Pause"
                        else -> "Resume"
                    },
                    style = typography.detail.copy(
                        fontSize = 19f.designVerticalPxToSp(),
                        fontWeight = FontWeight.Medium,
                        color = if (isRunning) colors.content else colors.background,
                    ),
                )
            }
        }

        HorizontalDivider(color = colors.content.copy(alpha = 0.16f), thickness = 1.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = pad, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Click: Pause/Resume · 2×: Stop · 3×: Exit",
                style = typography.detail.copy(
                    fontSize = 14.5f.designVerticalPxToSp(),
                    color = colors.content.copy(alpha = 0.60f),
                ),
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "Stop",
                style = typography.detail.copy(
                    fontSize = 15.5f.designVerticalPxToSp(),
                    color = colors.content.copy(alpha = 0.78f),
                ),
                modifier = Modifier
                    .padding(start = 10.dp)
                    .lightClickable(onClick = onStopBack),
            )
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
                    lineHeight = 24f.designVerticalPxToSp(),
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
                            .fillMaxWidth()
                            .lightClickable(onClick = onSeeMoreAllEntries)
                            .padding(vertical = 4.dp),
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
                .lightClickable { onOpenEntry(entry.id) }
                .padding(vertical = 2.dp),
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
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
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
            .background(bg, RoundedCornerShape(6.dp))
            .border(
                width = 1.dp,
                color = content.copy(alpha = 0.42f),
                shape = RoundedCornerShape(6.dp),
            )
            .lightClickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        LightText(
            text = label,
            variant = LightTextVariant.Detail,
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
