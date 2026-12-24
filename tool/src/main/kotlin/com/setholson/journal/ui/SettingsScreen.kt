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
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.ReminderAlarmController
import com.setholson.journal.data.TranscriptionResult
import com.setholson.journal.data.TranscriptionService
import com.setholson.journal.data.WeatherContextService
import com.setholson.journal.model.CitySearchResult
import com.setholson.journal.model.JournalSettings
import com.setholson.journal.model.JournalStats
import com.setholson.journal.model.TranscriptionProvider
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class SettingsEditorMode {
    CITY_SEARCH,
    API_KEY,
}

class SettingsViewModel(
    private val repository: JournalRepository,
) : LightViewModel<Unit>() {

    private val _settings = MutableStateFlow(JournalSettings())
    val settings: StateFlow<JournalSettings> = _settings.asStateFlow()

    private val _stats = MutableStateFlow(JournalStats())
    val stats: StateFlow<JournalStats> = _stats.asStateFlow()

    private val _editorMode = MutableStateFlow<SettingsEditorMode?>(null)
    val editorMode: StateFlow<SettingsEditorMode?> = _editorMode.asStateFlow()

    private val _cityResults = MutableStateFlow<List<CitySearchResult>>(emptyList())
    val cityResults: StateFlow<List<CitySearchResult>> = _cityResults.asStateFlow()

    private val _cityStatus = MutableStateFlow<String?>(null)
    val cityStatus: StateFlow<String?> = _cityStatus.asStateFlow()

    private val _transcriptionStatus = MutableStateFlow<String?>(null)
    val transcriptionStatus: StateFlow<String?> = _transcriptionStatus.asStateFlow()

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        viewModelScope.launch {
            _settings.value = repository.getSettings()
            _stats.value = repository.getStats()
        }
    }

    private fun update(transform: (JournalSettings) -> JournalSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        viewModelScope.launch { repository.saveSettings(next) }
    }

    fun openEditor(mode: SettingsEditorMode) {
        _editorMode.value = mode
    }

    fun closeEditor() {
        _editorMode.value = null
    }

    fun searchCity(query: String) {
        _editorMode.value = null
        val trimmed = query.trim()
        if (trimmed.length < 2) return
        viewModelScope.launch {
            _cityStatus.value = "Searching…"
            val found = WeatherContextService.searchCities(trimmed)
            _cityResults.value = found
            _cityStatus.value = if (found.isEmpty()) "No matches." else null
        }
    }

    fun selectCity(city: CitySearchResult) {
        _cityResults.value = emptyList()
        _cityStatus.value = null
        update {
            it.copy(
                defaultCity = city.displayName,
                defaultLatitude = city.latitude,
                defaultLongitude = city.longitude,
            )
        }
    }

    fun saveApiKey(rawKey: String) {
        _editorMode.value = null
        val cleaned = rawKey.trim()
        update { it.copy(transcriptionApiKey = cleaned) }
        _transcriptionStatus.value = if (cleaned.isEmpty()) "Key cleared" else "Key saved"
    }

    fun toggleTranscriptionProvider() {
        val current = TranscriptionProvider.fromId(_settings.value.transcriptionProvider)
        val next = if (current == TranscriptionProvider.GEMINI) TranscriptionProvider.OPENAI else TranscriptionProvider.GEMINI
        update { it.copy(transcriptionProvider = next.id) }
        _transcriptionStatus.value = null
    }

    fun clearApiKey() {
        update { it.copy(transcriptionApiKey = "") }
        _transcriptionStatus.value = "Key cleared"
    }

    fun testTranscriptionKey() {
        val s = _settings.value
        val provider = TranscriptionProvider.fromId(s.transcriptionProvider)
        viewModelScope.launch {
            _transcriptionStatus.value = "Testing ${provider.label}…"
            when (val res = TranscriptionService.testConnection(provider, s.transcriptionApiKey)) {
                is TranscriptionResult.Success -> _transcriptionStatus.value = "${provider.label} ready"
                is TranscriptionResult.Error -> _transcriptionStatus.value = res.message
            }
        }
    }

    fun toggleUnits() {
        update { it.copy(useCelsius = !it.useCelsius) }
    }

    fun toggleAutoWeather() {
        update { it.copy(autoFetchWeather = !it.autoFetchWeather) }
    }

    fun toggleShowStatsOnHome() {
        update { it.copy(showStatsOnHome = !it.showStatsOnHome) }
    }

    fun toggleWeeklySummaryEnabled() {
        update { it.copy(weeklySummaryEnabled = !it.weeklySummaryEnabled) }
    }

    fun toggleWeeklySummaryAiEnabled() {
        update { it.copy(weeklySummaryAiEnabled = !it.weeklySummaryAiEnabled) }
    }

    fun toggleAutoTagEntries() {
        update { it.copy(autoTagEntries = !it.autoTagEntries) }
    }

    fun toggleWheelCursorEnabled() {
        update { it.copy(wheelCursorEnabled = !it.wheelCursorEnabled) }
    }

    fun toggleTheme() {
        if (LightThemeController.isDarkTheme) {
            LightThemeController.setLightTheme()
        } else {
            LightThemeController.setDarkTheme()
        }
    }
}

