package com.setholson.journal.ui

import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.PhotoTranscriptionQueue
import com.setholson.journal.model.PendingTranscription
import com.setholson.journal.model.PendingTranscriptionStatus
import com.thelightphone.lp3Keyboard.ui.KeyboardOptions
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightVibrator
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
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
import com.thelightphone.sdk.ui.keyboard.LightEmbeddedLp3Keyboard
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class ReviewEditOverlay {
    NONE,
    BODY,
    DATE,
    TITLE,
    FULLSCREEN_PHOTO,
}

class TranscriptionReviewViewModel(
    private val repository: JournalRepository,
) : LightViewModel<Unit>() {

    val items: StateFlow<List<PendingTranscription>> = PhotoTranscriptionQueue.items
    val isProcessing: StateFlow<Boolean> = PhotoTranscriptionQueue.isProcessing

    private val _selectedId = MutableStateFlow<Long?>(null)
    val selectedId: StateFlow<Long?> = _selectedId.asStateFlow()

    private val _showQueueList = MutableStateFlow(false)
    val showQueueList: StateFlow<Boolean> = _showQueueList.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val _confirmAllPrompt = MutableStateFlow(false)
    val confirmAllPrompt: StateFlow<Boolean> = _confirmAllPrompt.asStateFlow()

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        PhotoTranscriptionQueue.ensureLoaded(repository)
    }

    fun photoFile(relativeName: String): File = repository.getPhotoFile(relativeName)

    fun selectItem(id: Long) {
        _selectedId.value = id
        _showQueueList.value = false
    }

    fun toggleQueueList() {
        _showQueueList.value = !_showQueueList.value
    }

    fun requestConfirmAll(show: Boolean) {
        _confirmAllPrompt.value = show
    }

    fun skipToNext(currentId: Long) {
        val list = items.value
        if (list.size <= 1) return
        val idx = list.indexOfFirst { it.id == currentId }
        val next = list[(idx + 1) % list.size]
        _selectedId.value = next.id
    }

    fun saveDraft(item: PendingTranscription, dateIso: String, title: String, text: String) {
        viewModelScope.launch {
            PhotoTranscriptionQueue.updateDraft(repository, item.id, dateIso, title, text)
        }
    }

    fun confirmItem(item: PendingTranscription) {
        val list = items.value
        val curIdx = list.indexOfFirst { it.id == item.id }
        val nextCandidate = list.filter { it.id != item.id }
            .let { rest ->
                rest.firstOrNull { it.status == PendingTranscriptionStatus.READY }
                    ?: rest.getOrNull(curIdx.coerceAtMost(rest.lastIndex.coerceAtLeast(0)))
            }
        viewModelScope.launch {
            PhotoTranscriptionQueue.confirmItem(repository, item.id)
            _selectedId.value = nextCandidate?.id
            _statusBanner.value = "Saved entry"
        }
    }

    fun confirmAllReady() {
        _confirmAllPrompt.value = false
        viewModelScope.launch {
            val count = PhotoTranscriptionQueue.confirmAllReady(repository)
            _statusBanner.value = if (count > 0) "Confirmed $count entr${if (count == 1) "y" else "ies"}" else null
            _selectedId.value = items.value.firstOrNull()?.id
        }
    }

    fun discardItem(item: PendingTranscription) {
        val rest = items.value.filter { it.id != item.id }
        viewModelScope.launch {
            PhotoTranscriptionQueue.discardItem(repository, item.id)
            _selectedId.value = rest.firstOrNull()?.id
            _statusBanner.value = "Removed"
        }
    }

    fun retryItem(id: Long) {
        PhotoTranscriptionQueue.retryItem(repository, id)
        _statusBanner.value = "Re-transcribing…"
    }

    fun retryAllFailed() {
        PhotoTranscriptionQueue.retryAllFailed(repository)
        _statusBanner.value = "Retrying failed pages…"
    }
}

