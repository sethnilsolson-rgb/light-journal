package com.setholson.journal.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.model.JournalEntry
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

enum class ArchiveBrowseMode(val label: String) {
    RECENT("Recent"),
    BY_MONTH("By Month"),
    BY_DAY("By Day"),
}

private val ARCHIVE_MONTH_SHORT = listOf(
    "Jan", "Feb", "Mar", "Apr", "May", "Jun",
    "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
)

private val ARCHIVE_MONTH_FULL = listOf(
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
)

private fun maxDaysInCalendarMonth(month1Based: Int): Int = when (month1Based) {
    2 -> 29
    4, 6, 9, 11 -> 30
    else -> 31
}

class AllEntriesViewModel(
    private val repository: JournalRepository,
    private val onlyOnThisDay: Boolean,
    initialMode: ArchiveBrowseMode,
) : LightViewModel<Unit>() {

    private val today = Calendar.getInstance()

    private val _entries = MutableStateFlow<List<JournalEntry>>(emptyList())
    val entries: StateFlow<List<JournalEntry>> = _entries.asStateFlow()

    private val _selectedTag = MutableStateFlow<String?>(null)
    val selectedTag: StateFlow<String?> = _selectedTag.asStateFlow()

    private val _browseMode = MutableStateFlow(initialMode)
    val browseMode: StateFlow<ArchiveBrowseMode> = _browseMode.asStateFlow()

    private val _oldestFirst = MutableStateFlow(false)
    val oldestFirst: StateFlow<Boolean> = _oldestFirst.asStateFlow()

    // 1..12 (defaults to current calendar month)
    private val _selectedMonth = MutableStateFlow(today.get(Calendar.MONTH) + 1)
    val selectedMonth: StateFlow<Int> = _selectedMonth.asStateFlow()

    // 1..31 (defaults to today's day of month)
    private val _selectedDay = MutableStateFlow(today.get(Calendar.DAY_OF_MONTH))
    val selectedDay: StateFlow<Int> = _selectedDay.asStateFlow()

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        viewModelScope.launch {
            _entries.value = if (onlyOnThisDay) {
                repository.getOnThisDayEntries()
            } else {
                repository.getAllEntries()
            }
        }
    }

    fun selectTag(tag: String?) {
        _selectedTag.value = if (_selectedTag.value.equals(tag, ignoreCase = true)) null else tag
    }

    fun selectBrowseMode(mode: ArchiveBrowseMode) {
        _browseMode.value = mode
    }

    fun toggleSortOrder() {
        _oldestFirst.value = !_oldestFirst.value
    }

    fun selectMonth(month1Based: Int) {
        val clamped = month1Based.coerceIn(1, 12)
        _selectedMonth.value = clamped
        val maxDay = maxDaysInCalendarMonth(clamped)
        if (_selectedDay.value > maxDay) {
            _selectedDay.value = maxDay
        }
    }

    fun selectDay(day: Int) {
        val maxDay = maxDaysInCalendarMonth(_selectedMonth.value)
        _selectedDay.value = day.coerceIn(1, maxDay)
    }

    fun stepDay(delta: Int) {
        val maxDay = maxDaysInCalendarMonth(_selectedMonth.value)
        val next = _selectedDay.value + delta
        when {
            next < 1 -> {
                val prevMonth = if (_selectedMonth.value == 1) 12 else _selectedMonth.value - 1
                _selectedMonth.value = prevMonth
                _selectedDay.value = maxDaysInCalendarMonth(prevMonth)
            }
            next > maxDay -> {
                val nextMonth = if (_selectedMonth.value == 12) 1 else _selectedMonth.value + 1
                _selectedMonth.value = nextMonth
                _selectedDay.value = 1
            }
            else -> _selectedDay.value = next
        }
    }
}

/**
 * Full scrollable archive of journal entries supporting:
 * - Chronological Recent (newest or oldest first)
 * - By Month across all years (e.g., every December across 2026, 2025, 2024…)
 * - By Day across all years (e.g., every Dec 24 across all years)
 * - Previous Years ("On This Day")
 */
