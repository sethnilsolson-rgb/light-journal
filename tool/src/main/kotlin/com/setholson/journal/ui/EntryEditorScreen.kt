package com.setholson.journal.ui

import android.Manifest
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.AutoTagAnalyzer
import com.setholson.journal.data.JournalImportParser
import com.setholson.journal.data.JournalPrompt
import com.setholson.journal.data.JournalPrompts
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.ReminderAlarmController
import com.setholson.journal.data.TranscriptionResult
import com.setholson.journal.data.TranscriptionService
import com.setholson.journal.data.WeatherContextService
import com.setholson.journal.model.CIRCUMSTANCE_PRESETS
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.thelightphone.sdk.LightMedia
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.LightAudioException
import com.thelightphone.sdk.audio.LightAudioPlayer
import com.thelightphone.sdk.audio.LightAudioRecorder
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.shared.asKotlinResult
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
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
    val audioFiles: List<String> = emptyList(),
    val starred: Boolean = false,
    val sourceApp: String = "Light Journal",
)

class EntryEditorViewModel(
    private val repository: JournalRepository,
    private val media: LightMedia,
    audio: LightAudio,
    entryId: Long?,
    initialPrompt: String?,
    private val startWithVoiceRecorder: Boolean,
) : LightViewModel<Unit>() {

    private val _draft = MutableStateFlow(EntryDraft(promptUsed = initialPrompt.orEmpty()))
    val draft: StateFlow<EntryDraft> = _draft.asStateFlow()

    private val _activeField = MutableStateFlow<EditorField?>(null)
    val activeField: StateFlow<EditorField?> = _activeField.asStateFlow()

    private val _statusNote = MutableStateFlow<String?>(null)
    val statusNote: StateFlow<String?> = _statusNote.asStateFlow()

    private val _needsTranscriptionKey = MutableStateFlow(false)
    val needsTranscriptionKey: StateFlow<Boolean> = _needsTranscriptionKey.asStateFlow()

    private val _transcribingItem = MutableStateFlow<String?>(null)
    val transcribingItem: StateFlow<String?> = _transcribingItem.asStateFlow()

    private val _showAlbumPicker = MutableStateFlow(false)
    val showAlbumPicker: StateFlow<Boolean> = _showAlbumPicker.asStateFlow()

    private val _albumImages = MutableStateFlow<List<LightMedia.Item.Image>>(emptyList())
    val albumImages: StateFlow<List<LightMedia.Item.Image>> = _albumImages.asStateFlow()

    private val _albumNeedsPermission = MutableStateFlow(false)
    val albumNeedsPermission: StateFlow<Boolean> = _albumNeedsPermission.asStateFlow()

    private val _albumLoading = MutableStateFlow(false)
    val albumLoading: StateFlow<Boolean> = _albumLoading.asStateFlow()

    suspend fun decodeAlbumThumbnail(item: LightMedia.Item.Image): ImageBitmap? =
        runCatching { media.decodeImage(item) }.getOrNull()

    private val _customTags = MutableStateFlow<List<String>>(emptyList())
    val customTags: StateFlow<List<String>> = _customTags.asStateFlow()

    private val _autoTagEnabled = MutableStateFlow(true)
    val autoTagEnabled: StateFlow<Boolean> = _autoTagEnabled.asStateFlow()

    private val _autoAppliedTags = MutableStateFlow<Set<String>>(emptySet())
    val autoAppliedTags: StateFlow<Set<String>> = _autoAppliedTags.asStateFlow()

    private val dismissedAutoTags = mutableSetOf<String>()
    private var lastPrompt: JournalPrompt? = null

    // Voice Recorder Overlay state
    private val _showVoiceRecorder = MutableStateFlow(startWithVoiceRecorder)
    val showVoiceRecorder: StateFlow<Boolean> = _showVoiceRecorder.asStateFlow()

    private val _recorderPhase = MutableStateFlow(VoiceRecorderPhase.PERMISSION_REQUIRED)
    val recorderPhase: StateFlow<VoiceRecorderPhase> = _recorderPhase.asStateFlow()

    private val _recordElapsedMs = MutableStateFlow(0L)
    val recordElapsedMs: StateFlow<Long> = _recordElapsedMs.asStateFlow()

    private val _recorderError = MutableStateFlow<String?>(null)
    val recorderError: StateFlow<String?> = _recorderError.asStateFlow()

    // Shared inline audio player (used for both review & attached memo playback)
    private val recorder: LightAudioRecorder = audio.newRecorder()
    private val player: LightAudioPlayer = audio.newPlayer()

    private val _playingAudioFile = MutableStateFlow<String?>(null)
    val playingAudioFile: StateFlow<String?> = _playingAudioFile.asStateFlow()

    private val _playerIsPlaying = MutableStateFlow(false)
    val playerIsPlaying: StateFlow<Boolean> = _playerIsPlaying.asStateFlow()

    private val _playerPositionMs = MutableStateFlow(0L)
    val playerPositionMs: StateFlow<Long> = _playerPositionMs.asStateFlow()

    private val _playerDurationMs = MutableStateFlow(0L)
    val playerDurationMs: StateFlow<Long> = _playerDurationMs.asStateFlow()

    private var activeRecordingFile: File? = null
    private var recordingStartedAtMs = 0L
    private var elapsedJob: Job? = null
    private var playerJob: Job? = null

    init {
        playerJob = viewModelScope.launch {
            launch { player.positionMs.collect(_playerPositionMs::emit) }
            launch { player.durationMs.collect(_playerDurationMs::emit) }
            launch { player.isPlaying.collect(_playerIsPlaying::emit) }
        }

        viewModelScope.launch {
            val settings = repository.getSettings()
            _customTags.value = settings.customTags
            _autoTagEnabled.value = settings.autoTagEntries

            if (entryId != null) {
                repository.getEntryById(entryId)?.let { existing ->
                    val mergedTags = buildList {
                        addAll(existing.tags)
                        if (existing.mood != JournalMood.NONE &&
                            none { it.equals(existing.mood.label, ignoreCase = true) }
                        ) {
                            add(existing.mood.label)
                        }
                    }
                    _draft.value = EntryDraft(
                        id = existing.id,
                        externalId = existing.externalId,
                        createdAtEpochMs = existing.createdAtEpochMs,
                        title = existing.title,
                        body = existing.body,
                        promptUsed = existing.promptUsed,
                        mood = existing.mood,
                        tags = mergedTags,
                        locationName = existing.locationName,
                        weatherSummary = existing.weatherSummary,
                        circumstances = existing.circumstances,
                        photoFiles = existing.photoFiles,
                        audioFiles = existing.audioFiles,
                        starred = existing.starred,
                        sourceApp = existing.sourceApp,
                    )
                }
            } else {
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

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        if (_showVoiceRecorder.value) {
            viewModelScope.launch { refreshRecordPermission() }
        }
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        if (_recorderPhase.value == VoiceRecorderPhase.RECORDING) {
            stopRecording(moveToReview = true)
        }
        player.pause()
        super.onScreenHide(screen)
    }

    override fun onAppPause() {
        if (_recorderPhase.value == VoiceRecorderPhase.RECORDING) {
            stopRecording(moveToReview = true)
        }
        player.pause()
        super.onAppPause()
    }

    override fun onCleared() {
        elapsedJob?.cancel()
        playerJob?.cancel()
        if (_recorderPhase.value == VoiceRecorderPhase.RECORDING) {
            runCatching { recorder.stop() }
        }
        runCatching { recorder.release() }
        runCatching { player.release() }
        super.onCleared()
    }

    fun openField(field: EditorField) {
        _activeField.value = field
    }

    fun closeField() {
        _activeField.value = null
    }

    fun updateBodyDraft(raw: String) {
        if (_draft.value.body != raw) {
            _draft.value = _draft.value.copy(body = raw)
            applyAutoTagsIfEnabled()
        }
    }

    fun requestPrompt() {
        val cal = Calendar.getInstance()
        val p = if (lastPrompt == null) {
            JournalPrompts.promptForDate(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH),
            )
        } else {
            JournalPrompts.randomPrompt(excluding = lastPrompt)
        }
        lastPrompt = p
        _draft.value = _draft.value.copy(promptUsed = p.text)
    }

    fun nextPrompt() {
        val p = JournalPrompts.randomPrompt(excluding = lastPrompt)
        lastPrompt = p
        _draft.value = _draft.value.copy(promptUsed = p.text)
    }

    fun clearPrompt() {
        _draft.value = _draft.value.copy(promptUsed = "")
    }

    fun toggleTag(tag: String) {
        val clean = AutoTagAnalyzer.normalizeTagLabel(tag)
        if (clean.isEmpty()) return
        val lower = clean.lowercase(Locale.US)
        val current = _draft.value.tags
        val exists = current.any { it.equals(clean, ignoreCase = true) }
        if (exists) {
            val next = current.filterNot { it.equals(clean, ignoreCase = true) }
            dismissedAutoTags.add(lower)
            _autoAppliedTags.value = _autoAppliedTags.value - lower
            _draft.value = _draft.value.copy(tags = next)
        } else {
            dismissedAutoTags.remove(lower)
            _autoAppliedTags.value = _autoAppliedTags.value - lower
            _draft.value = _draft.value.copy(tags = current + clean)
        }
    }

    fun toggleAutoTagging() {
        val nextEnabled = !_autoTagEnabled.value
        _autoTagEnabled.value = nextEnabled
        if (nextEnabled) {
            applyAutoTagsIfEnabled()
        }
        viewModelScope.launch {
            val s = repository.getSettings()
            repository.saveSettings(s.copy(autoTagEntries = nextEnabled))
        }
    }

    private fun applyAutoTagsIfEnabled() {
        if (!_autoTagEnabled.value) return
        val d = _draft.value
        val detected = AutoTagAnalyzer.detectTags(
            text = "${d.title}\n${d.body}",
            customTags = _customTags.value,
        )
        val detectedLower = detected.map { it.lowercase(Locale.US) }.toSet()
        val prevAuto = _autoAppliedTags.value

        // Keep user-chosen tags + still-relevant auto tags, drop stale auto tags
        val kept = d.tags.filter { tag ->
            val lower = tag.lowercase(Locale.US)
            lower !in prevAuto || lower in detectedLower
        }.toMutableList()

        val nextAuto = mutableSetOf<String>()
        for (tag in kept) {
            val lower = tag.lowercase(Locale.US)
            if (lower in prevAuto && lower in detectedLower) nextAuto.add(lower)
        }
        for (tag in detected) {
            val lower = tag.lowercase(Locale.US)
            if (lower in dismissedAutoTags) continue
            if (kept.none { it.equals(tag, ignoreCase = true) }) {
                kept.add(tag)
                nextAuto.add(lower)
            }
        }
        _autoAppliedTags.value = nextAuto
        if (kept != d.tags) {
            _draft.value = d.copy(tags = kept)
        }
    }

    fun submitFieldValue(field: EditorField, raw: String) {
        _activeField.value = field
        submitField(raw)
    }

    fun submitField(raw: String) {
        val field = _activeField.value ?: return
        _activeField.value = null
        val trimmed = raw.trim()
        when (field) {
            EditorField.TITLE -> {
                _draft.value = _draft.value.copy(title = trimmed)
                applyAutoTagsIfEnabled()
            }
            EditorField.BODY -> {
                _draft.value = _draft.value.copy(body = raw.trimEnd())
                applyAutoTagsIfEnabled()
            }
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
                    _statusNote.value = "Use YYYY-MM-DD"
                }
            }
            EditorField.TAGS -> {
                val added = trimmed
                    .split(',')
                    .map { AutoTagAnalyzer.normalizeTagLabel(it) }
                    .filter { it.isNotBlank() }
                if (added.isNotEmpty()) {
                    val mergedEntryTags = _draft.value.tags.toMutableList()
                    val mergedCustom = _customTags.value.toMutableList()
                    for (tag in added) {
                        dismissedAutoTags.remove(tag.lowercase(Locale.US))
                        if (mergedEntryTags.none { it.equals(tag, ignoreCase = true) }) {
                            mergedEntryTags.add(tag)
                        }
                        val isPreset = AutoTagAnalyzer.PRESET_TAGS.any { it.equals(tag, ignoreCase = true) }
                        if (!isPreset && mergedCustom.none { it.equals(tag, ignoreCase = true) }) {
                            mergedCustom.add(0, tag)
                        }
                    }
                    _draft.value = _draft.value.copy(tags = mergedEntryTags)
                    _customTags.value = mergedCustom
                    viewModelScope.launch {
                        val s = repository.getSettings()
                        repository.saveSettings(s.copy(customTags = mergedCustom))
                    }
                    _statusNote.value = "Added ${added.joinToString(", ") { "#$it" }}"
                }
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
        if (label in current) current.remove(label) else current.add(label)
        _draft.value = _draft.value.copy(circumstances = current.joinToString(", "))
    }

    fun refreshWeather() {
        viewModelScope.launch {
            val settings = repository.getSettings()
            if (settings.defaultLatitude == null || settings.defaultLongitude == null) {
                _statusNote.value = "Set default city in Settings first."
                return@launch
            }
            _statusNote.value = "Fetching weather…"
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
                _statusNote.value = w
            } else {
                _statusNote.value = "Weather unavailable."
            }
        }
    }

    // ---- Voice Recorder ----

    fun openVoiceRecorder() {
        player.stop()
        _playingAudioFile.value = null
        _recorderError.value = null
        _showVoiceRecorder.value = true
        viewModelScope.launch { refreshRecordPermission() }
    }

    fun closeVoiceRecorder() {
        if (_recorderPhase.value == VoiceRecorderPhase.RECORDING) {
            elapsedJob?.cancel()
            runCatching { recorder.stop() }
        }
        player.stop()
        activeRecordingFile?.delete()
        activeRecordingFile = null
        _recordElapsedMs.value = 0L
        _showVoiceRecorder.value = false
    }

    private suspend fun refreshRecordPermission() {
        val granted = checkPermission(Manifest.permission.RECORD_AUDIO).asKotlinResult
            .map { it.permissionResult == LightServiceMethod.GetPermission.Result.Granted }
            .getOrDefault(false)
        if (_recorderPhase.value != VoiceRecorderPhase.RECORDING && _recorderPhase.value != VoiceRecorderPhase.REVIEW) {
            _recorderPhase.value = if (granted) VoiceRecorderPhase.READY else VoiceRecorderPhase.PERMISSION_REQUIRED
        }
    }

    fun startRecording() {
        if (_recorderPhase.value != VoiceRecorderPhase.READY) return
        _recorderError.value = null
        player.stop()
        _playingAudioFile.value = null
        val file = repository.newRecordingFile()
        try {
            recorder.start(file)
        } catch (e: LightAudioException) {
            file.delete()
            _recorderError.value = e.message ?: "Recording failed."
            return
        }
        activeRecordingFile = file
        recordingStartedAtMs = SystemClock.elapsedRealtime()
        _recordElapsedMs.value = 0L
        _recorderPhase.value = VoiceRecorderPhase.RECORDING
        elapsedJob?.cancel()
        elapsedJob = viewModelScope.launch {
            while (isActive && _recorderPhase.value == VoiceRecorderPhase.RECORDING) {
                val elapsed = SystemClock.elapsedRealtime() - recordingStartedAtMs
                _recordElapsedMs.value = elapsed
                val nextSecondDelay = (1000L - (elapsed % 1000L) + 20L).coerceIn(200L, 1020L)
                delay(nextSecondDelay)
            }
        }
    }

    fun stopRecording(moveToReview: Boolean = true) {
        if (_recorderPhase.value != VoiceRecorderPhase.RECORDING) return
        elapsedJob?.cancel()
        elapsedJob = null
        val duration = runCatching { recorder.stop() }.getOrDefault(0L)
        _recordElapsedMs.value = duration
        val file = activeRecordingFile?.takeIf { duration > 0L && it.exists() }
        if (file == null) {
            activeRecordingFile?.delete()
            activeRecordingFile = null
            _recorderPhase.value = VoiceRecorderPhase.READY
        } else {
            if (moveToReview) {
                player.setSource(file)
                _recorderPhase.value = VoiceRecorderPhase.REVIEW
            } else {
                _recorderPhase.value = VoiceRecorderPhase.READY
            }
        }
    }

    fun toggleReviewPlayback() {
        if (_playerIsPlaying.value) {
            player.pause()
        } else {
            if (_playerDurationMs.value > 0L && _playerPositionMs.value >= _playerDurationMs.value) {
                player.seekTo(0L)
            }
            player.play()
        }
    }

    fun discardRecording() {
        player.stop()
        activeRecordingFile?.delete()
        activeRecordingFile = null
        _recordElapsedMs.value = 0L
        _recorderPhase.value = VoiceRecorderPhase.READY
    }

    fun attachRecordedMemo(andTranscribe: Boolean) {
        val file = activeRecordingFile ?: return
        player.stop()
        val relName = file.name
        activeRecordingFile = null
        _recordElapsedMs.value = 0L
        _recorderPhase.value = VoiceRecorderPhase.READY
        _showVoiceRecorder.value = false
        _draft.value = _draft.value.copy(audioFiles = _draft.value.audioFiles + relName)
        _statusNote.value = "Voice memo attached"
        if (andTranscribe) {
            transcribeAudioFile(relName)
        }
    }

    // ---- Attached Voice Memo Playback & Transcription ----

    fun togglePlayAudio(fileName: String) {
        val file = repository.getAudioFile(fileName)
        if (!file.exists()) {
            _statusNote.value = "Audio file missing."
            return
        }
        if (_playingAudioFile.value == fileName) {
            if (_playerIsPlaying.value) {
                player.pause()
            } else {
                if (_playerDurationMs.value > 0L && _playerPositionMs.value >= _playerDurationMs.value) {
                    player.seekTo(0L)
                }
                player.play()
            }
        } else {
            player.stop()
            _playingAudioFile.value = fileName
            player.setSource(file)
            player.play()
        }
    }

    fun removeAudio(fileName: String) {
        if (_playingAudioFile.value == fileName) {
            player.stop()
            _playingAudioFile.value = null
        }
        _draft.value = _draft.value.copy(audioFiles = _draft.value.audioFiles - fileName)
    }

    fun transcribeAudioFile(fileName: String) {
        if (_transcribingItem.value != null) return
        _transcribingItem.value = fileName
        _needsTranscriptionKey.value = false
        _statusNote.value = "Transcribing voice memo…"
        viewModelScope.launch {
            val settings = repository.getSettings()
            val result = TranscriptionService.transcribeAudio(repository.getAudioFile(fileName), settings)
            _transcribingItem.value = null
            when (result) {
                is TranscriptionResult.Success -> {
                    _draft.value = _draft.value.copy(
                        body = TranscriptionService.mergeTranscriptIntoBody(_draft.value.body, result.text),
                    )
                    applyAutoTagsIfEnabled()
                    _statusNote.value = "Transcript added to entry"
                }
                is TranscriptionResult.Error -> {
                    _needsTranscriptionKey.value = result.missingKey
                    _statusNote.value = result.message
                }
            }
        }
    }

    fun transcribePhotoFile(fileName: String) {
        if (_transcribingItem.value != null) return
        _transcribingItem.value = fileName
        _needsTranscriptionKey.value = false
        _statusNote.value = "Reading journal page…"
        viewModelScope.launch {
            val settings = repository.getSettings()
            val result = TranscriptionService.transcribeImage(repository.getPhotoFile(fileName), settings)
            _transcribingItem.value = null
            when (result) {
                is TranscriptionResult.Success -> {
                    _draft.value = _draft.value.copy(
                        body = TranscriptionService.mergeTranscriptIntoBody(_draft.value.body, result.text),
                    )
                    applyAutoTagsIfEnabled()
                    _statusNote.value = "Page text added to entry"
                }
                is TranscriptionResult.Error -> {
                    _needsTranscriptionKey.value = result.missingKey
                    _statusNote.value = result.message
                }
            }
        }
    }

    // ---- Photos ----

    fun openAlbumPicker(requestPermission: () -> Unit) {
        _showAlbumPicker.value = true
        loadAlbumPhotos(requestPermissionIfMissing = requestPermission)
    }

    fun refreshAlbumIfOpen() {
        if (_showAlbumPicker.value) {
            loadAlbumPhotos(requestPermissionIfMissing = null)
        }
    }

    private fun loadAlbumPhotos(requestPermissionIfMissing: (() -> Unit)?) {
        viewModelScope.launch {
            _albumLoading.value = true
            val granted = checkPermission(Manifest.permission.READ_MEDIA_IMAGES).asKotlinResult
                .getOrNull()?.permissionResult == LightServiceMethod.GetPermission.Result.Granted
            if (!granted) {
                _albumNeedsPermission.value = true
                _albumImages.value = emptyList()
                _albumLoading.value = false
                requestPermissionIfMissing?.invoke()
                return@launch
            }
            _albumNeedsPermission.value = false
            val images = withContext(Dispatchers.IO) {
                runCatching { media.loadImages(limit = 60).items }.getOrDefault(emptyList())
            }
            _albumImages.value = images
            _albumLoading.value = false
        }
    }

    fun closeAlbumPicker() {
        _showAlbumPicker.value = false
    }

    fun attachAlbumPhoto(item: LightMedia.Item.Image) {
        viewModelScope.launch {
            _showAlbumPicker.value = false
            _statusNote.value = "Attaching…"
            val savedName = media.readItem(item) { input ->
                val ext = item.name.substringAfterLast('.', "jpg")
                repository.copyPhotoStream(input, ext)
            }
            if (savedName != null) {
                _draft.value = _draft.value.copy(photoFiles = _draft.value.photoFiles + savedName)
                _statusNote.value = "Photo attached"
            } else {
                _statusNote.value = "Could not read photo."
            }
        }
    }

    fun removePhoto(fileName: String) {
        _draft.value = _draft.value.copy(photoFiles = _draft.value.photoFiles - fileName)
    }

    fun saveEntry(onSaved: () -> Unit) {
        val d = _draft.value
        if (d.title.isBlank() && d.body.isBlank() && d.photoFiles.isEmpty() && d.audioFiles.isEmpty()) {
            _statusNote.value = "Write a note, record audio, or attach a photo."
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
                audioFiles = d.audioFiles,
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
    private val startWithVoiceRecorder: Boolean = false,
) : LightScreen<Unit, EntryEditorViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)
    private val isForegroundFlow = MutableStateFlow(true)
    private val resumeTickFlow = MutableStateFlow(0)

    override val viewModelClass: Class<EntryEditorViewModel>
        get() = EntryEditorViewModel::class.java

    override fun willShow() {
        super.willShow()
        isForegroundFlow.value = true
        resumeTickFlow.value += 1
    }

    override fun willHide() {
        isForegroundFlow.value = false
        super.willHide()
    }

    override fun onAppPause() {
        isForegroundFlow.value = false
        super.onAppPause()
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

    override fun createViewModel(): EntryEditorViewModel {
        ReminderAlarmController.attachVibrator(sealedActivity.vibrator)
        ReminderAlarmController.stopAlarm()
        return EntryEditorViewModel(
            repository = repository,
            media = lightContext.media,
            audio = DefaultLightAudio(sealedActivity),
            entryId = entryId,
            initialPrompt = initialPrompt,
            startWithVoiceRecorder = startWithVoiceRecorder,
        )
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Content() {
        val permissionLauncher = rememberPermissionRequestLauncher(Manifest.permission.RECORD_AUDIO)
        val photoPermissionLauncher = rememberPermissionRequestLauncher(Manifest.permission.READ_MEDIA_IMAGES)
        val resumeTick by resumeTickFlow.collectAsState()
        val themeColors by LightThemeController.colors.collectAsState()
        val draft by viewModel.draft.collectAsState()
        val activeField by viewModel.activeField.collectAsState()
        val statusNote by viewModel.statusNote.collectAsState()
        val needsKey by viewModel.needsTranscriptionKey.collectAsState()
        val transcribingItem by viewModel.transcribingItem.collectAsState()
        val showAlbumPicker by viewModel.showAlbumPicker.collectAsState()
        val albumImages by viewModel.albumImages.collectAsState()
        val albumNeedsPermission by viewModel.albumNeedsPermission.collectAsState()
        val albumLoading by viewModel.albumLoading.collectAsState()

        LaunchedEffect(resumeTick) {
            viewModel.refreshAlbumIfOpen()
        }
        val showVoiceRecorder by viewModel.showVoiceRecorder.collectAsState()
        val recorderPhase by viewModel.recorderPhase.collectAsState()
        val recordElapsedMs by viewModel.recordElapsedMs.collectAsState()
        val recorderError by viewModel.recorderError.collectAsState()
        val playingAudioFile by viewModel.playingAudioFile.collectAsState()
        val playerIsPlaying by viewModel.playerIsPlaying.collectAsState()
        val playerPositionMs by viewModel.playerPositionMs.collectAsState()
        val playerDurationMs by viewModel.playerDurationMs.collectAsState()
        val customTags by viewModel.customTags.collectAsState()
        val autoTagEnabled by viewModel.autoTagEnabled.collectAsState()
        val autoAppliedTags by viewModel.autoAppliedTags.collectAsState()
        val isForeground by isForegroundFlow.collectAsState()
        var showAllTags by remember { mutableStateOf(false) }

        val textFieldState = rememberTextFieldState("")
        val keyboardOptionsFlow = rememberKeyboardOptions()
        val dateIso = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(draft.createdAtEpochMs)
        val prettyDate = SimpleDateFormat("EEE, MMM d, yyyy · h:mm a", Locale.US).format(draft.createdAtEpochMs)

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val startPad = 10.dp
            val sidePad = 4.dp

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .then(
                        if (activeField == null && !showVoiceRecorder && !showAlbumPicker) {
                            Modifier.swipeToBack { goBack() }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                val currentField = activeField
                if (showVoiceRecorder) {
                    VoiceRecorderOverlay(
                        phase = recorderPhase,
                        elapsedMs = recordElapsedMs,
                        reviewPositionMs = playerPositionMs,
                        reviewDurationMs = playerDurationMs,
                        reviewPlaying = playerIsPlaying,
                        error = recorderError,
                        onRequestPermission = { permissionLauncher?.launch() },
                        onStartRecord = { viewModel.startRecording() },
                        onStopRecord = { viewModel.stopRecording(moveToReview = true) },
                        onToggleReviewPlay = { viewModel.toggleReviewPlayback() },
                        onDiscard = { viewModel.discardRecording() },
                        onSave = { viewModel.attachRecordedMemo(andTranscribe = false) },
                        onSaveAndTranscribe = { viewModel.attachRecordedMemo(andTranscribe = true) },
                        onClose = { viewModel.closeVoiceRecorder() },
                    )
                } else if (currentField == EditorField.BODY) {
                    JournalNotesComposer(
                        title = "Entry",
                        state = textFieldState,
                        keyboardOptionsFlow = keyboardOptionsFlow,
                        vibrator = sealedActivity.vibrator,
                        promptHint = draft.promptUsed,
                        onRequestPrompt = { viewModel.requestPrompt() },
                        onNextPrompt = { viewModel.nextPrompt() },
                        onClearPrompt = { viewModel.clearPrompt() },
                        placeholder = "Write\u2026",
                        onTextChanged = { text -> viewModel.updateBodyDraft(text) },
                        onSave = { text -> viewModel.submitField(text) },
                        onBack = { text -> viewModel.submitField(text) },
                        editorKey = "journal-body-${draft.id}",
                        isForeground = isForeground,
                    )
                } else if (currentField != null) {
                    val (title, placeholder, caps) = when (currentField) {
                        EditorField.TITLE -> Triple("Title", "Optional\u2026", true)
                        EditorField.LOCATION -> Triple("Location", "City or place\u2026", true)
                        EditorField.WEATHER -> Triple("Weather", "e.g. 68\u00B0F, Clear", false)
                        EditorField.DATE_ISO -> Triple("Date", "YYYY-MM-DD", false)
                        EditorField.TAGS -> Triple("Add Custom Tag", "e.g. Piano, Running", true)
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
                        isForeground = isForeground,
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
                                .padding(start = startPad),
                        ) {
                            Spacer(modifier = Modifier.height(4.dp))

                            statusNote?.let { note ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad, bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    LightText(
                                        text = note,
                                        variant = LightTextVariant.Detail,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (needsKey) {
                                        Box(
                                            modifier = Modifier
                                                .padding(start = 8.dp)
                                                .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                                                .lightClickable {
                                                    navigateTo(screenFactory = { act -> ImportExportScreen(act) })
                                                }
                                                .padding(horizontal = 8.dp, vertical = 3.dp),
                                        ) {
                                            LightText(text = "Set Key", variant = LightTextVariant.Detail)
                                        }
                                    }
                                }
                            }

                            // Collapsible "Don't know what to write?" prompt helper right at the top
                            if (draft.promptUsed.isNotBlank()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad, bottom = 10.dp)
                                        .border(1.dp, content.copy(alpha = 0.28f), RoundedCornerShape(6.dp))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        LightText(
                                            text = "PROMPT",
                                            variant = LightTextVariant.Superfine,
                                            lighten = true,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            LightText(
                                                text = "Another",
                                                variant = LightTextVariant.Superfine,
                                                modifier = Modifier
                                                    .lightClickable { viewModel.nextPrompt() }
                                                    .padding(vertical = 2.dp),
                                            )
                                            LightText(
                                                text = "Hide",
                                                variant = LightTextVariant.Superfine,
                                                lighten = true,
                                                modifier = Modifier
                                                    .lightClickable { viewModel.clearPrompt() }
                                                    .padding(vertical = 2.dp),
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(4.dp))
                                    LightText(text = draft.promptUsed, variant = LightTextVariant.Detail)
                                }
                            } else {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad, bottom = 8.dp)
                                        .border(1.dp, content.copy(alpha = 0.22f), RoundedCornerShape(5.dp))
                                        .lightClickable { viewModel.requestPrompt() }
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    LightText(
                                        text = "Don\u2019t know what to write?",
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    LightText(
                                        text = "Prompt",
                                        variant = LightTextVariant.Superfine,
                                        modifier = Modifier.padding(start = 8.dp),
                                    )
                                }
                            }

                            // Title
                            Box(modifier = Modifier.padding(end = sidePad)) {
                                LightTextField(
                                    label = "Title",
                                    value = draft.title,
                                    placeholder = "Optional…",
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
                                    text = draft.body.ifBlank { "Tap to write…" },
                                    variant = LightTextVariant.Paragraph,
                                    lighten = draft.body.isBlank(),
                                )
                            }

                            // Voice Memos
                            Spacer(modifier = Modifier.height(14.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                LightText(
                                    text = "VOICE MEMOS (${draft.audioFiles.size})",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                )
                                Box(
                                    modifier = Modifier
                                        .border(1.dp, content.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                        .lightClickable { viewModel.openVoiceRecorder() }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    LightText(text = "+ Record", variant = LightTextVariant.Detail)
                                }
                            }

                            if (draft.audioFiles.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(6.dp))
                                draft.audioFiles.forEachIndexed { idx, fileName ->
                                    VoiceMemoRow(
                                        index = idx,
                                        isActive = playingAudioFile == fileName,
                                        isPlaying = playerIsPlaying,
                                        positionMs = playerPositionMs,
                                        durationMs = playerDurationMs,
                                        isTranscribing = transcribingItem == fileName,
                                        onTogglePlay = { viewModel.togglePlayAudio(fileName) },
                                        onTranscribe = { viewModel.transcribeAudioFile(fileName) },
                                        onRemove = { viewModel.removeAudio(fileName) },
                                        modifier = Modifier.padding(end = sidePad, bottom = 7.dp),
                                    )
                                }
                            }

                            // Photos
                            Spacer(modifier = Modifier.height(12.dp))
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
                                        .lightClickable {
                                    viewModel.openAlbumPicker {
                                        photoPermissionLauncher?.launch()
                                    }
                                }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    LightText(text = "+ Album", variant = LightTextVariant.Detail)
                                }
                            }

                            if (draft.photoFiles.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(6.dp))
                                draft.photoFiles.forEachIndexed { idx, fileName ->
                                    val busy = transcribingItem == fileName
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = sidePad, top = 4.dp, bottom = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        LightText(
                                            text = "Photo ${idx + 1}",
                                            variant = LightTextVariant.Detail,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Box(
                                            modifier = Modifier
                                                .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                                                .lightClickable { if (!busy) viewModel.transcribePhotoFile(fileName) }
                                                .padding(horizontal = 8.dp, vertical = 3.dp),
                                        ) {
                                            LightText(
                                                text = if (busy) "Reading…" else "Transcribe",
                                                variant = LightTextVariant.Detail,
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .lightClickable { viewModel.removePhoto(fileName) }
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        ) {
                                            LightText(text = "×", variant = LightTextVariant.Detail, lighten = true)
                                        }
                                    }
                                }
                            }

                            // Multi-select + Custom + Auto-Detected Tags
                            Spacer(modifier = Modifier.height(14.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                val tagHeader = if (draft.tags.isEmpty()) "TAGS" else "TAGS (${draft.tags.size})"
                                LightText(text = tagHeader, variant = LightTextVariant.Detail, lighten = true)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .border(
                                                1.dp,
                                                content.copy(alpha = if (autoTagEnabled) 0.65f else 0.3f),
                                                RoundedCornerShape(4.dp),
                                            )
                                            .lightClickable { viewModel.toggleAutoTagging() }
                                            .padding(horizontal = 7.dp, vertical = 3.dp),
                                    ) {
                                        LightText(
                                            text = if (autoTagEnabled) "Auto: ON" else "Auto: OFF",
                                            variant = LightTextVariant.Superfine,
                                            lighten = !autoTagEnabled,
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .border(1.dp, content.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                            .lightClickable {
                                                textFieldState.setTextAndPlaceCursorAtEnd("")
                                                viewModel.openField(EditorField.TAGS)
                                            }
                                            .padding(horizontal = 7.dp, vertical = 3.dp),
                                    ) {
                                        LightText(text = "+ Custom", variant = LightTextVariant.Superfine)
                                    }
                                }
                            }

                            val allTags = remember(customTags, draft.tags) {
                                val base = AutoTagAnalyzer.allAvailableTags(customTags)
                                val extras = draft.tags.filter { t -> base.none { it.equals(t, ignoreCase = true) } }
                                val selectedFirst = (extras + base).sortedByDescending { candidate ->
                                    draft.tags.any { it.equals(candidate, ignoreCase = true) }
                                }
                                selectedFirst
                            }

                            if (autoAppliedTags.isNotEmpty()) {
                                LightText(
                                    text = "Auto-selected from your writing — tap any tag to add or remove",
                                    variant = LightTextVariant.Superfine,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad, top = 4.dp),
                                )
                            }

                            Spacer(modifier = Modifier.height(6.dp))
                            if (showAllTags) {
                                FlowRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    allTags.forEach { tag ->
                                        val isSelected = draft.tags.any { it.equals(tag, ignoreCase = true) }
                                        SelectableChip(tag, isSelected) { viewModel.toggleTag(tag) }
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(end = sidePad),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    allTags.forEach { tag ->
                                        val isSelected = draft.tags.any { it.equals(tag, ignoreCase = true) }
                                        SelectableChip(tag, isSelected) { viewModel.toggleTag(tag) }
                                    }
                                }
                            }
                            LightText(
                                text = if (showAllTags) "Collapse tags" else "Show all ${allTags.size} tags",
                                variant = LightTextVariant.Superfine,
                                lighten = true,
                                modifier = Modifier
                                    .padding(top = 6.dp)
                                    .lightClickable { showAllTags = !showAllTags }
                                    .padding(vertical = 2.dp),
                            )

                            // Context
                            Spacer(modifier = Modifier.height(14.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                LightText(text = "CONTEXT", variant = LightTextVariant.Detail, lighten = true)
                                Box(
                                    modifier = Modifier
                                        .lightClickable { viewModel.refreshWeather() }
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    LightText(text = "Refresh", variant = LightTextVariant.Detail)
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))

                            ContextRow("Date", prettyDate) {
                                textFieldState.setTextAndPlaceCursorAtEnd(dateIso)
                                viewModel.openField(EditorField.DATE_ISO)
                            }
                            ContextRow("Location", draft.locationName.ifBlank { "Add location" }) {
                                textFieldState.setTextAndPlaceCursorAtEnd(draft.locationName)
                                viewModel.openField(EditorField.LOCATION)
                            }
                            ContextRow("Weather", draft.weatherSummary.ifBlank { "Add weather" }) {
                                textFieldState.setTextAndPlaceCursorAtEnd(draft.weatherSummary)
                                viewModel.openField(EditorField.WEATHER)
                            }

                            // Circumstances
                            Spacer(modifier = Modifier.height(14.dp))
                            LightText(text = "CIRCUMSTANCES", variant = LightTextVariant.Detail, lighten = true)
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
                                    text = "Save",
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
                                    LightText(text = "Phone Album", variant = LightTextVariant.Subheading)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Box(
                                            modifier = Modifier
                                                .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                                                .lightClickable {
                                                    viewModel.openAlbumPicker {
                                                        photoPermissionLauncher?.launch()
                                                    }
                                                }
                                                .padding(horizontal = 8.dp, vertical = 4.dp),
                                        ) {
                                            LightText(text = "Refresh", variant = LightTextVariant.Detail)
                                        }
                                        Box(
                                            modifier = Modifier
                                                .border(1.dp, content.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                                .lightClickable { viewModel.closeAlbumPicker() }
                                                .padding(horizontal = 9.dp, vertical = 4.dp),
                                        ) {
                                            LightText(text = "Close", variant = LightTextVariant.Detail)
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                when {
                                    albumLoading -> {
                                        LightText(
                                            text = "Loading phone album…",
                                            variant = LightTextVariant.Detail,
                                            lighten = true,
                                        )
                                    }
                                    albumNeedsPermission -> {
                                        LightText(
                                            text = "Allow Photo Album permission to attach photos from your Light Phone camera.",
                                            variant = LightTextVariant.Detail,
                                            lighten = true,
                                        )
                                        Spacer(modifier = Modifier.height(10.dp))
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(content, RoundedCornerShape(6.dp))
                                                .lightClickable { photoPermissionLauncher?.launch() }
                                                .padding(vertical = 11.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = "Grant Photo Album Access",
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = bg,
                                            )
                                        }
                                    }
                                    albumImages.isEmpty() -> {
                                        LightText(
                                            text = "No photos found in phone album yet.",
                                            variant = LightTextVariant.Detail,
                                            lighten = true,
                                        )
                                    }
                                    else -> {
                                        LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                            albumImages.forEach { img ->
                                                val kb = (img.sizeBytes / 1024L).coerceAtLeast(1L)
                                                var thumb by remember(img.id) { mutableStateOf<ImageBitmap?>(null) }
                                                LaunchedEffect(img.id) {
                                                    thumb = viewModel.decodeAlbumThumbnail(img)
                                                }
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .lightClickable { viewModel.attachAlbumPhoto(img) }
                                                        .padding(vertical = 8.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(52.dp)
                                                            .clip(RoundedCornerShape(4.dp))
                                                            .border(1.dp, content.copy(alpha = 0.25f), RoundedCornerShape(4.dp)),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        val bmp = thumb
                                                        if (bmp != null) {
                                                            Image(
                                                                bitmap = bmp,
                                                                contentDescription = img.name,
                                                                contentScale = ContentScale.Crop,
                                                                modifier = Modifier.fillMaxSize(),
                                                            )
                                                        } else {
                                                            LightText(text = "IMG", variant = LightTextVariant.Detail, lighten = true)
                                                        }
                                                    }
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        LightText(
                                                            text = img.name,
                                                            variant = LightTextVariant.Paragraph,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                        LightText(
                                                            text = "$kb KB · Tap to attach",
                                                            variant = LightTextVariant.Detail,
                                                            lighten = true,
                                                        )
                                                    }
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
}

@Composable
private fun ContextRow(
    label: String,
    value: String,
    onClick: () -> Unit,
) {
    val sidePad = 4.dp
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
