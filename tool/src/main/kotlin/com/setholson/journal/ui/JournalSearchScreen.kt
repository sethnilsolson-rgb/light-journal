package com.setholson.journal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import com.setholson.journal.db.JournalDatabase
import com.setholson.journal.model.JournalEntry
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.buildDatabase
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
                onlyOnThisDay = f == JournalFilter.ON_THIS_DAY,
            )
        }
    }
}

class JournalSearchScreen(
    private val sealedActivity: SealedLightActivity,
) : LightScreen<Unit, JournalSearchViewModel>(sealedActivity) {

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

    override val viewModelClass: Class<JournalSearchViewModel>
        get() = JournalSearchViewModel::class.java

    override fun createViewModel(): JournalSearchViewModel {
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        return JournalSearchViewModel(repository)
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val query by viewModel.query.collectAsState()
        val filter by viewModel.filter.collectAsState()
        val isEditing by viewModel.isEditing.collectAsState()
        val results by viewModel.results.collectAsState()

        val textFieldState = rememberTextFieldState(query)
        val keyboardOptionsFlow = rememberKeyboardOptions()

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val sidePad = 1.5f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .swipeToBack {
                        if (isEditing) viewModel.closeEditor() else goBack()
                    },
            ) {
                if (isEditing) {
                    JournalCenteredInputComposer(
                        title = "Search Journal",
                        state = textFieldState,
                        keyboardOptionsFlow = keyboardOptionsFlow,
                        vibrator = sealedActivity.vibrator,
                        submitLabel = "Search",
                        placeholder = "Words, tags, location, mood\u2026",
                        onSubmit = { text -> viewModel.submitQuery(text) },
                        onBack = { viewModel.closeEditor() },
                        editorKey = "journal-search",
                    )
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        LightTopBar(
                            leftButton = LightBarButton.LightIcon(
                                icon = LightIcons.BACK,
                                onClick = { goBack() },
                            ),
                            center = LightTopBarCenter.Text("Search"),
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
                                placeholder = "Search text, tags, location, weather, mood...",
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
                            LightText(
                                text = "${results.size} ${if (results.size == 1) "entry" else "entries"}",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                            )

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
                                    modifier = Modifier.padding(end = sidePad),
                                )
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = content.copy(alpha = 0.16f),
                                    modifier = Modifier.padding(end = sidePad),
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
