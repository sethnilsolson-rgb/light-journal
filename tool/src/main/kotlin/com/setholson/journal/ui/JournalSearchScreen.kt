package com.setholson.journal.ui

import android.view.KeyEvent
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
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.ReminderAlarmController
import com.setholson.journal.data.parseJournalSearchQuery
import com.setholson.journal.model.JournalEntry
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextField
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Locale

enum class JournalFilter(val label: String) {
    ALL("All"),
    STARRED("Starred"),
    VOICE("Voice"),
    PHOTOS("Photos"),
    ON_THIS_DAY("On This Day"),
}

class JournalSearchViewModel(
    private val repository: JournalRepository,
) : LightViewModel<Unit>() {

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _filter = MutableStateFlow(JournalFilter.ALL)
    val filter: StateFlow<JournalFilter> = _filter.asStateFlow()

    private val _isEditing = MutableStateFlow(false)
    val isEditing: StateFlow<Boolean> = _isEditing.asStateFlow()

    private val _results = MutableStateFlow<List<JournalEntry>>(emptyList())
    val results: StateFlow<List<JournalEntry>> = _results.asStateFlow()

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        runQuery()
    }

    fun openEditor() {
        _isEditing.value = true
    }

    fun closeEditor() {
        _isEditing.value = false
    }

    fun submitQuery(raw: String) {
        _query.value = raw.trim()
        _isEditing.value = false
        runQuery()
    }

    fun selectFilter(f: JournalFilter) {
        _filter.value = f
        runQuery()
    }

    private fun runQuery() {
        val q = _query.value
        val f = _filter.value
        viewModelScope.launch {
            _results.value = repository.searchEntries(
                query = q,
                onlyStarred = f == JournalFilter.STARRED,
                onlyPhotos = f == JournalFilter.PHOTOS,
                onlyAudio = f == JournalFilter.VOICE,
                onlyOnThisDay = f == JournalFilter.ON_THIS_DAY,
            )
        }
    }
}

class JournalSearchScreen(
    private val sealedActivity: SealedLightActivity,
) : LightScreen<Unit, JournalSearchViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)
    private val isForegroundFlow = MutableStateFlow(true)

    override val viewModelClass: Class<JournalSearchViewModel>
        get() = JournalSearchViewModel::class.java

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

    override fun createViewModel(): JournalSearchViewModel {
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        return JournalSearchViewModel(repository)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        when {
            JournalComposerWheelController.handleKeyDown(keyCode) -> true
            isWheelButtonKey(keyCode) -> true
            else -> super.onKeyDown(keyCode, event)
        }

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean =
        when {
            JournalComposerWheelController.handleKeyMultiple(keyCode, repeatCount) -> true
            isWheelButtonKey(keyCode) -> true
            else -> super.onKeyMultiple(keyCode, repeatCount, event)
        }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        when {
            JournalComposerWheelController.handleKeyUp(keyCode) -> true
            isWheelButtonKey(keyCode) -> true
            else -> super.onKeyUp(keyCode, event)
        }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val query by viewModel.query.collectAsState()
        val filter by viewModel.filter.collectAsState()
        val isEditing by viewModel.isEditing.collectAsState()
        val results by viewModel.results.collectAsState()
        val isForeground by isForegroundFlow.collectAsState()

        val textFieldState = rememberTextFieldState(query)
        val keyboardOptionsFlow = rememberKeyboardOptions()
        val parsedQuery = parseJournalSearchQuery(query)

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val sidePad = 10.dp
            val scrollEndPad = 4.dp

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .then(if (!isEditing) Modifier.swipeToBack { goBack() } else Modifier),
            ) {
                if (isEditing) {
                    JournalCenteredInputComposer(
                        title = "Search",
                        state = textFieldState,
                        keyboardOptionsFlow = keyboardOptionsFlow,
                        vibrator = sealedActivity.vibrator,
                        submitLabel = "Search",
                        placeholder = "Words, #tags, month, day, year\u2026",
                        onSubmit = { text -> viewModel.submitQuery(text) },
                        onBack = { viewModel.closeEditor() },
                        editorKey = "journal-search",
                        isForeground = isForeground,
                    )
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        LightTopBar(
                            leftButton = LightBarButton.LightIcon(
                                icon = LightIcons.BACK,
                                onClick = { goBack() },
                            ),
                            center = LightTopBarCenter.Text("Search"),
                            rightButton = if (query.isNotBlank()) {
                                LightBarButton.Text(
                                    text = "Clear",
                                    onClick = { viewModel.submitQuery("") },
                                )
                            } else {
                                null
                            },
                            modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
                        )

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = sidePad, vertical = 4.dp),
                        ) {
                            LightTextField(
                                label = "",
                                value = query,
                                placeholder = "Words, #tags, month, day, year…",
                                onClick = {
                                    textFieldState.setTextAndPlaceCursorAtEnd(query)
                                    viewModel.openEditor()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = sidePad, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            JournalFilter.entries.forEach { f ->
                                SelectableChip(f.label, f == filter) { viewModel.selectFilter(f) }
                            }
                        }

                        LightScrollView(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(start = sidePad),
                        ) {
                            Spacer(modifier = Modifier.height(6.dp))
                            val countLabel = "${results.size} ${if (results.size == 1) "entry" else "entries"}"
                            val summaryLine = if (parsedQuery.contextLabels.isNotEmpty()) {
                                "${parsedQuery.contextLabels.joinToString(" · ")} · $countLabel"
                            } else {
                                countLabel
                            }
                            LightText(
                                text = summaryLine,
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = scrollEndPad, bottom = 2.dp),
                            )
                            if (query.isBlank()) {
                                LightText(
                                    text = "Try: december, sunday, dec 24, 2024, last week, #family",
                                    variant = LightTextVariant.Superfine,
                                    lighten = true,
                                    modifier = Modifier.padding(end = scrollEndPad, bottom = 6.dp),
                                )
                            } else {
                                Spacer(modifier = Modifier.height(4.dp))
                            }

                        val fmt = SimpleDateFormat("EEE, MMM d, yyyy", Locale.US)
                        results.forEach { entry ->
                            JournalEntryRow(
                                entry = entry,
                                dateLabel = fmt.format(entry.createdAtEpochMs),
                                onClick = {
                                    navigateTo(screenFactory = { act ->
                                        EntryDetailScreen(act, entryId = entry.id)
                                    })
                                },
                                modifier = Modifier.padding(end = scrollEndPad),
                            )
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = content.copy(alpha = 0.16f),
                                modifier = Modifier.padding(end = scrollEndPad),
                            )
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                    }
                }
                }
            }
        }
    }
}
