package com.setholson.journal.ui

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.JournalImportParser
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.ReminderAlarmController
import com.setholson.journal.data.WeatherContextService
import com.setholson.journal.db.JournalDatabase
import com.setholson.journal.model.CIRCUMSTANCE_PRESETS
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.thelightphone.sdk.LightMedia
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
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
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

enum class EditorField {
    TITLE,
    BODY,
    LOCATION,
    WEATHER,
    DATE_ISO,
    TAGS,
}

data class EntryDraft(
    val id: Long = 0L,
    val externalId: String = "",
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val title: String = "",
    val body: String = "",
    val promptUsed: String = "",
    val mood: JournalMood = JournalMood.NONE,
    val tags: List<String> = emptyList(),
    val locationName: String = "",
    val weatherSummary: String = "",
    val circumstances: String = "",
    val photoFiles: List<String> = emptyList(),
    val starred: Boolean = false,
    val sourceApp: String = "Light Journal",
)

class EntryEditorViewModel(
    private val repository: JournalRepository,
    private val media: LightMedia,
    entryId: Long?,
    initialPrompt: String?,
) : LightViewModel<Unit>() {

    private val _draft = MutableStateFlow(EntryDraft(promptUsed = initialPrompt.orEmpty()))
    val draft: StateFlow<EntryDraft> = _draft.asStateFlow()

    private val _activeField = MutableStateFlow<EditorField?>(null)
    val activeField: StateFlow<EditorField?> = _activeField.asStateFlow()

    private val _statusNote = MutableStateFlow<String?>(null)
    val statusNote: StateFlow<String?> = _statusNote.asStateFlow()

    private val _showAlbumPicker = MutableStateFlow(false)
    val showAlbumPicker: StateFlow<Boolean> = _showAlbumPicker.asStateFlow()

    private val _albumImages = MutableStateFlow<List<LightMedia.Item.Image>>(emptyList())
    val albumImages: StateFlow<List<LightMedia.Item.Image>> = _albumImages.asStateFlow()

    init {
        viewModelScope.launch {
            if (entryId != null) {
                repository.getEntryById(entryId)?.let { existing ->
                    _draft.value = EntryDraft(
                        id = existing.id,
                        externalId = existing.externalId,
                        createdAtEpochMs = existing.createdAtEpochMs,
                        title = existing.title,
                        body = existing.body,
                        promptUsed = existing.promptUsed,
                        mood = existing.mood,
                        tags = existing.tags,
                        locationName = existing.locationName,
                        weatherSummary = existing.weatherSummary,
                        circumstances = existing.circumstances,
                        photoFiles = existing.photoFiles,
                        starred = existing.starred,
                        sourceApp = existing.sourceApp,
                    )
                }
            } else {
                // Auto-stamp background context (location, weather, time of day) for new entries
                val settings = repository.getSettings()
                val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                val autoCircumstance = when (hour) {
                    in 5..10 -> "Quiet Morning"
                    in 18..23, in 0..4 -> "Evening"
                    else -> ""
                }
                _draft.value = _draft.value.copy(
                    locationName = settings.defaultCity,
                    circumstances = autoCircumstance,
                )
                if (settings.autoFetchWeather && settings.defaultLatitude != null && settings.defaultLongitude != null) {
                    val weather = WeatherContextService.fetchCurrentWeatherSummary(
                        latitude = settings.defaultLatitude,
                        longitude = settings.defaultLongitude,
                        useCelsius = settings.useCelsius,
                    )
                    if (weather != null) {
                        _draft.value = _draft.value.copy(weatherSummary = weather)
                    }
                }
            }
        }
    }

    fun openField(field: EditorField) {
        _activeField.value = field
    }

    fun closeField() {
        _activeField.value = null
    }

    fun submitField(raw: String) {
        val field = _activeField.value ?: return
        _activeField.value = null
        val trimmed = raw.trim()
        when (field) {
            EditorField.TITLE -> _draft.value = _draft.value.copy(title = trimmed)
            EditorField.BODY -> _draft.value = _draft.value.copy(body = raw.trimEnd())
            EditorField.LOCATION -> _draft.value = _draft.value.copy(locationName = trimmed)
            EditorField.WEATHER -> _draft.value = _draft.value.copy(weatherSummary = trimmed)
            EditorField.DATE_ISO -> {
                val cal = Calendar.getInstance().apply { timeInMillis = _draft.value.createdAtEpochMs }
                val parsed = JournalImportParser.parseDateIsoToEpoch(
                    dateIso = trimmed,
                    fallbackHour = cal.get(Calendar.HOUR_OF_DAY),
                    fallbackMinute = cal.get(Calendar.MINUTE),
                )
                if (parsed != null) {
                    _draft.value = _draft.value.copy(createdAtEpochMs = parsed)
                    _statusNote.value = "Date updated"
                } else {
                    _statusNote.value = "Use YYYY-MM-DD format (e.g. 2024-07-14)"
                }
            }
            EditorField.TAGS -> {
                val parsed = trimmed.split(',').map { it.trim().trimStart('#') }.filter { it.isNotBlank() }
                _draft.value = _draft.value.copy(tags = parsed)
            }
        }
    }

    fun selectMood(mood: JournalMood) {
        _draft.value = _draft.value.copy(
            mood = if (_draft.value.mood == mood) JournalMood.NONE else mood
        )
    }

    fun toggleCircumstance(label: String) {
        val current = _draft.value.circumstances
            .split(',')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toMutableList()
        if (label in current) {
            current.remove(label)
        } else {
            current.add(label)
        }
        _draft.value = _draft.value.copy(circumstances = current.joinToString(", "))
    }

    fun refreshWeather() {
        viewModelScope.launch {
            val settings = repository.getSettings()
            if (settings.defaultLatitude == null || settings.defaultLongitude == null) {
                _statusNote.value = "Set your default city in Settings to auto-fetch weather."
                return@launch
            }
            _statusNote.value = "Fetching weather..."
            val w = WeatherContextService.fetchCurrentWeatherSummary(
                settings.defaultLatitude,
                settings.defaultLongitude,
                settings.useCelsius,
            )
            if (w != null) {
                _draft.value = _draft.value.copy(
                    weatherSummary = w,
                    locationName = _draft.value.locationName.ifBlank { settings.defaultCity },
                )
                _statusNote.value = "Captured: $w"
            } else {
                _statusNote.value = "Weather unavailable offline."
            }
        }
    }

    fun openAlbumPicker() {
        _showAlbumPicker.value = true
        viewModelScope.launch {
            val images = withContext(Dispatchers.IO) {
                runCatching { media.loadImages(limit = 60).items }.getOrDefault(emptyList())
            }
            _albumImages.value = images
        }
    }

    fun closeAlbumPicker() {
        _showAlbumPicker.value = false
    }

    fun attachAlbumPhoto(item: LightMedia.Item.Image) {
        viewModelScope.launch {
            _showAlbumPicker.value = false
            _statusNote.value = "Attaching ${item.name}..."
            val savedName = media.readItem(item) { input ->
                val ext = item.name.substringAfterLast('.', "jpg")
                repository.copyPhotoStream(input, ext)
            }
            if (savedName != null) {
                _draft.value = _draft.value.copy(photoFiles = _draft.value.photoFiles + savedName)
                _statusNote.value = "Attached photo (${_draft.value.photoFiles.size} total)"
            } else {
                _statusNote.value = "Could not read photo from album."
            }
        }
    }

    fun removePhoto(fileName: String) {
        _draft.value = _draft.value.copy(photoFiles = _draft.value.photoFiles - fileName)
    }

    fun saveEntry(onSaved: () -> Unit) {
        val d = _draft.value
        if (d.title.isBlank() && d.body.isBlank() && d.photoFiles.isEmpty()) {
            _statusNote.value = "Write a note or attach a journal photo first."
            return
        }
        viewModelScope.launch {
            val cal = Calendar.getInstance().apply { timeInMillis = d.createdAtEpochMs }
            val entry = JournalEntry(
                id = d.id,
                externalId = d.externalId,
                createdAtEpochMs = d.createdAtEpochMs,
                updatedAtEpochMs = System.currentTimeMillis(),
                year = cal.get(Calendar.YEAR),
                month = cal.get(Calendar.MONTH) + 1,
                dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
                title = d.title,
                body = d.body,
                promptUsed = d.promptUsed,
                mood = d.mood,
                tags = d.tags,
                locationName = d.locationName,
                weatherSummary = d.weatherSummary,
                circumstances = d.circumstances,
                photoFiles = d.photoFiles,
                starred = d.starred,
                sourceApp = d.sourceApp,
            )
            repository.saveEntry(entry)
            onSaved()
        }
    }
}

