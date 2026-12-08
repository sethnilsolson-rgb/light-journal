package com.setholson.journal.ui

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.thelightphone.sdk.ui.designVerticalPxToSp
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.TranscriptionResult
import com.setholson.journal.data.TranscriptionService
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.LightAudioPlayer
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

class EntryDetailViewModel(
    private val repository: JournalRepository,
    audio: LightAudio,
    private val entryId: Long,
) : LightViewModel<Unit>() {

    private val _entry = MutableStateFlow<JournalEntry?>(null)
    val entry: StateFlow<JournalEntry?> = _entry.asStateFlow()

    private val _confirmDelete = MutableStateFlow(false)
    val confirmDelete: StateFlow<Boolean> = _confirmDelete.asStateFlow()

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    private val _needsKey = MutableStateFlow(false)
    val needsKey: StateFlow<Boolean> = _needsKey.asStateFlow()

    private val _transcribingItem = MutableStateFlow<String?>(null)
    val transcribingItem: StateFlow<String?> = _transcribingItem.asStateFlow()

    private val player: LightAudioPlayer = audio.newPlayer()
    private var playerJob: Job? = null

    private val _playingAudioFile = MutableStateFlow<String?>(null)
    val playingAudioFile: StateFlow<String?> = _playingAudioFile.asStateFlow()

    private val _playerIsPlaying = MutableStateFlow(false)
    val playerIsPlaying: StateFlow<Boolean> = _playerIsPlaying.asStateFlow()

    private val _playerPositionMs = MutableStateFlow(0L)
    val playerPositionMs: StateFlow<Long> = _playerPositionMs.asStateFlow()

    private val _playerDurationMs = MutableStateFlow(0L)
    val playerDurationMs: StateFlow<Long> = _playerDurationMs.asStateFlow()

    init {
        playerJob = viewModelScope.launch {
            launch { player.positionMs.collect(_playerPositionMs::emit) }
            launch { player.durationMs.collect(_playerDurationMs::emit) }
            launch { player.isPlaying.collect(_playerIsPlaying::emit) }
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        viewModelScope.launch {
            _entry.value = repository.getEntryById(entryId)
        }
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        player.pause()
        super.onScreenHide(screen)
    }

    override fun onAppPause() {
        player.pause()
        super.onAppPause()
    }

    override fun onCleared() {
        playerJob?.cancel()
        runCatching { player.release() }
        super.onCleared()
    }

    fun toggleStar() {
        viewModelScope.launch {
            _entry.value = repository.toggleStar(entryId)
        }
    }

    fun requestDelete(show: Boolean) {
        _confirmDelete.value = show
    }

    fun delete(onDeleted: () -> Unit) {
        viewModelScope.launch {
            player.stop()
            repository.deleteEntry(entryId)
            onDeleted()
        }
    }

    fun photoFile(relativeName: String): File = repository.getPhotoFile(relativeName)

    fun togglePlayAudio(fileName: String) {
        val file = repository.getAudioFile(fileName)
        if (!file.exists()) {
            _status.value = "Audio file missing."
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

    fun transcribeAudio(fileName: String) {
        val current = _entry.value ?: return
        if (_transcribingItem.value != null) return
        _transcribingItem.value = fileName
        _needsKey.value = false
        _status.value = "Transcribing voice memo…"
        viewModelScope.launch {
            val settings = repository.getSettings()
            val result = TranscriptionService.transcribeAudio(repository.getAudioFile(fileName), settings)
            _transcribingItem.value = null
            when (result) {
                is TranscriptionResult.Success -> {
                    val updated = current.copy(
                        body = TranscriptionService.mergeTranscriptIntoBody(current.body, result.text),
                    )
                    repository.saveEntry(updated)
                    _entry.value = repository.getEntryById(entryId) ?: updated
                    _status.value = "Transcript saved"
                }
                is TranscriptionResult.Error -> {
                    _needsKey.value = result.missingKey
                    _status.value = result.message
                }
            }
        }
    }

    fun transcribePhoto(fileName: String) {
        val current = _entry.value ?: return
        if (_transcribingItem.value != null) return
        _transcribingItem.value = fileName
        _needsKey.value = false
        _status.value = "Reading journal page…"
        viewModelScope.launch {
            val settings = repository.getSettings()
            val result = TranscriptionService.transcribeImage(repository.getPhotoFile(fileName), settings)
            _transcribingItem.value = null
            when (result) {
                is TranscriptionResult.Success -> {
                    val updated = current.copy(
                        body = TranscriptionService.mergeTranscriptIntoBody(current.body, result.text),
                    )
                    repository.saveEntry(updated)
                    _entry.value = repository.getEntryById(entryId) ?: updated
                    _status.value = "Page text saved"
                }
                is TranscriptionResult.Error -> {
                    _needsKey.value = result.missingKey
                    _status.value = result.message
                }
            }
        }
    }

    fun transcribeAllPhotos() {
        val current = _entry.value ?: return
        if (_transcribingItem.value != null || current.photoFiles.isEmpty()) return
        _transcribingItem.value = "__ALL_PHOTOS__"
        _needsKey.value = false
        viewModelScope.launch {
            val settings = repository.getSettings()
            var body = current.body
            var succeeded = 0
            for ((index, photo) in current.photoFiles.withIndex()) {
                _status.value = "Reading page ${index + 1} of ${current.photoFiles.size}…"
                when (val res = TranscriptionService.transcribeImage(repository.getPhotoFile(photo), settings)) {
                    is TranscriptionResult.Success -> {
                        body = TranscriptionService.mergeTranscriptIntoBody(body, res.text)
                        succeeded++
                    }
                    is TranscriptionResult.Error -> {
                        _transcribingItem.value = null
                        _needsKey.value = res.missingKey
                        _status.value = res.message
                        if (succeeded > 0) {
                            val partial = current.copy(body = body)
                            repository.saveEntry(partial)
                            _entry.value = repository.getEntryById(entryId) ?: partial
                        }
                        return@launch
                    }
                }
            }
            val updated = current.copy(body = body)
            repository.saveEntry(updated)
            _entry.value = repository.getEntryById(entryId) ?: updated
            _transcribingItem.value = null
            _status.value = "Transcribed $succeeded ${if (succeeded == 1) "page" else "pages"}"
        }
    }
}

class EntryDetailScreen(
    private val sealedActivity: SealedLightActivity,
    private val entryId: Long,
) : LightScreen<Unit, EntryDetailViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)
    private val wheelBridge = WheelHardwareBridge()

    override val viewModelClass: Class<EntryDetailViewModel>
        get() = EntryDetailViewModel::class.java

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

    override fun createViewModel() = EntryDetailViewModel(
        repository = repository,
        audio = DefaultLightAudio(sealedActivity),
        entryId = entryId,
    )

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val entry by viewModel.entry.collectAsState()
        val confirmDelete by viewModel.confirmDelete.collectAsState()
        val status by viewModel.status.collectAsState()
        val needsKey by viewModel.needsKey.collectAsState()
        val transcribingItem by viewModel.transcribingItem.collectAsState()
        val playingAudioFile by viewModel.playingAudioFile.collectAsState()
        val playerIsPlaying by viewModel.playerIsPlaying.collectAsState()
        val playerPositionMs by viewModel.playerPositionMs.collectAsState()
        val playerDurationMs by viewModel.playerDurationMs.collectAsState()
        var zoomedPhotoName by remember { mutableStateOf<String?>(null) }

        var wheelReaderActive by remember { mutableStateOf(false) }
        val wheelScrollState = rememberScrollState()
        val smoothScroller = remember { SmoothWheelScrollEngine() }
        val coroutineScope = rememberCoroutineScope()
        var glideJob by remember { mutableStateOf<Job?>(null) }
        val density = LocalDensity.current
        val baseStepPx = with(density) { 16.dp.toPx() }

        LaunchedEffect(wheelReaderActive) {
            wheelBridge.captureTurns = wheelReaderActive
            if (!wheelReaderActive) {
                glideJob?.cancel()
                smoothScroller.reset()
            }
        }

        fun pulseWheelScroll(direction: Int) {
            val needsGlide = smoothScroller.onPulse(
                direction = direction,
                nowMs = SystemClock.uptimeMillis(),
                actualScrollPx = wheelScrollState.value.toFloat(),
                maxScrollPx = wheelScrollState.maxValue.toFloat(),
                baseStepPx = baseStepPx,
                isGliding = glideJob?.isActive == true,
                accelerationEnabled = true,
            )
            if (needsGlide && glideJob?.isActive != true) {
                glideJob = coroutineScope.launch {
                    wheelScrollState.scroll(MutatePriority.Default) {
                        var lastNanos = 0L
                        while (true) {
                            val nowNanos = withFrameNanos { it }
                            val dt = if (lastNanos == 0L) 1f / 60f else ((nowNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                            lastNanos = nowNanos
                            smoothScroller.stepFrame(dt, wheelScrollState.maxValue.toFloat())
                            val targetInt = smoothScroller.currentPx.roundToInt().coerceIn(0, wheelScrollState.maxValue)
                            val delta = targetInt - wheelScrollState.value
                            if (delta != 0) scrollBy(delta.toFloat())
                            if (smoothScroller.isSettled) break
                        }
                    }
                }
            }
        }

        WheelGestureEffect(
            bridge = wheelBridge,
            onTurnUp = { if (wheelReaderActive) pulseWheelScroll(-1) },
            onTurnDown = { if (wheelReaderActive) pulseWheelScroll(1) },
            onSingleClick = {
                if (!wheelReaderActive) return@WheelGestureEffect
                val cur = entry ?: return@WheelGestureEffect
                val firstAudio = cur.audioFiles.firstOrNull()
                if (firstAudio != null) {
                    viewModel.togglePlayAudio(firstAudio)
                } else {
                    viewModel.toggleStar()
                }
            },
            onDoubleClick = {
                if (wheelReaderActive) {
                    wheelReaderActive = false
                    goBack()
                }
            },
            onTripleClick = { wheelReaderActive = !wheelReaderActive },
        )

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val sidePad = 1.5f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .swipeToBack {
                        if (zoomedPhotoName != null) {
                            zoomedPhotoName = null
                        } else {
                            goBack()
                        }
                    },
            ) {
                if (zoomedPhotoName != null) {
                    ZoomableJournalPhotoViewer(
                        file = viewModel.photoFile(zoomedPhotoName!!),
                        onClose = { zoomedPhotoName = null },
                    )
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        LightTopBar(
                            leftButton = LightBarButton.LightIcon(
                                icon = LightIcons.BACK,
                                onClick = { goBack() },
                            ),
                            center = LightTopBarCenter.Text("Entry"),
                            rightButton = LightBarButton.LightIcon(
                                icon = if (entry?.starred == true) LightIcons.STAR else LightIcons.STAR_OUTLINE,
                                onClick = { viewModel.toggleStar() },
                            ),
                            modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
                        )

                        val current = entry
                        if (current == null) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                LightText(text = "Loading…", variant = LightTextVariant.Detail, lighten = true)
                            }
                        } else {
                            val dateFmt = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US)
                            val timeFmt = SimpleDateFormat("h:mm a", Locale.US)

                            LightScrollView(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(start = sidePad),
                            ) {
                                Spacer(modifier = Modifier.height(6.dp))

                                status?.let { msg ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = sidePad, bottom = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        LightText(
                                            text = msg,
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

                                LightText(
                                    text = "${dateFmt.format(current.createdAtEpochMs)} · ${timeFmt.format(current.createdAtEpochMs)}",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(end = sidePad),
                                )

                                if (current.title.isNotBlank()) {
                                    LightText(
                                        text = current.title,
                                        variant = LightTextVariant.Heading,
                                        modifier = Modifier.padding(end = sidePad, top = 6.dp),
                                    )
                                }

                                val metaLines = listOfNotNull(
                                    current.locationName.takeIf { it.isNotBlank() },
                                    current.weatherSummary.takeIf { it.isNotBlank() },
                                    current.mood.takeIf { it != JournalMood.NONE }?.label,
                                    current.circumstances.takeIf { it.isNotBlank() },
                                )
                                if (metaLines.isNotEmpty()) {
                                    LightText(
                                        text = metaLines.joinToString(" · "),
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad, top = 6.dp),
                                    )
                                }

                                if (current.promptUsed.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = sidePad)
                                            .border(1.dp, content.copy(alpha = 0.3f), RoundedCornerShape(5.dp))
                                            .padding(8.dp),
                                    ) {
                                        LightText(text = "PROMPT", variant = LightTextVariant.Detail, lighten = true)
                                        LightText(text = current.promptUsed, variant = LightTextVariant.Detail)
                                    }
                                }

                                Spacer(modifier = Modifier.height(12.dp))
                                if (current.body.isNotBlank()) {
                                    LightText(
                                        text = current.body,
                                        variant = LightTextVariant.Paragraph,
                                        modifier = Modifier.padding(end = sidePad),
                                    )
                                }

                                // Voice Memos
                                if (current.audioFiles.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(16.dp))
                                    LightText(
                                        text = "VOICE MEMOS (${current.audioFiles.size})",
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                                    )
                                    current.audioFiles.forEachIndexed { idx, fileName ->
                                        VoiceMemoRow(
                                            index = idx,
                                            isActive = playingAudioFile == fileName,
                                            isPlaying = playerIsPlaying,
                                            positionMs = playerPositionMs,
                                            durationMs = playerDurationMs,
                                            isTranscribing = transcribingItem == fileName,
                                            onTogglePlay = { viewModel.togglePlayAudio(fileName) },
                                            onTranscribe = { viewModel.transcribeAudio(fileName) },
                                            modifier = Modifier.padding(end = sidePad, bottom = 8.dp),
                                        )
                                    }
                                }

                                // Attached Photos
                                if (current.photoFiles.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = sidePad, bottom = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        LightText(
                                            text = "PHOTOS (${current.photoFiles.size})",
                                            variant = LightTextVariant.Detail,
                                            lighten = true,
                                        )
                                        if (current.photoFiles.size > 1) {
                                            val allBusy = transcribingItem == "__ALL_PHOTOS__"
                                            Box(
                                                modifier = Modifier
                                                    .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                                                    .lightClickable { if (!allBusy) viewModel.transcribeAllPhotos() }
                                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                            ) {
                                                LightText(
                                                    text = if (allBusy) "Reading…" else "Transcribe All",
                                                    variant = LightTextVariant.Detail,
                                                )
                                            }
                                        }
                                    }
                                    current.photoFiles.forEachIndexed { idx, fileName ->
                                        JournalPhotoThumbnail(
                                            file = viewModel.photoFile(fileName),
                                            onClick = { zoomedPhotoName = fileName },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(end = sidePad, bottom = 6.dp),
                                        )
                                        val busy = transcribingItem == fileName || transcribingItem == "__ALL_PHOTOS__"
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(end = sidePad, bottom = 12.dp),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            DetailActionBtn(
                                                label = if (busy) "Reading Page ${idx + 1}…" else "Transcribe Text",
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                if (!busy) viewModel.transcribePhoto(fileName)
                                            }
                                            DetailActionBtn(
                                                label = "Zoom",
                                                modifier = Modifier.weight(0.6f),
                                            ) {
                                                zoomedPhotoName = fileName
                                            }
                                        }
                                    }
                                }

                                if (current.tags.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(12.dp))
                                    LightText(
                                        text = current.tags.joinToString("  ") { "#$it" },
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad),
                                    )
                                }

                                if (current.sourceApp.isNotBlank() && current.sourceApp != "Light Journal") {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    LightText(
                                        text = current.sourceApp,
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        modifier = Modifier.padding(end = sidePad),
                                    )
                                }

                                Spacer(modifier = Modifier.height(16.dp))
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = content.copy(alpha = 0.2f),
                                    modifier = Modifier.padding(end = sidePad),
                                )
                                Spacer(modifier = Modifier.height(12.dp))

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = sidePad, bottom = 20.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    DetailActionBtn("Edit", Modifier.weight(1f)) {
                                        navigateTo(screenFactory = { act ->
                                            EntryEditorScreen(act, entryId = current.id)
                                        })
                                    }
                                    if (confirmDelete) {
                                        DetailActionBtn("Confirm Delete", Modifier.weight(1f)) {
                                            viewModel.delete { goBack() }
                                        }
                                    } else {
                                        DetailActionBtn("Delete", Modifier.weight(1f)) {
                                            viewModel.requestDelete(true)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (wheelReaderActive && entry != null) {
                    val cur = entry!!
                    val dateFmtWheel = remember { SimpleDateFormat("EEE, MMM d, yyyy", Locale.US) }
                    val hasAudio = cur.audioFiles.isNotEmpty()
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(bg),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = sidePad, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "WHEEL READER · ${dateFmtWheel.format(cur.createdAtEpochMs)}",
                                    style = LightThemeTokens.typography.detail.copy(
                                        fontSize = 14.5f.designVerticalPxToSp(),
                                        color = content.copy(alpha = 0.60f),
                                    ),
                                )
                                Text(
                                    text = cur.title.ifBlank { "Journal Entry" },
                                    style = LightThemeTokens.typography.heading.copy(
                                        fontSize = 24f.designVerticalPxToSp(),
                                        fontWeight = FontWeight.Medium,
                                        color = content,
                                    ),
                                    maxLines = 1,
                                )
                            }
                            Text(
                                text = if (cur.starred) "★" else "☆",
                                style = LightThemeTokens.typography.heading.copy(
                                    fontSize = 24f.designVerticalPxToSp(),
                                    color = content,
                                ),
                                modifier = Modifier
                                    .lightClickable { viewModel.toggleStar() }
                                    .padding(start = 10.dp),
                            )
                        }
                        HorizontalDivider(color = content.copy(alpha = 0.18f), thickness = 1.dp)
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(wheelScrollState)
                                .padding(horizontal = sidePad, vertical = 16.dp),
                        ) {
                            if (hasAudio) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 14.dp)
                                        .border(1.dp, content.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                                        .lightClickable { viewModel.togglePlayAudio(cur.audioFiles.first()) }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                ) {
                                    LightText(
                                        text = if (playerIsPlaying) "❚❚ Playing Voice Memo (Click to Pause)" else "▶ Voice Memo Attached (Click to Play)",
                                        variant = LightTextVariant.Detail,
                                    )
                                }
                            }
                            LightText(
                                text = cur.body.ifBlank { "(No written text)" },
                                variant = LightTextVariant.Paragraph,
                            )
                            Spacer(modifier = Modifier.height(28.dp))
                        }
                        HorizontalDivider(color = content.copy(alpha = 0.16f), thickness = 1.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = sidePad, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = if (hasAudio) {
                                    "Turn: Scroll · Click: Play/Pause · 2×: Back"
                                } else {
                                    "Turn: Scroll · Click: Star · 2×: Back · 3×: Exit"
                                },
                                style = LightThemeTokens.typography.detail.copy(
                                    fontSize = 14f.designVerticalPxToSp(),
                                    color = content.copy(alpha = 0.60f),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JournalPhotoThumbnail(
    file: File,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var bitmap by remember(file.absolutePath) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(file.absolutePath) {
        bitmap = withContext(Dispatchers.IO) { decodeScaledBitmap(file, maxEdge = 1080) }
    }

    Box(
        modifier = modifier
            .border(
                width = 1.dp,
                color = LightThemeTokens.colors.content.copy(alpha = 0.35f),
                shape = RoundedCornerShape(6.dp),
            )
            .lightClickable(onClick = onClick)
            .padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "Journal Photo",
                contentScale = ContentScale.FillWidth,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LightText(
                text = if (file.exists()) "Loading…" else "Image missing",
                variant = LightTextVariant.Detail,
                lighten = true,
                modifier = Modifier.padding(vertical = 24.dp),
            )
        }
    }
}

@Composable
private fun ZoomableJournalPhotoViewer(
    file: File,
    onClose: () -> Unit,
) {
    var bitmap by remember(file.absolutePath) { mutableStateOf<ImageBitmap?>(null) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(file.absolutePath) {
        bitmap = withContext(Dispatchers.IO) { decodeScaledBitmap(file, maxEdge = 2200) }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LightThemeTokens.colors.background),
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val newScale = (scale * zoom).coerceIn(1f, 6f)
                            scale = newScale
                            offset = if (newScale > 1.05f) offset + pan else Offset.Zero
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = bmp,
                    contentDescription = "Zoomed journal page",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )
            }
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                LightText(text = "Loading…", variant = LightTextVariant.Detail, lighten = true)
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (scale > 1.1f) {
                Box(
                    modifier = Modifier
                        .background(LightThemeTokens.colors.background.copy(alpha = 0.85f), RoundedCornerShape(5.dp))
                        .border(1.dp, LightThemeTokens.colors.content.copy(alpha = 0.7f), RoundedCornerShape(5.dp))
                        .lightClickable {
                            scale = 1f
                            offset = Offset.Zero
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    LightText(text = "Reset", variant = LightTextVariant.Detail)
                }
            }
            Box(
                modifier = Modifier
                    .background(LightThemeTokens.colors.background.copy(alpha = 0.85f), RoundedCornerShape(5.dp))
                    .border(1.dp, LightThemeTokens.colors.content.copy(alpha = 0.7f), RoundedCornerShape(5.dp))
                    .lightClickable(onClick = onClose)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                LightText(text = "Close", variant = LightTextVariant.Detail)
            }
        }
    }
}

@Composable
private fun DetailActionBtn(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .border(
                width = 1.dp,
                color = LightThemeTokens.colors.content.copy(alpha = 0.55f),
                shape = RoundedCornerShape(5.dp),
            )
            .lightClickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        LightText(text = label, variant = LightTextVariant.Detail)
    }
}

internal fun decodeScaledBitmap(file: File, maxEdge: Int): ImageBitmap? {
    if (!file.exists()) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (bounds.outWidth / sample > maxEdge || bounds.outHeight / sample > maxEdge) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
    }.getOrNull()
}