class SettingsScreen(
    private val sealedActivity: SealedLightActivity,
) : LightScreen<Unit, SettingsViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)

    private val isForegroundFlow = MutableStateFlow(true)

    override val viewModelClass: Class<SettingsViewModel>
        get() = SettingsViewModel::class.java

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

    override fun createViewModel(): SettingsViewModel {
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        return SettingsViewModel(repository)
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
        val settings by viewModel.settings.collectAsState()
        val stats by viewModel.stats.collectAsState()
        val editorMode by viewModel.editorMode.collectAsState()
        val cityResults by viewModel.cityResults.collectAsState()
        val cityStatus by viewModel.cityStatus.collectAsState()
        val transcriptionStatus by viewModel.transcriptionStatus.collectAsState()
        val isForeground by isForegroundFlow.collectAsState()
        val isDark = LightThemeController.isDarkTheme

        val textFieldState = rememberTextFieldState("")
        val keyboardOptionsFlow = rememberKeyboardOptions()

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val sidePad = 1.5f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .then(if (editorMode == null) Modifier.swipeToBack { goBack() } else Modifier),
            ) {
                when (editorMode) {
                    SettingsEditorMode.CITY_SEARCH -> {
                        JournalCenteredInputComposer(
                            title = "Default City",
                            state = textFieldState,
                            keyboardOptionsFlow = keyboardOptionsFlow,
                            vibrator = sealedActivity.vibrator,
                            submitLabel = "Search",
                            placeholder = "City name",
                            initialCaps = true,
                            onSubmit = { text -> viewModel.searchCity(text) },
                            onBack = { viewModel.closeEditor() },
                            editorKey = "settings-city",
                            isForeground = isForeground,
                        )
                    }
                    SettingsEditorMode.API_KEY -> {
                        JournalCenteredInputComposer(
                            title = "API Key",
                            state = textFieldState,
                            keyboardOptionsFlow = keyboardOptionsFlow,
                            vibrator = sealedActivity.vibrator,
                            submitLabel = "Save",
                            placeholder = "Paste or type API key",
                            initialCaps = false,
                            onSubmit = { text -> viewModel.saveApiKey(text) },
                            onBack = { viewModel.closeEditor() },
                            editorKey = "settings-apikey",
                            isForeground = isForeground,
                        )
                    }
                    null -> {
                        Column(modifier = Modifier.fillMaxSize()) {
                            LightTopBar(
                                leftButton = LightBarButton.LightIcon(
                                    icon = LightIcons.BACK,
                                    onClick = { goBack() },
                                ),
                                center = LightTopBarCenter.Text("Settings"),
                                modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
                            )

                            LightScrollView(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(start = sidePad),
                            ) {
                                Spacer(modifier = Modifier.height(6.dp))

                                LightText(
                                    text = "CONTEXT",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, bottom = 4.dp),
                                )

                                SettingsActionRow(
                                    title = "Default City",
                                    subtitle = settings.defaultCity.ifBlank { "Not set" },
                                    badge = "Set",
                                    onClick = {
                                        textFieldState.setTextAndPlaceCursorAtEnd("")
                                        viewModel.openEditor(SettingsEditorMode.CITY_SEARCH)
                                    },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                cityStatus?.let { msg ->
                                    LightText(
                                        text = msg,
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad, top = 2.dp, bottom = 4.dp),
                                    )
                                }

                                cityResults.forEach { city ->
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = sidePad)
                                            .lightClickable { viewModel.selectCity(city) }
                                            .padding(vertical = 8.dp),
                                    ) {
                                        LightText(text = city.displayName, variant = LightTextVariant.Paragraph)
                                    }
                                    HorizontalDivider(
                                        thickness = 0.5.dp,
                                        color = content.copy(alpha = 0.16f),
                                        modifier = Modifier.padding(end = sidePad),
                                    )
                                }

                                SettingsActionRow(
                                    title = "Auto Weather",
                                    subtitle = "Stamp on new entries",
                                    badge = if (settings.autoFetchWeather) "ON" else "OFF",
                                    onClick = { viewModel.toggleAutoWeather() },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                SettingsActionRow(
                                    title = "Temperature",
                                    subtitle = if (settings.useCelsius) "Celsius" else "Fahrenheit",
                                    badge = if (settings.useCelsius) "°C" else "°F",
                                    onClick = { viewModel.toggleUnits() },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                Spacer(modifier = Modifier.height(14.dp))
                                LightText(
                                    text = "TRANSCRIPTION",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, bottom = 4.dp),
                                )

                                val provider = TranscriptionProvider.fromId(settings.transcriptionProvider)
                                SettingsActionRow(
                                    title = "Provider",
                                    subtitle = "Voice memos & notebook photos",
                                    badge = provider.label,
                                    onClick = { viewModel.toggleTranscriptionProvider() },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                SettingsActionRow(
                                    title = "API Key",
                                    subtitle = TranscriptionService.maskApiKey(settings.transcriptionApiKey),
                                    badge = if (TranscriptionService.isConfigured(settings)) "Edit" else "Set",
                                    onClick = {
                                        textFieldState.setTextAndPlaceCursorAtEnd(settings.transcriptionApiKey)
                                        viewModel.openEditor(SettingsEditorMode.API_KEY)
                                    },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad, top = 4.dp, bottom = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SettingsMiniButton("Paste via Wi-Fi", Modifier.weight(1.2f)) {
                                        navigateTo(screenFactory = { act -> ImportExportScreen(act) })
                                    }
                                    if (TranscriptionService.isConfigured(settings)) {
                                        SettingsMiniButton("Test", Modifier.weight(0.7f)) {
                                            viewModel.testTranscriptionKey()
                                        }
                                        SettingsMiniButton("Clear", Modifier.weight(0.7f)) {
                                            viewModel.clearApiKey()
                                        }
                                    }
                                }

                                transcriptionStatus?.let { msg ->
                                    LightText(
                                        text = msg,
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad, top = 2.dp, bottom = 4.dp),
                                    )
                                }

                                SettingsActionRow(
                                    title = "AI Weekly Reflection",
                                    subtitle = if (TranscriptionService.isConfigured(settings)) {
                                        "Optional narrative in Weekly Recap"
                                    } else {
                                        "Uses API key above · on-device when off"
                                    },
                                    badge = if (settings.weeklySummaryAiEnabled) "ON" else "OFF",
                                    onClick = { viewModel.toggleWeeklySummaryAiEnabled() },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                Spacer(modifier = Modifier.height(14.dp))
                                LightText(
                                    text = "GENERAL",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, bottom = 4.dp),
                                )

                                SettingsActionRow(
                                    title = "Reminders",
                                    subtitle = buildString {
                                        val j = if (settings.journalReminderEnabled) {
                                            "Journal ${formatTime12h(settings.journalReminderHour, settings.journalReminderMinute)}"
                                        } else {
                                            "Journal off"
                                        }
                                        val m = if (settings.meditationReminderEnabled) {
                                            "Meditate ${formatTime12h(settings.meditationReminderHour, settings.meditationReminderMinute)}"
                                        } else {
                                            "Meditate off"
                                        }
                                        append("$j · $m")
                                    },
                                    badge = "Edit",
                                    onClick = {
                                        navigateTo(screenFactory = { act -> WellnessScreen(act, initialTab = WellnessTab.REMINDERS) })
                                    },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                SettingsActionRow(
                                    title = "Import & Backup",
                                    subtitle = "Wi-Fi import, Day One, photos & backups",
                                    badge = "Open",
                                    onClick = {
                                        navigateTo(screenFactory = { act -> ImportExportScreen(act) })
                                    },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                SettingsActionRow(
                                    title = "Home Stats",
                                    subtitle = "Show entry count & streak on Home",
                                    badge = if (settings.showStatsOnHome) "ON" else "OFF",
                                    onClick = { viewModel.toggleShowStatsOnHome() },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                SettingsActionRow(
                                    title = "Weekly Recap",
                                    subtitle = "On-device weekly summary on Home",
                                    badge = if (settings.weeklySummaryEnabled) "ON" else "OFF",
                                    onClick = { viewModel.toggleWeeklySummaryEnabled() },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                SettingsActionRow(
                                    title = "Auto-Tag Entries",
                                    subtitle = "Auto-select matching tags from what you write",
                                    badge = if (settings.autoTagEntries) "ON" else "OFF",
                                    onClick = { viewModel.toggleAutoTagEntries() },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                SettingsActionRow(
                                    title = "Wheel Cursor Editing",
                                    subtitle = if (settings.wheelCursorEnabled) {
                                        "Turn wheel to move cursor between letters while typing"
                                    } else {
                                        "Off — wheel controls screen brightness while typing"
                                    },
                                    badge = if (settings.wheelCursorEnabled) "ON" else "OFF",
                                    onClick = { viewModel.toggleWheelCursorEnabled() },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                SettingsActionRow(
                                    title = "Theme",
                                    subtitle = if (isDark) "Dark" else "Light",
                                    badge = if (isDark) "Dark" else "Light",
                                    onClick = { viewModel.toggleTheme() },
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                Spacer(modifier = Modifier.height(14.dp))
                                LightText(
                                    text = "STATS",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, bottom = 4.dp),
                                )

                                LightText(
                                    text = "${stats.totalEntries} entries · ${stats.entriesWithAudio} voice · ${stats.entriesWithPhotos} photos\n" +
                                        "Streak: ${stats.currentStreakDays}d (best ${stats.longestStreakDays}d) · ${stats.totalMeditationMinutes}m calm",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, bottom = 22.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsMiniButton(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val content = LightThemeTokens.colors.content
    Box(
        modifier = modifier
            .border(1.dp, content.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
            .lightClickable(onClick = onClick)
            .padding(vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label, fontSize = 11.sp, color = content)
    }
}

@Composable
private fun SettingsActionRow(
    title: String,
    subtitle: String,
    badge: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    Row(
        modifier = modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            LightText(text = title, variant = LightTextVariant.Paragraph)
            LightText(text = subtitle, variant = LightTextVariant.Detail, lighten = true)
        }
        Box(
            modifier = Modifier
                .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                .padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            Text(
                text = badge,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = content,
            )
        }
    }
}
