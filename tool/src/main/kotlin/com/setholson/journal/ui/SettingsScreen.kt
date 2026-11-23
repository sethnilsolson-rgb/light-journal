package com.setholson.journal.ui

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
import com.setholson.journal.data.WeatherContextService
import com.setholson.journal.db.JournalDatabase
import com.setholson.journal.model.CitySearchResult
import com.setholson.journal.model.JournalSettings
import com.setholson.journal.model.JournalStats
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

class SettingsViewModel(
    private val repository: JournalRepository,
) : LightViewModel<Unit>() {

    private val _settings = MutableStateFlow(JournalSettings())
    val settings: StateFlow<JournalSettings> = _settings.asStateFlow()

    private val _stats = MutableStateFlow(JournalStats())
    val stats: StateFlow<JournalStats> = _stats.asStateFlow()

    private val _isSearchingCity = MutableStateFlow(false)
    val isSearchingCity: StateFlow<Boolean> = _isSearchingCity.asStateFlow()

    private val _cityResults = MutableStateFlow<List<CitySearchResult>>(emptyList())
    val cityResults: StateFlow<List<CitySearchResult>> = _cityResults.asStateFlow()

    private val _cityStatus = MutableStateFlow<String?>(null)
    val cityStatus: StateFlow<String?> = _cityStatus.asStateFlow()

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

    fun openCitySearch() {
        _isSearchingCity.value = true
    }

    fun closeCitySearch() {
        _isSearchingCity.value = false
    }

    fun searchCity(query: String) {
        _isSearchingCity.value = false
        val trimmed = query.trim()
        if (trimmed.length < 2) return
        viewModelScope.launch {
            _cityStatus.value = "Searching \"$trimmed\"..."
            val found = WeatherContextService.searchCities(trimmed)
            _cityResults.value = found
            _cityStatus.value = if (found.isEmpty()) "No matching cities found (check Wi-Fi)." else "Tap your city below:"
        }
    }

    fun selectCity(city: CitySearchResult) {
        _cityResults.value = emptyList()
        _cityStatus.value = "Default location set to ${city.displayName}"
        update {
            it.copy(
                defaultCity = city.displayName,
                defaultLatitude = city.latitude,
                defaultLongitude = city.longitude,
            )
        }
    }

    fun toggleUnits() {
        update { it.copy(useCelsius = !it.useCelsius) }
    }

    fun toggleAutoWeather() {
        update { it.copy(autoFetchWeather = !it.autoFetchWeather) }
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

    override val viewModelClass: Class<SettingsViewModel>
        get() = SettingsViewModel::class.java

    override fun createViewModel(): SettingsViewModel {
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        return SettingsViewModel(repository)
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val settings by viewModel.settings.collectAsState()
        val stats by viewModel.stats.collectAsState()
        val isSearchingCity by viewModel.isSearchingCity.collectAsState()
        val cityResults by viewModel.cityResults.collectAsState()
        val cityStatus by viewModel.cityStatus.collectAsState()
        val isDark = LightThemeController.isDarkTheme

        val textFieldState = rememberTextFieldState(settings.defaultCity)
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
                        if (isSearchingCity) viewModel.closeCitySearch() else goBack()
                    },
            ) {
                if (isSearchingCity) {
                    JournalCenteredInputComposer(
                        title = "Default City",
                        state = textFieldState,
                        keyboardOptionsFlow = keyboardOptionsFlow,
                        vibrator = sealedActivity.vibrator,
                        submitLabel = "Search",
                        placeholder = "City name (e.g. Denver)",
                        initialCaps = true,
                        onSubmit = { text -> viewModel.searchCity(text) },
                        onBack = { viewModel.closeCitySearch() },
                        editorKey = "settings-city",
                    )
                } else {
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
                                text = "LOCATION & WEATHER CONTEXT",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                            )

                            SettingsActionRow(
                                title = "Default City",
                                subtitle = settings.defaultCity.ifBlank { "Tap to set city for automatic weather & location" },
                                badge = "Set",
                                onClick = {
                                    textFieldState.setTextAndPlaceCursorAtEnd("")
                                    viewModel.openCitySearch()
                                },
                                modifier = Modifier.padding(end = sidePad),
                            )

                            cityStatus?.let { msg ->
                                LightText(
                                    text = msg,
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, top = 4.dp, bottom = 4.dp),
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
                                title = "Auto-Stamp Weather on New Entry",
                                subtitle = "Captures current temperature & sky conditions when online",
                                badge = if (settings.autoFetchWeather) "ON" else "OFF",
                                onClick = { viewModel.toggleAutoWeather() },
                                modifier = Modifier.padding(end = sidePad),
                            )

                            SettingsActionRow(
                                title = "Temperature Unit",
                                subtitle = if (settings.useCelsius) "Celsius (°C)" else "Fahrenheit (°F)",
                                badge = if (settings.useCelsius) "°C" else "°F",
                                onClick = { viewModel.toggleUnits() },
                                modifier = Modifier.padding(end = sidePad),
                            )

                            Spacer(modifier = Modifier.height(16.dp))
                            LightText(
                                text = "ROUTINES & DISPLAY",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                            )

                            SettingsActionRow(
                                title = "Daily Reminders & Wellness",
                                subtitle = buildString {
                                    val j = if (settings.journalReminderEnabled) {
                                        "Journal ${formatTime12h(settings.journalReminderHour, settings.journalReminderMinute)}"
                                    } else {
                                        "Journal off"
                                    }
                                    val m = if (settings.meditationReminderEnabled) {
                                        "Meditation ${formatTime12h(settings.meditationReminderHour, settings.meditationReminderMinute)}"
                                    } else {
                                        "Meditation off"
                                    }
                                    append("$j • $m")
                                },
                                badge = "Edit",
                                onClick = {
                                    navigateTo(screenFactory = { act -> WellnessScreen(act) })
                                },
                                modifier = Modifier.padding(end = sidePad),
                            )

                            SettingsActionRow(
                                title = "Display Theme",
                                subtitle = if (isDark) "OLED Dark (Battery Saver)" else "Light Mode",
                                badge = if (isDark) "Dark" else "Light",
                                onClick = { viewModel.toggleTheme() },
                                modifier = Modifier.padding(end = sidePad),
                            )

                            Spacer(modifier = Modifier.height(16.dp))
                            LightText(
                                text = "YOUR JOURNAL STATS",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                            )

                            LightText(
                                text = "Entries: ${stats.totalEntries} • With Photos: ${stats.entriesWithPhotos}\n" +
                                    "Current Streak: ${stats.currentStreakDays} days • Longest: ${stats.longestStreakDays} days\n" +
                                    "Mindfulness Logged: ${stats.totalMeditationMinutes} minutes",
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
            .padding(vertical = 9.dp),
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
