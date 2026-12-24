package com.setholson.journal.ui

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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.CachedWeeklyAiReflection
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.TranscriptionService
import com.setholson.journal.data.WeeklySummaryEngine
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalSettings
import com.setholson.journal.model.WeeklySummaryReport
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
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
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Calendar

class WeeklySummaryViewModel(
    private val repository: JournalRepository,
    private val initialWeekKey: String?,
) : LightViewModel<Unit>() {

    private var allEntries: List<JournalEntry> = emptyList()
    private var wellnessSecondsByDate: Map<String, Int> = emptyMap()
    private var aiJob: Job? = null

    private val _availableWeekKeys = MutableStateFlow<List<String>>(emptyList())
    val availableWeekKeys: StateFlow<List<String>> = _availableWeekKeys.asStateFlow()

    private val _selectedWeekIndex = MutableStateFlow(0)
    val selectedWeekIndex: StateFlow<Int> = _selectedWeekIndex.asStateFlow()

    private val _report = MutableStateFlow<WeeklySummaryReport?>(null)
    val report: StateFlow<WeeklySummaryReport?> = _report.asStateFlow()

    private val _settings = MutableStateFlow(JournalSettings())
    val settings: StateFlow<JournalSettings> = _settings.asStateFlow()

    private val _aiReflection = MutableStateFlow<CachedWeeklyAiReflection?>(null)
    val aiReflection: StateFlow<CachedWeeklyAiReflection?> = _aiReflection.asStateFlow()

    private val _aiLoading = MutableStateFlow(false)
    val aiLoading: StateFlow<Boolean> = _aiLoading.asStateFlow()

    private val _aiError = MutableStateFlow<String?>(null)
    val aiError: StateFlow<String?> = _aiError.asStateFlow()

    private val _savedEntryMessage = MutableStateFlow<String?>(null)
    val savedEntryMessage: StateFlow<String?> = _savedEntryMessage.asStateFlow()

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        viewModelScope.launch {
            val loadedSettings = repository.getSettings()
            _settings.value = loadedSettings
            allEntries = repository.getAllEntries()
            wellnessSecondsByDate = repository.getWellnessSecondsByDateIso()

            val keys = WeeklySummaryEngine.listAvailableWeekKeys(allEntries)
            _availableWeekKeys.value = keys
            if (keys.isEmpty()) {
                _report.value = null
                return@launch
            }

            val currentSelected = _report.value?.weekKey
            val preferredKey = currentSelected
                ?: initialWeekKey?.takeIf { it in keys }
                ?: WeeklySummaryEngine.buildRecommendedHomeSummary(allEntries, wellnessSecondsByDate)?.weekKey
                ?: keys.first()

            val idx = keys.indexOf(preferredKey).coerceAtLeast(0)
            selectWeekAtIndex(idx)
        }
    }

    fun stepOlderWeek() {
        val keys = _availableWeekKeys.value
        val next = _selectedWeekIndex.value + 1
        if (next in keys.indices) {
            selectWeekAtIndex(next)
        }
    }

    fun stepNewerWeek() {
        val keys = _availableWeekKeys.value
        val prev = _selectedWeekIndex.value - 1
        if (prev in keys.indices) {
            selectWeekAtIndex(prev)
        }
    }

    private fun selectWeekAtIndex(index: Int) {
        val keys = _availableWeekKeys.value
        val weekKey = keys.getOrNull(index) ?: return
        _selectedWeekIndex.value = index
        _savedEntryMessage.value = null

        val built = WeeklySummaryEngine.buildWeeklySummary(
            weekKey = weekKey,
            allEntries = allEntries,
            wellnessSecondsByDate = wellnessSecondsByDate,
        )
        _report.value = built
        _aiReflection.value = null
        _aiError.value = null
        _aiLoading.value = false

        val s = _settings.value
        if (built != null && s.weeklySummaryAiEnabled && TranscriptionService.isConfigured(s)) {
            loadOrGenerateAiReflection(built, forceRefresh = false)
        }
    }

    fun refreshAiReflection() {
        val current = _report.value ?: return
        val s = _settings.value
        if (!s.weeklySummaryAiEnabled || !TranscriptionService.isConfigured(s)) return
        loadOrGenerateAiReflection(current, forceRefresh = true)
    }

    private fun loadOrGenerateAiReflection(report: WeeklySummaryReport, forceRefresh: Boolean) {
        aiJob?.cancel()
        aiJob = viewModelScope.launch {
            if (!forceRefresh) {
                val cached = WeeklySummaryEngine.getCachedAiReflection(
                    filesDir = repository.rootFilesDir,
                    weekKey = report.weekKey,
                    contentHash = report.contentHash,
                )
                if (cached != null) {
                    _aiReflection.value = cached
                    _aiError.value = null
                    _aiLoading.value = false
                    return@launch
                }
            }
            _aiLoading.value = true
            _aiError.value = null
            val res = WeeklySummaryEngine.generateOrLoadAiReflection(
                filesDir = repository.rootFilesDir,
                report = report,
                settings = _settings.value,
                forceRefresh = forceRefresh,
            )
            _aiLoading.value = false
            res.fold(
                onSuccess = {
                    _aiReflection.value = it
                    _aiError.value = null
                },
                onFailure = { err ->
                    _aiError.value = err.message ?: "Could not load reflection."
                },
            )
        }
    }

    fun saveSummaryAsEntry(onSaved: (Long) -> Unit) {
        val current = _report.value ?: return
        viewModelScope.launch {
            val now = Calendar.getInstance()
            val body = WeeklySummaryEngine.formatSummaryAsEntryBody(current, _aiReflection.value)
            val entry = JournalEntry(
                createdAtEpochMs = now.timeInMillis,
                updatedAtEpochMs = now.timeInMillis,
                year = now.get(Calendar.YEAR),
                month = now.get(Calendar.MONTH) + 1,
                dayOfMonth = now.get(Calendar.DAY_OF_MONTH),
                title = "Weekly Recap · ${current.rangeLabel}",
                body = body,
                mood = current.topMoods.firstOrNull()?.first ?: com.setholson.journal.model.JournalMood.NONE,
                tags = (listOf("weekly-recap") + current.topTags.take(3).map { it.first }).distinct(),
                locationName = _settings.value.defaultCity,
                sourceApp = "Light Journal",
            )
            val id = repository.saveEntry(entry)
            _savedEntryMessage.value = "Saved to Journal"
            onSaved(id)
        }
    }
}

