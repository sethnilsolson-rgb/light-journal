package com.setholson.journal.ui

import androidx.compose.foundation.background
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Locale

class AllEntriesViewModel(
    private val repository: JournalRepository,
) : LightViewModel<Unit>() {

    private val _entries = MutableStateFlow<List<JournalEntry>>(emptyList())
    val entries: StateFlow<List<JournalEntry>> = _entries.asStateFlow()

    private val _selectedTag = MutableStateFlow<String?>(null)
    val selectedTag: StateFlow<String?> = _selectedTag.asStateFlow()

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        viewModelScope.launch {
            _entries.value = repository.getAllEntries()
        }
    }

    fun selectTag(tag: String?) {
        _selectedTag.value = if (_selectedTag.value.equals(tag, ignoreCase = true)) null else tag
    }
}

/**
 * Full scrollable chronological archive of all journal entries, matching E-Reader's
 * "More Books" / Library drill-down pattern so Home remains 100% non-scrolling.
 */
class AllEntriesScreen(
    private val sealedActivity: SealedLightActivity,
) : LightScreen<Unit, AllEntriesViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)

    override val viewModelClass: Class<AllEntriesViewModel>
        get() = AllEntriesViewModel::class.java

    override fun createViewModel(): AllEntriesViewModel = AllEntriesViewModel(repository)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val allEntries by viewModel.entries.collectAsState()
        val selectedTag by viewModel.selectedTag.collectAsState()

        val usedTags = allEntries
            .flatMap { it.tags }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .map { it.key }

        val visibleEntries = if (selectedTag == null) {
            allEntries
        } else {
            allEntries.filter { entry ->
                entry.tags.any { it.equals(selectedTag, ignoreCase = true) }
            }
        }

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
                        center = LightTopBarCenter.Text("Entries (${visibleEntries.size})"),
                        rightButton = LightBarButton.LightIcon(
                            icon = LightIcons.SEARCH,
                            onClick = {
                                navigateTo(screenFactory = { act -> JournalSearchScreen(act) })
                            },
                        ),
                        modifier = Modifier.padding(bottom = 2.dp),
                    )

                    if (usedTags.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = sidePad, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SelectableChip(
                                label = "All",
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
                            LightText(
                                text = "No entries match.",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, top = 14.dp),
                            )
                        } else {
                            var lastMonthHeader = ""
                            val monthFmt = SimpleDateFormat("MMMM yyyy", Locale.US)
                            val dayFmt = SimpleDateFormat("EEE, MMM d · h:mm a", Locale.US)

                            visibleEntries.forEach { entry ->
                                val monthHeader = monthFmt.format(entry.createdAtEpochMs)
                                if (monthHeader != lastMonthHeader) {
                                    lastMonthHeader = monthHeader
                                    LightText(
                                        text = monthHeader.uppercase(Locale.US),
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