class TranscriptionReviewScreen(
    private val sealedActivity: SealedLightActivity,
) : LightScreen<Unit, TranscriptionReviewViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)
    private val isForegroundFlow = MutableStateFlow(true)

    override val viewModelClass: Class<TranscriptionReviewViewModel>
        get() = TranscriptionReviewViewModel::class.java

    override fun createViewModel() = TranscriptionReviewViewModel(repository)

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
        val items by viewModel.items.collectAsState()
        val isProcessing by viewModel.isProcessing.collectAsState()
        val selectedId by viewModel.selectedId.collectAsState()
        val showQueueList by viewModel.showQueueList.collectAsState()
        val statusBanner by viewModel.statusBanner.collectAsState()
        val confirmAllPrompt by viewModel.confirmAllPrompt.collectAsState()
        val isForeground by isForegroundFlow.collectAsState()

        val keyboardOptionsFlow = rememberKeyboardOptions()
        var editOverlay by remember { mutableStateOf(ReviewEditOverlay.NONE) }

        val activeItem = remember(items, selectedId) {
            items.firstOrNull { it.id == selectedId }
                ?: items.firstOrNull { it.status == PendingTranscriptionStatus.READY }
                ?: items.firstOrNull()
        }

        val readyCount = remember(items) { items.count { it.status == PendingTranscriptionStatus.READY } }
        val failedCount = remember(items) { items.count { it.status == PendingTranscriptionStatus.FAILED } }
        val activeIndex = remember(items, activeItem) {
            if (activeItem == null) -1 else items.indexOfFirst { it.id == activeItem.id }
        }

        val isTextOverlay = editOverlay == ReviewEditOverlay.BODY ||
            editOverlay == ReviewEditOverlay.DATE ||
            editOverlay == ReviewEditOverlay.TITLE

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val sidePad = 1.25f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .then(
                        if (!isTextOverlay) {
                            Modifier.swipeToBack {
                                when {
                                    editOverlay != ReviewEditOverlay.NONE -> editOverlay = ReviewEditOverlay.NONE
                                    showQueueList -> viewModel.toggleQueueList()
                                    else -> goBack()
                                }
                            }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                when {
                    // 1. Split Photo + Keyboard Body Editor (zoom the photo while editing text!)
                    editOverlay == ReviewEditOverlay.BODY && activeItem != null -> {
                        val bodyState = remember(activeItem.id, activeItem.transcribedText) {
                            TextFieldState(activeItem.transcribedText)
                        }
                        SplitPhotoBodyEditor(
                            photoFile = viewModel.photoFile(activeItem.photoFileName),
                            state = bodyState,
                            keyboardOptionsFlow = keyboardOptionsFlow,
                            vibrator = sealedActivity.vibrator,
                            isForeground = isForeground,
                            onSave = { updated ->
                                viewModel.saveDraft(activeItem, activeItem.detectedDateIso, activeItem.title, updated)
                                editOverlay = ReviewEditOverlay.NONE
                            },
                            onBack = { updated ->
                                viewModel.saveDraft(activeItem, activeItem.detectedDateIso, activeItem.title, updated)
                                editOverlay = ReviewEditOverlay.NONE
                            },
                        )
                    }

                    // 2. Date editor
                    editOverlay == ReviewEditOverlay.DATE && activeItem != null -> {
                        val dateState = remember(activeItem.id, activeItem.detectedDateIso) {
                            TextFieldState(activeItem.detectedDateIso)
                        }
                        JournalCenteredInputComposer(
                            title = "Entry Date (YYYY-MM-DD)",
                            state = dateState,
                            keyboardOptionsFlow = keyboardOptionsFlow,
                            vibrator = sealedActivity.vibrator,
                            onSubmit = { value ->
                                viewModel.saveDraft(activeItem, value.trim(), activeItem.title, activeItem.transcribedText)
                                editOverlay = ReviewEditOverlay.NONE
                            },
                            onBack = { editOverlay = ReviewEditOverlay.NONE },
                            placeholder = "2024-10-14",
                            editorKey = "review-date-${activeItem.id}",
                            isForeground = isForeground,
                        )
                    }

                    // 3. Title editor
                    editOverlay == ReviewEditOverlay.TITLE && activeItem != null -> {
                        val titleState = remember(activeItem.id, activeItem.title) {
                            TextFieldState(activeItem.title)
                        }
                        JournalCenteredInputComposer(
                            title = "Entry Title",
                            state = titleState,
                            keyboardOptionsFlow = keyboardOptionsFlow,
                            vibrator = sealedActivity.vibrator,
                            onSubmit = { value ->
                                viewModel.saveDraft(activeItem, activeItem.detectedDateIso, value.trim(), activeItem.transcribedText)
                                editOverlay = ReviewEditOverlay.NONE
                            },
                            onBack = { editOverlay = ReviewEditOverlay.NONE },
                            placeholder = "Title",
                            initialCaps = true,
                            editorKey = "review-title-${activeItem.id}",
                            isForeground = isForeground,
                        )
                    }

                    // 4. Fullscreen zoomable photo viewer
                    editOverlay == ReviewEditOverlay.FULLSCREEN_PHOTO && activeItem != null -> {
                        ZoomableReviewPhotoPane(
                            file = viewModel.photoFile(activeItem.photoFileName),
                            isExpanded = true,
                            onToggleExpand = { editOverlay = ReviewEditOverlay.NONE },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    // 5. Main Review Screen (Split Zoomable Photo + Transcription OR Queue List)
                    else -> {
                        Column(modifier = Modifier.fillMaxSize()) {
                            val centerTitle = when {
                                items.isEmpty() -> "Review Queue"
                                showQueueList -> "Queue (${items.size})"
                                else -> "Review ${activeIndex + 1}/${items.size}"
                            }
                            LightTopBar(
                                leftButton = LightBarButton.LightIcon(
                                    icon = LightIcons.BACK,
                                    onClick = {
                                        if (showQueueList) viewModel.toggleQueueList() else goBack()
                                    },
                                ),
                                center = LightTopBarCenter.Text(centerTitle),
                                rightButton = if (readyCount > 0) {
                                    LightBarButton.Text(
                                        text = "All ($readyCount)",
                                        onClick = { viewModel.requestConfirmAll(true) },
                                    )
                                } else {
                                    null
                                },
                                modifier = Modifier.padding(bottom = 0.15f.gridUnitsAsDp()),
                            )

                            // Compact status bar (live background transcription progress + List toggle)
                            if (items.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = sidePad, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    val progressText = when {
                                        isProcessing -> "Transcribing… $readyCount/${items.size} ready"
                                        statusBanner != null -> statusBanner!!
                                        failedCount > 0 -> "$readyCount ready · $failedCount failed"
                                        else -> "$readyCount ready to confirm"
                                    }
                                    LightText(
                                        text = progressText,
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Box(
                                        modifier = Modifier
                                            .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                                            .lightClickable { viewModel.toggleQueueList() }
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    ) {
                                        Text(
                                            text = if (showQueueList) "Split View" else "List (${items.size})",
                                            fontSize = 11.sp,
                                            color = content,
                                        )
                                    }
                                }
                            }

                            when {
                                items.isEmpty() -> {
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth()
                                            .padding(horizontal = sidePad),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            LightText(
                                                text = "All transcriptions reviewed.",
                                                variant = LightTextVariant.Subheading,
                                            )
                                            Spacer(modifier = Modifier.height(8.dp))
                                            Box(
                                                modifier = Modifier
                                                    .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                                                    .lightClickable { goBack() }
                                                    .padding(horizontal = 16.dp, vertical = 9.dp),
                                            ) {
                                                LightText(text = "Done", variant = LightTextVariant.Detail)
                                            }
                                        }
                                    }
                                }

                                showQueueList -> {
                                    LightScrollView(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth()
                                            .padding(start = sidePad),
                                    ) {
                                        if (failedCount > 0) {
                                            Spacer(modifier = Modifier.height(6.dp))
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(end = sidePad)
                                                    .border(1.dp, content.copy(alpha = 0.7f), RoundedCornerShape(5.dp))
                                                    .lightClickable { viewModel.retryAllFailed() }
                                                    .padding(vertical = 8.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                LightText(
                                                    text = "Retry Failed ($failedCount)",
                                                    variant = LightTextVariant.Detail,
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(6.dp))
                                        items.forEachIndexed { idx, item ->
                                            val badge = when (item.status) {
                                                PendingTranscriptionStatus.READY -> "READY"
                                                PendingTranscriptionStatus.TRANSCRIBING -> "WORKING…"
                                                PendingTranscriptionStatus.QUEUED -> "QUEUED"
                                                PendingTranscriptionStatus.FAILED -> "FAILED"
                                            }
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(end = sidePad)
                                                    .lightClickable { viewModel.selectItem(item.id) }
                                                    .padding(vertical = 8.dp),
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Text(
                                                        text = "${idx + 1}. ${item.detectedDateIso.ifBlank { "No date" }}",
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = content,
                                                    )
                                                    Text(
                                                        text = badge,
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = content.copy(
                                                            alpha = if (item.status == PendingTranscriptionStatus.READY) 1f else 0.65f,
                                                        ),
                                                    )
                                                }
                                                val preview = when (item.status) {
                                                    PendingTranscriptionStatus.FAILED -> item.errorMessage.ifBlank { "Tap to retry" }
                                                    PendingTranscriptionStatus.READY -> item.title.ifBlank {
                                                        item.transcribedText.replace('\n', ' ').trim()
                                                    }.ifBlank { item.originalFileName }
                                                    else -> item.originalFileName.ifBlank { item.photoFileName }
                                                }
                                                LightText(
                                                    text = preview,
                                                    variant = LightTextVariant.Detail,
                                                    lighten = true,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.padding(top = 2.dp),
                                                )
                                            }
                                            HorizontalDivider(
                                                thickness = 0.5.dp,
                                                color = content.copy(alpha = 0.16f),
                                                modifier = Modifier.padding(end = sidePad),
                                            )
                                        }
                                        Spacer(modifier = Modifier.height(16.dp))
                                    }
                                }

                                activeItem != null -> {
                                    // TOP PANE: Zoomable & Pannable Journal Photo (pinch / double-tap zoom)
                                    ZoomableReviewPhotoPane(
                                        file = viewModel.photoFile(activeItem.photoFileName),
                                        isExpanded = false,
                                        onToggleExpand = { editOverlay = ReviewEditOverlay.FULLSCREEN_PHOTO },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .weight(0.45f)
                                            .padding(horizontal = sidePad, vertical = 3.dp)
                                            .border(1.dp, content.copy(alpha = 0.35f), RoundedCornerShape(6.dp)),
                                    )

                                    // BOTTOM PANE: Auto-Detected Date, Title, Editable Transcription & Confirm Bar
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .weight(0.55f)
                                            .padding(horizontal = sidePad),
                                    ) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        // Metadata row: Date chip + Title chip + Retry button
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                                                    .lightClickable { editOverlay = ReviewEditOverlay.DATE }
                                                    .padding(horizontal = 7.dp, vertical = 4.dp),
                                            ) {
                                                Text(
                                                    text = activeItem.detectedDateIso.ifBlank { "Set Date" },
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = content,
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .border(1.dp, content.copy(alpha = 0.4f), RoundedCornerShape(4.dp))
                                                    .lightClickable { editOverlay = ReviewEditOverlay.TITLE }
                                                    .padding(horizontal = 7.dp, vertical = 4.dp),
                                            ) {
                                                Text(
                                                    text = activeItem.title.ifBlank { "Add Title" },
                                                    fontSize = 11.sp,
                                                    color = content.copy(alpha = if (activeItem.title.isBlank()) 0.6f else 1f),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                                                    .lightClickable { viewModel.retryItem(activeItem.id) }
                                                    .padding(horizontal = 7.dp, vertical = 4.dp),
                                            ) {
                                                Text(
                                                    text = "Retry",
                                                    fontSize = 11.sp,
                                                    color = content,
                                                )
                                            }
                                        }

                                        Spacer(modifier = Modifier.height(5.dp))

                                        // Scrollable transcription body (tap to open Split Photo + Keyboard Editor)
                                        val bodyScroll = rememberScrollState()
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth()
                                                .border(1.dp, content.copy(alpha = 0.35f), RoundedCornerShape(6.dp))
                                                .lightClickable {
                                                    if (activeItem.status != PendingTranscriptionStatus.TRANSCRIBING) {
                                                        editOverlay = ReviewEditOverlay.BODY
                                                    }
                                                }
                                                .padding(8.dp),
                                        ) {
                                            when (activeItem.status) {
                                                PendingTranscriptionStatus.QUEUED -> {
                                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                                        LightText(
                                                            text = "Waiting in transcription queue…",
                                                            variant = LightTextVariant.Detail,
                                                            lighten = true,
                                                        )
                                                    }
                                                }
                                                PendingTranscriptionStatus.TRANSCRIBING -> {
                                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                                        LightText(
                                                            text = "Reading handwriting & date…",
                                                            variant = LightTextVariant.Detail,
                                                            lighten = true,
                                                        )
                                                    }
                                                }
                                                PendingTranscriptionStatus.FAILED -> {
                                                    Column(
                                                        modifier = Modifier
                                                            .fillMaxSize()
                                                            .verticalScroll(bodyScroll),
                                                        verticalArrangement = Arrangement.Center,
                                                    ) {
                                                        LightText(
                                                            text = activeItem.errorMessage.ifBlank { "Transcription failed." },
                                                            variant = LightTextVariant.Detail,
                                                        )
                                                        Spacer(modifier = Modifier.height(6.dp))
                                                        LightText(
                                                            text = "Tap Retry above or tap here to type manually.",
                                                            variant = LightTextVariant.Detail,
                                                            lighten = true,
                                                        )
                                                    }
                                                }
                                                PendingTranscriptionStatus.READY -> {
                                                    Column(
                                                        modifier = Modifier
                                                            .fillMaxSize()
                                                            .verticalScroll(bodyScroll),
                                                    ) {
                                                        LightText(
                                                            text = activeItem.transcribedText.ifBlank { "(Tap to edit text)" },
                                                            variant = LightTextVariant.Paragraph,
                                                        )
                                                    }
                                                }
                                            }
                                        }

                                        Spacer(modifier = Modifier.height(6.dp))

                                        // Action bar: Confirm & Next | Edit | Skip | Delete
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(bottom = 8.dp),
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            val canConfirm = activeItem.status == PendingTranscriptionStatus.READY ||
                                                activeItem.transcribedText.isNotBlank()
                                            Box(
                                                modifier = Modifier
                                                    .weight(1.7f)
                                                    .background(
                                                        if (canConfirm) content else content.copy(alpha = 0.25f),
                                                        RoundedCornerShape(5.dp),
                                                    )
                                                    .lightClickable {
                                                        if (canConfirm) viewModel.confirmItem(activeItem)
                                                    }
                                                    .padding(vertical = 10.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = if (readyCount > 1) "Confirm & Next" else "Confirm",
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = bg,
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .weight(0.9f)
                                                    .border(1.dp, content.copy(alpha = 0.6f), RoundedCornerShape(5.dp))
                                                    .lightClickable { editOverlay = ReviewEditOverlay.BODY }
                                                    .padding(vertical = 10.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(text = "Edit", fontSize = 12.sp, color = content)
                                            }
                                            if (items.size > 1) {
                                                Box(
                                                    modifier = Modifier
                                                        .weight(0.8f)
                                                        .border(1.dp, content.copy(alpha = 0.45f), RoundedCornerShape(5.dp))
                                                        .lightClickable { viewModel.skipToNext(activeItem.id) }
                                                        .padding(vertical = 10.dp),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Text(text = "Skip", fontSize = 12.sp, color = content)
                                                }
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .weight(0.75f)
                                                    .border(1.dp, content.copy(alpha = 0.45f), RoundedCornerShape(5.dp))
                                                    .lightClickable { viewModel.discardItem(activeItem) }
                                                    .padding(vertical = 10.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(text = "Del", fontSize = 12.sp, color = content)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Confirm All bulk approval overlay
                if (confirmAllPrompt) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(bg.copy(alpha = 0.94f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp)
                                .border(1.5.dp, content.copy(alpha = 0.85f), RoundedCornerShape(8.dp))
                                .background(bg, RoundedCornerShape(8.dp))
                                .padding(16.dp),
                        ) {
                            LightText(
                                text = "Confirm all $readyCount ready transcription${if (readyCount == 1) "" else "s"}?",
                                variant = LightTextVariant.Subheading,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            LightText(
                                text = "Each page will be saved as a dated journal entry with its original photo attached.",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                            )
                            Spacer(modifier = Modifier.height(14.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .border(1.dp, content.copy(alpha = 0.6f), RoundedCornerShape(5.dp))
                                        .lightClickable { viewModel.requestConfirmAll(false) }
                                        .padding(vertical = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    LightText(text = "Cancel", variant = LightTextVariant.Detail)
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1.2f)
                                        .background(content, RoundedCornerShape(5.dp))
                                        .lightClickable { viewModel.confirmAllReady() }
                                        .padding(vertical = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "Confirm All",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = bg,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Interactive zoomable & pannable journal page photo pane.
 * Supports pinch-to-zoom (1×–5×), drag pan, and double-tap zoom toggle (1× ↔ 2.5×).
 */
@Composable
private fun ZoomableReviewPhotoPane(
    file: File,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background
    var bitmap by remember(file.absolutePath) { mutableStateOf<ImageBitmap?>(null) }
    var scale by remember(file.absolutePath) { mutableFloatStateOf(1f) }
    var offset by remember(file.absolutePath) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(file.absolutePath) {
        bitmap = withContext(Dispatchers.IO) { decodeScaledBitmap(file, maxEdge = 2000) }
    }

    Box(
        modifier = modifier
            .background(bg)
            .clipToBounds(),
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(file.absolutePath) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.2f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                }
                            },
                        )
                    }
                    .pointerInput(file.absolutePath) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val nextScale = (scale * zoom).coerceIn(1f, 5.5f)
                            scale = nextScale
                            offset = if (nextScale > 1.05f) offset + pan else Offset.Zero
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = bmp,
                    contentDescription = "Journal page photo",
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
                LightText(text = "Loading photo…", variant = LightTextVariant.Detail, lighten = true)
            }
        }

        // Compact floating controls (Reset zoom + Full/Shrink toggle)
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (scale > 1.1f) {
                Box(
                    modifier = Modifier
                        .background(bg.copy(alpha = 0.86f), RoundedCornerShape(4.dp))
                        .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                        .lightClickable {
                            scale = 1f
                            offset = Offset.Zero
                        }
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                ) {
                    Text(text = "1×", fontSize = 10.sp, color = content)
                }
            }
            Box(
                modifier = Modifier
                    .background(bg.copy(alpha = 0.86f), RoundedCornerShape(4.dp))
                    .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                    .lightClickable(onClick = onToggleExpand)
                    .padding(horizontal = 7.dp, vertical = 3.dp),
            ) {
                Text(text = if (isExpanded) "Done" else "Zoom", fontSize = 10.sp, color = content)
            }
        }
    }
}

/**
 * Split-screen Transcription Editor: keeps the zoomable/pannable photo live in the top pane
 * right above the scrollable LightOS text editor & embedded LP3 keyboard so users can inspect
 * handwriting while correcting words.
 */
@Composable
private fun SplitPhotoBodyEditor(
    photoFile: File,
    state: TextFieldState,
    keyboardOptionsFlow: StateFlow<KeyboardOptions>,
    vibrator: LightVibrator,
    isForeground: Boolean = true,
    onSave: (String) -> Unit,
    onBack: (String) -> Unit,
) {
    val content = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background
    val edgePad = 10.dp

    val keyboardViewModel = rememberJournalKeyboardViewModel(
        state = state,
        singleLine = false,
        initialCaps = false,
        autoCapitalize = true,
        keyboardOptionsFlow = keyboardOptionsFlow,
        vibrator = vibrator,
        onReturn = {},
        editorKey = "split-review-${photoFile.name}",
    )

    val textStr = state.text.toString()
    val cursorIndex = state.selection.min.coerceIn(0, textStr.length)
    val scrollState = rememberScrollState()
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var viewportHeightPx by remember { mutableIntStateOf(0) }
    var cursorVisible by remember { mutableStateOf(true) }
    var fullPhoto by remember { mutableStateOf(false) }

    LaunchedEffect(textStr, cursorIndex, isForeground) {
        if (!isForeground) {
            cursorVisible = false
            return@LaunchedEffect
        }
        cursorVisible = true
        while (true) {
            delay(550L)
            cursorVisible = !cursorVisible
        }
    }

    LaunchedEffect(textStr.length, cursorIndex, textLayout, viewportHeightPx) {
        val layout = textLayout ?: return@LaunchedEffect
        if (viewportHeightPx <= 0) return@LaunchedEffect
        val safePos = cursorIndex.coerceIn(0, layout.layoutInput.text.length)
        val rect = layout.getCursorRect(safePos)
        val curScroll = scrollState.value
        val pad = 24
        if (rect.bottom.roundToInt() + pad > curScroll + viewportHeightPx) {
            scrollState.scrollTo((rect.bottom.roundToInt() + pad - viewportHeightPx).coerceAtLeast(0))
        } else if (rect.top.roundToInt() - pad < curScroll) {
            scrollState.scrollTo((rect.top.roundToInt() - pad).coerceAtLeast(0))
        }
    }

    val bodyStyle = lightScaledTextStyle(LightThemeTokens.typography.paragraph, content)

    if (fullPhoto) {
        ZoomableReviewPhotoPane(
            file = photoFile,
            isExpanded = true,
            onToggleExpand = { fullPhoto = false },
            modifier = Modifier.fillMaxSize(),
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bg),
    ) {
        // Top: Live zoomable photo of the handwritten page
        ZoomableReviewPhotoPane(
            file = photoFile,
            isExpanded = false,
            onToggleExpand = { fullPhoto = true },
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.45f)
                .border(0.5.dp, content.copy(alpha = 0.35f)),
        )

        // Middle: Full-width scrollable editable transcription right above keyboard
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.55f)
                .onSizeChanged { viewportHeightPx = it.height },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val startPos = down.position
                            var moved = false
                            var draggedHorizontally = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    if (!moved) {
                                        val layout = textLayout
                                        if (layout != null) {
                                            val localX = (startPos.x - 10.dp.toPx()).coerceAtLeast(0f)
                                            val localY = (startPos.y - 6.dp.toPx()).coerceAtLeast(0f)
                                            val pos = if (localY > layout.size.height) {
                                                state.text.length
                                            } else {
                                                layout.getOffsetForPosition(Offset(localX, localY))
                                            }
                                            state.edit { selection = TextRange(pos.coerceIn(0, length)) }
                                        }
                                    }
                                    break
                                }
                                val dx = abs(change.position.x - startPos.x)
                                val dy = abs(change.position.y - startPos.y)
                                if (dx > viewConfiguration.touchSlop || dy > viewConfiguration.touchSlop) {
                                    moved = true
                                    if (!draggedHorizontally && dx > dy * 1.6f) {
                                        draggedHorizontally = true
                                    }
                                }
                                if (draggedHorizontally) {
                                    val layout = textLayout
                                    if (layout != null) {
                                        val localX = (change.position.x - 10.dp.toPx()).coerceAtLeast(0f)
                                        val localY = (change.position.y - 6.dp.toPx()).coerceAtLeast(0f)
                                        val pos = layout.getOffsetForPosition(Offset(localX, localY))
                                        state.edit { selection = TextRange(pos.coerceIn(0, length)) }
                                    }
                                }
                            }
                        }
                    }
                    .padding(horizontal = edgePad, vertical = 6.dp),
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    BasicText(
                        text = textStr,
                        style = bodyStyle,
                        onTextLayout = { textLayout = it },
                        softWrap = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (cursorVisible) {
                        textLayout?.let { layout ->
                            val safePos = cursorIndex.coerceIn(0, layout.layoutInput.text.length)
                            val rect = layout.getCursorRect(safePos)
                            Box(
                                modifier = Modifier
                                    .offset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
                                    .width(2.dp)
                                    .height(with(LocalDensity.current) { rect.height.toDp().coerceAtLeast(15.dp) })
                                    .background(content),
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }

        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(content.copy(alpha = 0.35f)),
        )

        LightEmbeddedLp3Keyboard(
            viewModel = keyboardViewModel,
            additionalBottomHeight = 4.5f.gridUnitsAsDp(),
            bottomBar = {
                LightBottomBar(
                    items = listOf(
                        LightBarButton.Text(
                            text = "Back",
                            onClick = { onBack(state.text.toString()) },
                        ),
                        LightBarButton.Text(
                            text = "Done",
                            onClick = { onSave(state.text.toString()) },
                        ),
                    ),
                )
            },
        )
    }
}