/**
 * Calm, monochrome Weekly Summary screen.
 *
 * Tier 1 (100% on-device) always renders cleanly with zero AI prompts or upsells.
 * Tier 2 (optional AI Reflection) renders ONLY if explicitly enabled in Settings with a key.
 */
class WeeklySummaryScreen(
    private val sealedActivity: SealedLightActivity,
    private val initialWeekKey: String? = null,
) : LightScreen<Unit, WeeklySummaryViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)
    private val isForegroundFlow = MutableStateFlow(true)

    override val viewModelClass: Class<WeeklySummaryViewModel>
        get() = WeeklySummaryViewModel::class.java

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

    override fun createViewModel(): WeeklySummaryViewModel =
        WeeklySummaryViewModel(repository, initialWeekKey)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        if (isWheelButtonKey(keyCode)) true else super.onKeyDown(keyCode, event)

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean =
        if (isWheelButtonKey(keyCode)) true else super.onKeyMultiple(keyCode, repeatCount, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (isWheelButtonKey(keyCode)) true else super.onKeyUp(keyCode, event)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val isForeground by isForegroundFlow.collectAsState()
        val availableKeys by viewModel.availableWeekKeys.collectAsState()
        val selectedIndex by viewModel.selectedWeekIndex.collectAsState()
        val report by viewModel.report.collectAsState()
        val settings by viewModel.settings.collectAsState()
        val aiReflection by viewModel.aiReflection.collectAsState()
        val aiLoading by viewModel.aiLoading.collectAsState()
        val aiError by viewModel.aiError.collectAsState()
        val savedMessage by viewModel.savedEntryMessage.collectAsState()

        val canGoOlder = selectedIndex + 1 < availableKeys.size
        val canGoNewer = selectedIndex > 0
        val aiTierActive = settings.weeklySummaryAiEnabled && TranscriptionService.isConfigured(settings)

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val dividerColor = content.copy(alpha = 0.16f)
            val sidePad = 1.5f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .swipeToBack { goBack() },
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    BatteryTopBar(
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.BACK,
                            onClick = { goBack() },
                        ),
                        center = LightTopBarCenter.Text("Weekly Recap"),
                        isForeground = isForeground,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )

                    val currentReport = report
                    if (currentReport == null) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(horizontal = sidePad),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            LightText(
                                text = "Write an entry to see your weekly recap here.",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                            )
                        }
                    } else {
                        // Compact week switcher bar
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = sidePad, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Box(
                                modifier = Modifier
                                    .border(
                                        1.dp,
                                        content.copy(alpha = if (canGoOlder) 0.42f else 0.14f),
                                        RoundedCornerShape(4.dp),
                                    )
                                    .then(if (canGoOlder) Modifier.lightClickable { viewModel.stepOlderWeek() } else Modifier)
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                LightText(
                                    text = "‹ Prev",
                                    variant = LightTextVariant.Superfine,
                                    lighten = !canGoOlder,
                                )
                            }

                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                LightText(
                                    text = currentReport.rangeLabel,
                                    variant = LightTextVariant.Detail,
                                    maxLines = 1,
                                )
                                LightText(
                                    text = if (currentReport.isCurrentWeek) {
                                        "This week · ${currentReport.yearLabel}"
                                    } else {
                                        currentReport.yearLabel
                                    },
                                    variant = LightTextVariant.Superfine,
                                    lighten = true,
                                    maxLines = 1,
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .border(
                                        1.dp,
                                        content.copy(alpha = if (canGoNewer) 0.42f else 0.14f),
                                        RoundedCornerShape(4.dp),
                                    )
                                    .then(if (canGoNewer) Modifier.lightClickable { viewModel.stepNewerWeek() } else Modifier)
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                LightText(
                                    text = "Next ›",
                                    variant = LightTextVariant.Superfine,
                                    lighten = !canGoNewer,
                                )
                            }
                        }

                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = dividerColor,
                            modifier = Modifier.padding(horizontal = sidePad),
                        )

                        LightScrollView(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(start = sidePad),
                        ) {
                            Spacer(modifier = Modifier.height(10.dp))

                            // Week at a glance (plain monochrome stats line)
                            val statsParts = buildList {
                                add("${currentReport.entryCount} ${if (currentReport.entryCount == 1) "entry" else "entries"}")
                                add("${currentReport.activeDays}/7 days")
                                if (currentReport.totalWords > 0) add("${currentReport.totalWords} words")
                                if (currentReport.meditationMinutes > 0) add("${currentReport.meditationMinutes}m calm")
                                if (currentReport.audioCount > 0) add("${currentReport.audioCount} voice")
                                if (currentReport.photoCount > 0) add("${currentReport.photoCount} photo")
                            }
                            LightText(
                                text = statsParts.joinToString(" · "),
                                variant = LightTextVariant.Superfine,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 10.dp),
                            )

                            // Tier 1 On-Device Overview
                            LightText(
                                text = currentReport.overviewParagraph,
                                variant = LightTextVariant.Paragraph,
                                modifier = Modifier.padding(end = sidePad, bottom = 12.dp),
                            )

                            // Tier 2 Quiet AI Reflection (ONLY rendered when explicitly enabled in Settings + key set)
                            if (aiTierActive) {
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = dividerColor,
                                    modifier = Modifier.padding(end = sidePad, bottom = 10.dp),
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad, bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    LightText(
                                        text = "REFLECTION",
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                    )
                                    if (!aiLoading) {
                                        LightText(
                                            text = "Refresh",
                                            variant = LightTextVariant.Superfine,
                                            lighten = true,
                                            modifier = Modifier.lightClickable { viewModel.refreshAiReflection() },
                                        )
                                    }
                                }

                                when {
                                    aiLoading -> {
                                        LightText(
                                            text = "Writing weekly reflection…",
                                            variant = LightTextVariant.Detail,
                                            lighten = true,
                                            modifier = Modifier.padding(end = sidePad, bottom = 12.dp),
                                        )
                                    }
                                    aiReflection != null -> {
                                        val ref = aiReflection!!
                                        LightText(
                                            text = ref.reflectionText,
                                            variant = LightTextVariant.Paragraph,
                                            modifier = Modifier.padding(end = sidePad, bottom = 10.dp),
                                        )
                                        if (ref.prompts.isNotEmpty()) {
                                            LightText(
                                                text = "LOOKING AHEAD",
                                                variant = LightTextVariant.Superfine,
                                                lighten = true,
                                                modifier = Modifier.padding(end = sidePad, top = 4.dp, bottom = 4.dp),
                                            )
                                            ref.prompts.forEach { prompt ->
                                                LightText(
                                                    text = "• $prompt",
                                                    variant = LightTextVariant.Detail,
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(end = sidePad)
                                                        .lightClickable {
                                                            navigateTo(screenFactory = { act ->
                                                                EntryEditorScreen(
                                                                    act,
                                                                    entryId = null,
                                                                    initialPrompt = prompt,
                                                                )
                                                            })
                                                        }
                                                        .padding(vertical = 4.dp),
                                                )
                                            }
                                            Spacer(modifier = Modifier.height(6.dp))
                                        }
                                    }
                                    aiError != null -> {
                                        LightText(
                                            text = aiError!!,
                                            variant = LightTextVariant.Detail,
                                            lighten = true,
                                            modifier = Modifier.padding(end = sidePad, bottom = 10.dp),
                                        )
                                    }
                                }
                            }

                            // Moods, Tags, Places
                            if (currentReport.moodArc.isNotEmpty() || currentReport.topTags.isNotEmpty() || currentReport.topPlaces.isNotEmpty()) {
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = dividerColor,
                                    modifier = Modifier.padding(end = sidePad, bottom = 10.dp),
                                )
                                LightText(
                                    text = "THEMES & TONE",
                                    variant = LightTextVariant.Superfine,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                                )
                                if (currentReport.moodArc.isNotEmpty()) {
                                    val arcLine = currentReport.moodArc.joinToString(" → ") { (day, mood) ->
                                        "$day ${mood.label}"
                                    }
                                    LightText(
                                        text = arcLine,
                                        variant = LightTextVariant.Detail,
                                        modifier = Modifier.padding(end = sidePad, bottom = 5.dp),
                                    )
                                }
                                if (currentReport.topTags.isNotEmpty()) {
                                    val tagLine = currentReport.topTags.joinToString("  ") { (tag, count) ->
                                        if (count > 1) "#$tag ($count)" else "#$tag"
                                    }
                                    LightText(
                                        text = tagLine,
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad, bottom = 5.dp),
                                    )
                                }
                                if (currentReport.topPlaces.isNotEmpty()) {
                                    LightText(
                                        text = currentReport.topPlaces.joinToString(" · "),
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad, bottom = 10.dp),
                                    )
                                } else {
                                    Spacer(modifier = Modifier.height(6.dp))
                                }
                            }

                            // Verbatim Key Moments (tap to jump straight to that journal entry)
                            if (currentReport.highlights.isNotEmpty()) {
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = dividerColor,
                                    modifier = Modifier.padding(end = sidePad, bottom = 10.dp),
                                )
                                LightText(
                                    text = "KEY MOMENTS",
                                    variant = LightTextVariant.Superfine,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                                )
                                currentReport.highlights.forEachIndexed { idx, h ->
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = sidePad)
                                            .lightClickable {
                                                navigateTo(screenFactory = { act ->
                                                    EntryDetailScreen(act, entryId = h.entryId)
                                                })
                                            }
                                            .padding(vertical = 6.dp),
                                    ) {
                                        val kicker = buildString {
                                            append(h.dayLabel)
                                            if (h.starred) append(" · ★")
                                        }
                                        LightText(
                                            text = kicker,
                                            variant = LightTextVariant.Superfine,
                                            lighten = true,
                                        )
                                        LightText(
                                            text = "“${h.quote}”",
                                            variant = LightTextVariant.Detail,
                                            maxLines = 4,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(top = 2.dp),
                                        )
                                    }
                                    if (idx < currentReport.highlights.lastIndex) {
                                        HorizontalDivider(
                                            thickness = 0.5.dp,
                                            color = dividerColor,
                                            modifier = Modifier.padding(end = sidePad),
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(10.dp))
                            }

                            // Save recap as a permanent Journal entry
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = dividerColor,
                                modifier = Modifier.padding(end = sidePad, bottom = 12.dp),
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad)
                                    .border(1.dp, content.copy(alpha = 0.42f), RoundedCornerShape(5.dp))
                                    .lightClickable {
                                        viewModel.saveSummaryAsEntry { savedId ->
                                            navigateTo(screenFactory = { act ->
                                                EntryDetailScreen(act, entryId = savedId)
                                            })
                                        }
                                    }
                                    .padding(vertical = 9.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                LightText(
                                    text = savedMessage ?: "Save Recap as Entry",
                                    variant = LightTextVariant.Detail,
                                )
                            }
                            Spacer(modifier = Modifier.height(22.dp))
                        }
                    }
                }
            }
        }
    }
}