class AllEntriesScreen(
    private val sealedActivity: SealedLightActivity,
    private val onlyOnThisDay: Boolean = false,
    private val initialMode: ArchiveBrowseMode = ArchiveBrowseMode.RECENT,
) : LightScreen<Unit, AllEntriesViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)

    private val isForegroundFlow = MutableStateFlow(true)

    override val viewModelClass: Class<AllEntriesViewModel>
        get() = AllEntriesViewModel::class.java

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

    override fun createViewModel(): AllEntriesViewModel =
        AllEntriesViewModel(repository, onlyOnThisDay, initialMode)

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
        val allEntries by viewModel.entries.collectAsState()
        val selectedTag by viewModel.selectedTag.collectAsState()
        val browseMode by viewModel.browseMode.collectAsState()
        val oldestFirst by viewModel.oldestFirst.collectAsState()
        val selectedMonth by viewModel.selectedMonth.collectAsState()
        val selectedDay by viewModel.selectedDay.collectAsState()

        val tagFilteredEntries = remember(allEntries, selectedTag) {
            if (selectedTag == null) {
                allEntries
            } else {
                allEntries.filter { entry ->
                    entry.tags.any { it.equals(selectedTag, ignoreCase = true) }
                }
            }
        }

        val usedTags = remember(allEntries) {
            allEntries
                .flatMap { it.tags }
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .groupingBy { it }
                .eachCount()
                .entries
                .sortedByDescending { it.value }
                .map { it.key }
        }

        val monthCounts = remember(tagFilteredEntries) {
            tagFilteredEntries.groupingBy { it.month }.eachCount()
        }

        val daysInSelectedMonthWithEntries = remember(tagFilteredEntries, selectedMonth) {
            tagFilteredEntries
                .filter { it.month == selectedMonth }
                .groupingBy { it.dayOfMonth }
                .eachCount()
                .entries
                .sortedBy { it.key }
        }

        val visibleEntries = remember(
            tagFilteredEntries,
            onlyOnThisDay,
            browseMode,
            selectedMonth,
            selectedDay,
            oldestFirst,
        ) {
            val base = when {
                onlyOnThisDay -> tagFilteredEntries
                browseMode == ArchiveBrowseMode.BY_MONTH -> tagFilteredEntries.filter { it.month == selectedMonth }
                browseMode == ArchiveBrowseMode.BY_DAY -> tagFilteredEntries.filter {
                    it.month == selectedMonth && it.dayOfMonth == selectedDay
                }
                else -> tagFilteredEntries
            }
            if (oldestFirst) {
                base.sortedBy { it.createdAtEpochMs }
            } else {
                base.sortedByDescending { it.createdAtEpochMs }
            }
        }

        val currentYear = Calendar.getInstance().get(Calendar.YEAR)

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
                    val title = when {
                        onlyOnThisDay -> "Previous Years (${visibleEntries.size})"
                        browseMode == ArchiveBrowseMode.BY_MONTH ->
                            "${ARCHIVE_MONTH_FULL[selectedMonth - 1]} (${visibleEntries.size})"
                        browseMode == ArchiveBrowseMode.BY_DAY ->
                            "${ARCHIVE_MONTH_SHORT[selectedMonth - 1]} $selectedDay (${visibleEntries.size})"
                        else -> "Archive (${visibleEntries.size})"
                    }
                    BatteryTopBar(
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.BACK,
                            onClick = { goBack() },
                        ),
                        center = LightTopBarCenter.Text(title),
                        rightButton = LightBarButton.LightIcon(
                            icon = LightIcons.SEARCH,
                            onClick = {
                                navigateTo(screenFactory = { act -> JournalSearchScreen(act) })
                            },
                        ),
                        isForeground = isForeground,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )

                    // Mode & sort bar (Recent | By Month | By Day + Newest/Oldest toggle)
                    if (!onlyOnThisDay) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = sidePad, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ArchiveBrowseMode.entries.forEach { mode ->
                                SelectableChip(
                                    label = mode.label,
                                    selected = browseMode == mode,
                                    onClick = { viewModel.selectBrowseMode(mode) },
                                )
                            }
                            SelectableChip(
                                label = if (oldestFirst) "Oldest ↑" else "Newest ↓",
                                selected = oldestFirst,
                                onClick = { viewModel.toggleSortOrder() },
                            )
                        }

                        // Month selector across all years (used in both By Month and By Day)
                        if (browseMode == ArchiveBrowseMode.BY_MONTH || browseMode == ArchiveBrowseMode.BY_DAY) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = sidePad, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                (1..12).forEach { m ->
                                    val count = monthCounts[m] ?: 0
                                    val label = if (count > 0) {
                                        "${ARCHIVE_MONTH_SHORT[m - 1]} ($count)"
                                    } else {
                                        ARCHIVE_MONTH_SHORT[m - 1]
                                    }
                                    SelectableChip(
                                        label = label,
                                        selected = selectedMonth == m,
                                        onClick = { viewModel.selectMonth(m) },
                                    )
                                }
                            }
                        }

                        // Day-of-month stepper + quick day pills when in By Day mode
                        if (browseMode == ArchiveBrowseMode.BY_DAY) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = sidePad, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .border(1.dp, content.copy(alpha = 0.4f), RoundedCornerShape(4.dp))
                                        .lightClickable { viewModel.stepDay(-1) }
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    LightText(text = "‹ Day", variant = LightTextVariant.Superfine)
                                }
                                LightText(
                                    text = "${ARCHIVE_MONTH_FULL[selectedMonth - 1]} $selectedDay · All Years",
                                    variant = LightTextVariant.Detail,
                                )
                                Box(
                                    modifier = Modifier
                                        .border(1.dp, content.copy(alpha = 0.4f), RoundedCornerShape(4.dp))
                                        .lightClickable { viewModel.stepDay(1) }
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    LightText(text = "Day ›", variant = LightTextVariant.Superfine)
                                }
                            }

                            if (daysInSelectedMonthWithEntries.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(horizontal = sidePad, vertical = 3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    daysInSelectedMonthWithEntries.forEach { (dayNum, count) ->
                                        val label = if (count > 1) "$dayNum ($count)" else "$dayNum"
                                        SelectableChip(
                                            label = label,
                                            selected = selectedDay == dayNum,
                                            onClick = { viewModel.selectDay(dayNum) },
                                        )
                                    }
                                }
                            }
                        }

                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = dividerColor,
                            modifier = Modifier.padding(horizontal = sidePad, vertical = 2.dp),
                        )
                    }

                    if (usedTags.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = sidePad, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SelectableChip(
                                label = "All Tags",
                                selected = selectedTag == null,
                                onClick = { viewModel.selectTag(null) },
                            )
                            usedTags.forEach { tag ->
                                SelectableChip(
                                    label = "#$tag",
                                    selected = selectedTag.equals(tag, ignoreCase = true),
                                    onClick = { viewModel.selectTag(tag) },
                                )
                            }
                        }
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = dividerColor,
                            modifier = Modifier.padding(horizontal = sidePad),
                        )
                    }

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = sidePad),
                    ) {
                        if (visibleEntries.isEmpty()) {
                            val emptyText = when {
                                onlyOnThisDay -> "No entries from previous years on this date."
                                browseMode == ArchiveBrowseMode.BY_MONTH ->
                                    "No entries in ${ARCHIVE_MONTH_FULL[selectedMonth - 1]}."
                                browseMode == ArchiveBrowseMode.BY_DAY ->
                                    "No entries on ${ARCHIVE_MONTH_FULL[selectedMonth - 1]} $selectedDay across any year."
                                else -> "No entries yet."
                            }
                            LightText(
                                text = emptyText,
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, top = 14.dp),
                            )
                        } else {
                            var lastSectionHeader = ""
                            val monthFmt = SimpleDateFormat("MMMM yyyy", Locale.US)
                            val dayFmt = SimpleDateFormat("EEE, MMM d, yyyy · h:mm a", Locale.US)

                            // Precompute per-year counts for By Month / By Day headers
                            val countByYear = remember(visibleEntries) {
                                visibleEntries.groupingBy { it.year }.eachCount()
                            }

                            visibleEntries.forEach { entry ->
                                val sectionHeader = when {
                                    onlyOnThisDay -> {
                                        val yrsAgo = (currentYear - entry.year).coerceAtLeast(1)
                                        val yrsText = if (yrsAgo == 1) "1 YEAR AGO" else "$yrsAgo YEARS AGO"
                                        "${entry.year} · $yrsText"
                                    }
                                    browseMode == ArchiveBrowseMode.BY_MONTH -> {
                                        val yrCount = countByYear[entry.year] ?: 1
                                        val label = if (yrCount == 1) "1 ENTRY" else "$yrCount ENTRIES"
                                        "${ARCHIVE_MONTH_FULL[selectedMonth - 1].uppercase(Locale.US)} ${entry.year} · $label"
                                    }
                                    browseMode == ArchiveBrowseMode.BY_DAY -> {
                                        val yrsAgo = currentYear - entry.year
                                        val suffix = when {
                                            yrsAgo == 0 -> "THIS YEAR"
                                            yrsAgo == 1 -> "1 YEAR AGO"
                                            yrsAgo > 1 -> "$yrsAgo YEARS AGO"
                                            else -> ""
                                        }
                                        if (suffix.isNotEmpty()) "${entry.year} · $suffix" else "${entry.year}"
                                    }
                                    else -> monthFmt.format(entry.createdAtEpochMs).uppercase(Locale.US)
                                }
                                if (sectionHeader != lastSectionHeader) {
                                    lastSectionHeader = sectionHeader
                                    LightText(
                                        text = sectionHeader,
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad, top = 12.dp, bottom = 2.dp),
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