class EntryEditorScreen(
    private val sealedActivity: SealedLightActivity,
    private val entryId: Long? = null,
    private val initialPrompt: String? = null,
) : LightScreen<Unit, EntryEditorViewModel>(sealedActivity) {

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

    override val viewModelClass: Class<EntryEditorViewModel>
        get() = EntryEditorViewModel::class.java

    override fun createViewModel(): EntryEditorViewModel {
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        ReminderAlarmController.stopAlarm()
        return EntryEditorViewModel(
            repository = repository,
            media = lightContext.media,
            entryId = entryId,
            initialPrompt = initialPrompt,
        )
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val draft by viewModel.draft.collectAsState()
        val activeField by viewModel.activeField.collectAsState()
        val statusNote by viewModel.statusNote.collectAsState()
        val showAlbumPicker by viewModel.showAlbumPicker.collectAsState()
        val albumImages by viewModel.albumImages.collectAsState()

        val textFieldState = rememberTextFieldState("")
        val keyboardOptionsFlow = rememberKeyboardOptions()
        val dateIso = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(draft.createdAtEpochMs)
        val prettyDate = SimpleDateFormat("EEE, MMM d, yyyy • h:mm a", Locale.US).format(draft.createdAtEpochMs)

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val sidePad = 1.5f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .swipeToBack {
                        when {
                            showAlbumPicker -> viewModel.closeAlbumPicker()
                            activeField != null -> viewModel.closeField()
                            else -> goBack()
                        }
                    },
            ) {
                val currentField = activeField
                if (currentField == EditorField.BODY) {
                    JournalNotesComposer(
                        title = "Entry",
                        state = textFieldState,
                        keyboardOptionsFlow = keyboardOptionsFlow,
                        vibrator = sealedActivity.vibrator,
                        promptHint = draft.promptUsed,
                        placeholder = "Start writing your journal entry\u2026",
                        onSave = { text -> viewModel.submitField(text) },
                        onBack = { viewModel.closeField() },
                        editorKey = "journal-body-${draft.id}",
                    )
                } else if (currentField != null) {
                    val (title, placeholder, caps) = when (currentField) {
                        EditorField.TITLE -> Triple("Entry Title", "Optional headline\u2026", true)
                        EditorField.LOCATION -> Triple("Location", "City or place\u2026", true)
                        EditorField.WEATHER -> Triple("Weather", "e.g. 68\u00B0F, Clear", false)
                        EditorField.DATE_ISO -> Triple("Date", "YYYY-MM-DD", false)
                        EditorField.TAGS -> Triple("Tags", "gratitude, family, work", false)
                        EditorField.BODY -> Triple("", "", false)
                    }
                    JournalCenteredInputComposer(
                        title = title,
                        state = textFieldState,
                        keyboardOptionsFlow = keyboardOptionsFlow,
                        vibrator = sealedActivity.vibrator,
                        submitLabel = "Save",
                        placeholder = placeholder,
                        initialCaps = caps && textFieldState.text.isEmpty(),
                        onSubmit = { text -> viewModel.submitField(text) },
                        onBack = { viewModel.closeField() },
                        editorKey = "journal-field-${currentField.name}",
                    )
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        LightTopBar(
                            leftButton = LightBarButton.LightIcon(
                                icon = LightIcons.BACK,
                                onClick = { goBack() },
                            ),
                            center = LightTopBarCenter.Text(if (entryId == null) "New Entry" else "Edit Entry"),
                            rightButton = LightBarButton.Text(
                                text = "Save",
                                onClick = { viewModel.saveEntry { goBack() } },
                            ),
                            modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
                        )

                        LightScrollView(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(start = sidePad),
                        ) {
                            Spacer(modifier = Modifier.height(4.dp))

                            statusNote?.let { note ->
                                LightText(
                                    text = note,
                                    variant = LightTextVariant.Detail,
                                    modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                                )
                            }

                            if (draft.promptUsed.isNotBlank()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad, bottom = 8.dp)
                                        .border(1.dp, content.copy(alpha = 0.35f), RoundedCornerShape(5.dp))
                                        .padding(8.dp),
                                ) {
                                    LightText(text = "PROMPT", variant = LightTextVariant.Detail, lighten = true)
                                    LightText(text = draft.promptUsed, variant = LightTextVariant.Detail)
                                }
                            }

                            // Title
                            Box(modifier = Modifier.padding(end = sidePad)) {
                                LightTextField(
                                    label = "Title",
                                    value = draft.title,
                                    placeholder = "Optional headline...",
                                    onClick = {
                                        textFieldState.setTextAndPlaceCursorAtEnd(draft.title)
                                        viewModel.openField(EditorField.TITLE)
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            // Body
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad)
                                    .border(1.dp, content.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
                                    .lightClickable {
                                        textFieldState.setTextAndPlaceCursorAtEnd(draft.body)
                                        viewModel.openField(EditorField.BODY)
                                    }
                                    .padding(10.dp),
                            ) {
                                LightText(text = "ENTRY", variant = LightTextVariant.Detail, lighten = true)
                                Spacer(modifier = Modifier.height(4.dp))
                                LightText(
                                    text = draft.body.ifBlank { "Tap here to write..." },
                                    variant = LightTextVariant.Paragraph,
                                    lighten = draft.body.isBlank(),
                                )
                            }

                            // Mood Picker
                            Spacer(modifier = Modifier.height(14.dp))
                            LightText(text = "MOOD", variant = LightTextVariant.Detail, lighten = true)
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(end = sidePad),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                JournalMood.entries.filter { it != JournalMood.NONE }.forEach { m ->
                                    val selected = draft.mood == m
                                    SelectableChip(m.label, selected) { viewModel.selectMood(m) }
                                }
                            }

                            // Background Context: Date, Location, Weather
                            Spacer(modifier = Modifier.height(14.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                LightText(text = "CONTEXT & WEATHER", variant = LightTextVariant.Detail, lighten = true)
                                Box(
                                    modifier = Modifier
                                        .lightClickable { viewModel.refreshWeather() }
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    LightText(text = "Refresh Weather", variant = LightTextVariant.Detail)
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))

                            ContextRow("Date", prettyDate) {
                                textFieldState.setTextAndPlaceCursorAtEnd(dateIso)
                                viewModel.openField(EditorField.DATE_ISO)
                            }
                            ContextRow("Location", draft.locationName.ifBlank { "Tap to add location" }) {
                                textFieldState.setTextAndPlaceCursorAtEnd(draft.locationName)
                                viewModel.openField(EditorField.LOCATION)
                            }
                            ContextRow("Weather", draft.weatherSummary.ifBlank { "Tap to add weather" }) {
                                textFieldState.setTextAndPlaceCursorAtEnd(draft.weatherSummary)
                                viewModel.openField(EditorField.WEATHER)
                            }
                            ContextRow(
                                "Tags",
                                if (draft.tags.isEmpty()) "Tap to add tags" else draft.tags.joinToString(", ") { "#$it" },
                            ) {
                                textFieldState.setTextAndPlaceCursorAtEnd(draft.tags.joinToString(", "))
                                viewModel.openField(EditorField.TAGS)
                            }

                            // Surrounding Circumstances
                            Spacer(modifier = Modifier.height(14.dp))
                            LightText(text = "SURROUNDING CIRCUMSTANCES", variant = LightTextVariant.Detail, lighten = true)
                            Spacer(modifier = Modifier.height(6.dp))
                            val activeCircs = draft.circumstances.split(',').map { it.trim() }.toSet()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(end = sidePad),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                CIRCUMSTANCE_PRESETS.forEach { preset ->
                                    SelectableChip(preset, preset in activeCircs) {
                                        viewModel.toggleCircumstance(preset)
                                    }
                                }
                            }

                            // Photos (Physical Journal Pages & Memories)
                            Spacer(modifier = Modifier.height(14.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                LightText(
                                    text = "PHOTOS (${draft.photoFiles.size})",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                )
                                Box(
                                    modifier = Modifier
                                        .border(1.dp, content.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                        .lightClickable { viewModel.openAlbumPicker() }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    LightText(text = "+ From Album", variant = LightTextVariant.Detail)
                                }
                            }

                            if (draft.photoFiles.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(6.dp))
                                draft.photoFiles.forEachIndexed { idx, fileName ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = sidePad, top = 4.dp, bottom = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        LightText(
                                            text = "Page / Photo ${idx + 1}",
                                            variant = LightTextVariant.Detail,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Box(
                                            modifier = Modifier
                                                .lightClickable { viewModel.removePhoto(fileName) }
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        ) {
                                            LightText(text = "Remove", variant = LightTextVariant.Detail, lighten = true)
                                        }
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(18.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad)
                                    .background(content, RoundedCornerShape(6.dp))
                                    .lightClickable { viewModel.saveEntry { goBack() } }
                                    .padding(vertical = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "Save Entry",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = bg,
                                )
                            }
                            Spacer(modifier = Modifier.height(22.dp))
                        }
                    }

                    // Phone Photo Album Picker Overlay
                    if (showAlbumPicker) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(bg.copy(alpha = 0.97f))
                                .padding(14.dp),
                        ) {
                            Column(modifier = Modifier.fillMaxSize()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    LightText(text = "Attach from Phone Album", variant = LightTextVariant.Subheading)
                                    Box(
                                        modifier = Modifier
                                            .border(1.dp, content.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                            .lightClickable { viewModel.closeAlbumPicker() }
                                            .padding(horizontal = 9.dp, vertical = 4.dp),
                                    ) {
                                        LightText(text = "Close", variant = LightTextVariant.Detail)
                                    }
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                if (albumImages.isEmpty()) {
                                    LightText(
                                        text = "No photos found in album (or permission needed). You can also upload physical journal photos over Wi-Fi from the Import screen.",
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                    )
                                } else {
                                    LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                        albumImages.forEach { img ->
                                            val kb = (img.sizeBytes / 1024L).coerceAtLeast(1L)
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .lightClickable { viewModel.attachAlbumPhoto(img) }
                                                    .padding(vertical = 8.dp),
                                            ) {
                                                LightText(text = img.name, variant = LightTextVariant.Paragraph)
                                                LightText(
                                                    text = "${kb} KB • Tap to attach",
                                                    variant = LightTextVariant.Detail,
                                                    lighten = true,
                                                )
                                            }
                                            HorizontalDivider(thickness = 0.5.dp, color = content.copy(alpha = 0.16f))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextRow(
    label: String,
    value: String,
    onClick: () -> Unit,
) {
    val sidePad = 1.5f.gridUnitsAsDp()
    val content = LightThemeTokens.colors.content
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(end = sidePad)
            .lightClickable(onClick = onClick)
            .padding(vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LightText(
                text = label,
                variant = LightTextVariant.Detail,
                lighten = true,
                modifier = Modifier.width(78.dp),
            )
            LightText(
                text = value,
                variant = LightTextVariant.Detail,
                modifier = Modifier.weight(1f),
            )
        }
    }
    HorizontalDivider(
        thickness = 0.5.dp,
        color = content.copy(alpha = 0.14f),
        modifier = Modifier.padding(end = sidePad),
    )
}

@Composable
internal fun SelectableChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val content = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background
    Box(
        modifier = Modifier
            .background(if (selected) content else bg, RoundedCornerShape(5.dp))
            .border(
                width = 1.dp,
                color = content.copy(alpha = if (selected) 1f else 0.45f),
                shape = RoundedCornerShape(5.dp),
            )
            .lightClickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) bg else content,
        )
    }
}
