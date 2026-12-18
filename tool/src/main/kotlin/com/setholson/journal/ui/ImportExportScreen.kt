package com.setholson.journal.ui

import android.Manifest
import android.view.KeyEvent
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.size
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
import com.setholson.journal.data.BackupSummary
import com.setholson.journal.data.JournalDashboardStatus
import com.setholson.journal.data.JournalEntryPoint
import com.setholson.journal.data.JournalGitHubSync
import com.setholson.journal.data.JournalRepository
import com.setholson.journal.data.JournalUsbSync
import com.setholson.journal.data.PhotoTranscriptionQueue
import com.setholson.journal.data.TranscriptionService
import com.setholson.journal.data.WifiJournalServer
import com.setholson.journal.model.ImportReport
import com.setholson.journal.model.JournalSettings
import com.setholson.journal.model.PendingTranscription
import com.setholson.journal.model.PendingTranscriptionStatus
import com.thelightphone.sdk.LightMedia
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.shared.asKotlinResult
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ImportExportViewModel(
    private val repository: JournalRepository,
    private val media: LightMedia,
) : LightViewModel<Unit>() {

    private val _serverUrl = MutableStateFlow<String?>(null)
    val serverUrl: StateFlow<String?> = _serverUrl.asStateFlow()

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    private val _reports = MutableStateFlow<List<ImportReport>>(emptyList())
    val reports: StateFlow<List<ImportReport>> = _reports.asStateFlow()

    private val _showAlbumImport = MutableStateFlow(false)
    val showAlbumImport: StateFlow<Boolean> = _showAlbumImport.asStateFlow()

    private val _albumImages = MutableStateFlow<List<LightMedia.Item.Image>>(emptyList())
    val albumImages: StateFlow<List<LightMedia.Item.Image>> = _albumImages.asStateFlow()

    private val _albumNeedsPermission = MutableStateFlow(false)
    val albumNeedsPermission: StateFlow<Boolean> = _albumNeedsPermission.asStateFlow()

    private val _albumLoading = MutableStateFlow(false)
    val albumLoading: StateFlow<Boolean> = _albumLoading.asStateFlow()

    suspend fun decodeAlbumThumbnail(item: LightMedia.Item.Image): ImageBitmap? =
        runCatching { media.decodeImage(item) }.getOrNull()

    private val _selectedImageIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedImageIds: StateFlow<Set<Long>> = _selectedImageIds.asStateFlow()

    private val _hasTranscriptionKey = MutableStateFlow(false)
    val hasTranscriptionKey: StateFlow<Boolean> = _hasTranscriptionKey.asStateFlow()

    private val _backupSummary = MutableStateFlow(BackupSummary())
    val backupSummary: StateFlow<BackupSummary> = _backupSummary.asStateFlow()

    private val _settings = MutableStateFlow(JournalSettings())
    val settings: StateFlow<JournalSettings> = _settings.asStateFlow()

    private val _isGitHubSyncing = MutableStateFlow(false)
    val isGitHubSyncing: StateFlow<Boolean> = _isGitHubSyncing.asStateFlow()

    private val _isRepairing = MutableStateFlow(false)
    val isRepairing: StateFlow<Boolean> = _isRepairing.asStateFlow()

    private val _repairSummary = MutableStateFlow<String?>(null)
    val repairSummary: StateFlow<String?> = _repairSummary.asStateFlow()

    val pendingTranscriptions: StateFlow<List<PendingTranscription>> = PhotoTranscriptionQueue.items
    val isQueueProcessing: StateFlow<Boolean> = PhotoTranscriptionQueue.isProcessing

    private val _dashboardStatus = MutableStateFlow(JournalDashboardStatus())
    val dashboardStatus: StateFlow<JournalDashboardStatus> = _dashboardStatus.asStateFlow()

    private val _isDashboardSyncing = MutableStateFlow(false)
    val isDashboardSyncing: StateFlow<Boolean> = _isDashboardSyncing.asStateFlow()

    private var usbListenerStarted = false

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        PhotoTranscriptionQueue.ensureLoaded(repository)
        if (!usbListenerStarted) {
            usbListenerStarted = true
            viewModelScope.launch {
                JournalEntryPoint.usbUpdateCount.collect { tick ->
                    if (tick > 0L) {
                        _backupSummary.value = repository.getBackupSummary()
                        _dashboardStatus.value = JournalUsbSync.getDashboardStatus(repository)
                        _status.value = "Updated from Light Phone Dashboard."
                    }
                }
            }
        }
        viewModelScope.launch {
            val usb = JournalUsbSync.syncWithDashboard(repository)
            if (usb.anythingImported) {
                val parts = buildList {
                    if (usb.entriesImported > 0) add("${usb.entriesImported} entries")
                    if (usb.entriesRepaired > 0) add("${usb.entriesRepaired} relinked")
                    if (usb.photosQueuedForOcr > 0) add("${usb.photosQueuedForOcr} OCR photo(s)")
                }.joinToString(", ")
                if (parts.isNotEmpty()) {
                    _status.value = "Dashboard import: $parts"
                }
            }
            val currentSettings = repository.getSettings()
            _settings.value = currentSettings
            _hasTranscriptionKey.value = TranscriptionService.isConfigured(currentSettings)
            _backupSummary.value = repository.getBackupSummary()
            _dashboardStatus.value = JournalUsbSync.getDashboardStatus(repository)
        }
    }

    fun syncDashboardNow() {
        if (_isDashboardSyncing.value) return
        viewModelScope.launch {
            _isDashboardSyncing.value = true
            try {
                val usb = JournalUsbSync.syncWithDashboard(repository)
                _backupSummary.value = repository.getBackupSummary()
                val dash = JournalUsbSync.getDashboardStatus(repository)
                _dashboardStatus.value = dash
                _status.value = if (usb.anythingImported) {
                    val parts = buildList {
                        if (usb.entriesImported > 0) add("${usb.entriesImported} entries")
                        if (usb.entriesRepaired > 0) add("${usb.entriesRepaired} relinked")
                        if (usb.photosQueuedForOcr > 0) add("${usb.photosQueuedForOcr} OCR photo(s)")
                    }.joinToString(", ")
                    if (parts.isNotEmpty()) "Restored from Dashboard: $parts" else "Dashboard backup synced."
                } else {
                    "Synced ${dash.entryCount} entries for Light Phone Dashboard."
                }
            } finally {
                _isDashboardSyncing.value = false
            }
        }
    }

    fun repairAndCleanJournal() {
        if (_isRepairing.value) return
        viewModelScope.launch {
            _isRepairing.value = true
            _status.value = "Cleaning up duplicates & relinking voice memos…"
            runCatching {
                JournalUsbSync.processUsbImportFolder(repository)
                repository.repairAndCleanImportedJournal()
            }.onSuccess { report ->
                val line = report.toSummaryLine()
                _repairSummary.value = line
                _status.value = line
                _backupSummary.value = repository.getBackupSummary()
            }.onFailure { err ->
                _status.value = "Repair failed: ${err.message ?: "Unknown error"}"
            }
            _isRepairing.value = false
        }
    }

    private val wifiServer = WifiJournalServer(
        repository = repository,
        onImportComplete = { report ->
            _reports.value = listOf(report) + _reports.value
            if (report.sourceLabel == "Auto-Transcribe Queue") {
                _status.value = "Queued ${report.photosImported} photo(s) for auto-transcription!"
            } else {
                val extras = buildList {
                    if (report.photosImported > 0) add("${report.photosImported} photos")
                    if (report.audioImported > 0) add("${report.audioImported} voice")
                }.joinToString(", ")
                _status.value = buildString {
                    append("Imported ${report.entriesImported} entries")
                    if (extras.isNotEmpty()) append(" ($extras)")
                }
            }
            viewModelScope.launch {
                _backupSummary.value = repository.getBackupSummary()
            }
        },
        onConfigSaved = { msg ->
            _status.value = msg
            viewModelScope.launch {
                val currentSettings = repository.getSettings()
                _settings.value = currentSettings
                _hasTranscriptionKey.value = TranscriptionService.isConfigured(currentSettings)
                _backupSummary.value = repository.getBackupSummary()
            }
        },
    )

    fun syncGitHubNow() {
        if (_isGitHubSyncing.value) return
        viewModelScope.launch {
            val currentSettings = repository.getSettings()
            if (!JournalGitHubSync.isConfigured(currentSettings)) {
                _status.value = "Set Repo & Token first (or paste via Wi-Fi Transfer)."
                return@launch
            }
            _isGitHubSyncing.value = true
            _status.value = "Syncing with GitHub…"
            val result = JournalGitHubSync.sync(repository, currentSettings)
            _isGitHubSyncing.value = false
            result.onSuccess { summary ->
                _status.value = "GitHub: ${summary.toShortLine()}"
                _settings.value = repository.getSettings()
                _backupSummary.value = repository.getBackupSummary()
            }.onFailure { err ->
                _status.value = "GitHub sync failed: ${err.message ?: "Check connection"}"
            }
        }
    }

    fun updateGitHubRepo(raw: String) {
        viewModelScope.launch {
            val updated = repository.getSettings().copy(
                githubRepo = JournalGitHubSync.normalizeRepoSlug(raw),
            )
            repository.saveSettings(updated)
            _settings.value = updated
            _status.value = if (updated.githubRepo.isBlank()) "Cleared GitHub repo." else "Repo: ${updated.githubRepo}"
        }
    }

    fun updateGitHubToken(raw: String) {
        viewModelScope.launch {
            val cleaned = JournalGitHubSync.sanitizeToken(raw)
            val updated = repository.getSettings().copy(githubToken = cleaned)
            repository.saveSettings(updated)
            _settings.value = updated
            _status.value = if (cleaned.isBlank()) {
                "Cleared GitHub token."
            } else {
                "Token saved (${JournalGitHubSync.maskToken(cleaned)}, ${cleaned.length} chars)."
            }
        }
    }

    fun toggleGitHubAutoSync() {
        viewModelScope.launch {
            val cur = repository.getSettings()
            val updated = cur.copy(githubAutoSync = !cur.githubAutoSync)
            repository.saveSettings(updated)
            _settings.value = updated
            _status.value = if (updated.githubAutoSync) "Auto-sync on launch enabled." else "Auto-sync on launch paused."
        }
    }

    fun startServer() {
        val result = wifiServer.start()
        result.onSuccess { url ->
            _serverUrl.value = url
            _status.value = null
        }.onFailure { err ->
            _serverUrl.value = null
            _status.value = err.message ?: "Connect to Wi-Fi."
        }
    }

    fun stopServer() {
        wifiServer.stop()
        _serverUrl.value = null
    }

    fun openAlbumConsolidation(requestPermission: () -> Unit) {
        stopServer()
        _showAlbumImport.value = true
        _selectedImageIds.value = emptySet()
        loadAlbumConsolidation(requestPermissionIfMissing = requestPermission)
    }

    fun refreshAlbumIfOpen() {
        if (_showAlbumImport.value) {
            loadAlbumConsolidation(requestPermissionIfMissing = null)
        }
    }

    private fun loadAlbumConsolidation(requestPermissionIfMissing: (() -> Unit)?) {
        viewModelScope.launch {
            _albumLoading.value = true
            _hasTranscriptionKey.value = TranscriptionService.isConfigured(repository.getSettings())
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
            val imgs = withContext(Dispatchers.IO) {
                runCatching { media.loadImages(limit = 150).items }.getOrDefault(emptyList())
            }
            _albumImages.value = imgs
            _albumLoading.value = false
        }
    }

    fun closeAlbumConsolidation() {
        _showAlbumImport.value = false
    }

    fun toggleAlbumImage(id: Long) {
        val cur = _selectedImageIds.value
        _selectedImageIds.value = if (id in cur) cur - id else cur + id
    }

    fun toggleSelectAllAlbumImages() {
        val allIds = _albumImages.value.map { it.id }.toSet()
        _selectedImageIds.value = if (_selectedImageIds.value.size == allIds.size) emptySet() else allIds
    }

    fun enqueueSelectedAlbumPhotosForTranscription(onQueued: () -> Unit) {
        val chosen = _albumImages.value.filter { it.id in _selectedImageIds.value }
        if (chosen.isEmpty()) return
        viewModelScope.launch {
            _showAlbumImport.value = false
            _status.value = "Queuing ${chosen.size} photo(s) for auto-transcription…"
            val savedPairs = mutableListOf<Pair<String, String>>()
            for (img in chosen) {
                val rel = media.readItem(img) { stream ->
                    val ext = img.name.substringAfterLast('.', "jpg")
                    repository.copyPhotoStream(stream, ext)
                }
                if (rel != null) savedPairs += rel to img.name
            }
            if (savedPairs.isNotEmpty()) {
                PhotoTranscriptionQueue.enqueuePhotos(repository, savedPairs)
                _status.value = "Queued ${savedPairs.size} page(s) — auto-transcribing!"
                onQueued()
            } else {
                _status.value = "Import failed."
            }
        }
    }

    fun importSelectedAlbumPhotos(onCreated: (Long) -> Unit) {
        val chosen = _albumImages.value.filter { it.id in _selectedImageIds.value }
        if (chosen.isEmpty()) return
        viewModelScope.launch {
            _showAlbumImport.value = false
            _status.value = "Importing ${chosen.size} photo(s)…"
            val saved = mutableListOf<String>()
            for (img in chosen) {
                val rel = media.readItem(img) { stream ->
                    val ext = img.name.substringAfterLast('.', "jpg")
                    repository.copyPhotoStream(stream, ext)
                }
                if (rel != null) saved += rel
            }
            if (saved.isNotEmpty()) {
                val newId = repository.createPhysicalJournalEntry(
                    title = "Journal Pages (${saved.size})",
                    notes = "",
                    dateIso = null,
                    location = repository.getSettings().defaultCity,
                    photoFileNames = saved,
                )
                _status.value = "Saved ${saved.size} page(s)."
                onCreated(newId)
            } else {
                _status.value = "Import failed."
            }
        }
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        stopServer()
        super.onScreenHide(screen)
    }

    override fun onAppPause() {
        stopServer()
        super.onAppPause()
    }

    override fun onCleared() {
        stopServer()
        super.onCleared()
    }
}

private enum class GitHubEditField {
    REPO,
    TOKEN,
}

class ImportExportScreen(
    private val sealedActivity: SealedLightActivity,
) : LightScreen<Unit, ImportExportViewModel>(sealedActivity) {

    private val repository = JournalRepository.open(lightContext)
    private val isForegroundFlow = MutableStateFlow(true)

    override val viewModelClass: Class<ImportExportViewModel>
        get() = ImportExportViewModel::class.java

    override fun createViewModel() = ImportExportViewModel(repository, lightContext.media)

    private val resumeTickFlow = MutableStateFlow(0)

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

    @Composable
    override fun Content() {
        val photoPermissionLauncher = rememberPermissionRequestLauncher(Manifest.permission.READ_MEDIA_IMAGES)
        val resumeTick by resumeTickFlow.collectAsState()
        val isForeground by isForegroundFlow.collectAsState()
        val themeColors by LightThemeController.colors.collectAsState()
        val serverUrl by viewModel.serverUrl.collectAsState()
        val status by viewModel.status.collectAsState()
        val reports by viewModel.reports.collectAsState()
        val showAlbum by viewModel.showAlbumImport.collectAsState()
        val albumImages by viewModel.albumImages.collectAsState()
        val albumNeedsPermission by viewModel.albumNeedsPermission.collectAsState()
        val albumLoading by viewModel.albumLoading.collectAsState()
        val selectedIds by viewModel.selectedImageIds.collectAsState()
        var gitHubEditField by remember { mutableStateOf<GitHubEditField?>(null) }
        val textFieldState = rememberTextFieldState("")
        val keyboardOptionsFlow = rememberKeyboardOptions()

        LaunchedEffect(resumeTick) {
            viewModel.refreshAlbumIfOpen()
        }
        val hasTranscriptionKey by viewModel.hasTranscriptionKey.collectAsState()
        val backupSummary by viewModel.backupSummary.collectAsState()
        val dashboardStatus by viewModel.dashboardStatus.collectAsState()
        val isDashboardSyncing by viewModel.isDashboardSyncing.collectAsState()
        val settings by viewModel.settings.collectAsState()
        val isGitHubSyncing by viewModel.isGitHubSyncing.collectAsState()
        val isRepairing by viewModel.isRepairing.collectAsState()
        val repairSummary by viewModel.repairSummary.collectAsState()
        val pendingTranscriptions by viewModel.pendingTranscriptions.collectAsState()
        val isQueueProcessing by viewModel.isQueueProcessing.collectAsState()

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val startPad = 10.dp
            val sidePad = 4.dp
            val ghReady = JournalGitHubSync.isConfigured(settings)

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .then(
                        if (gitHubEditField == null) {
                            Modifier.swipeToBack {
                                if (showAlbum) viewModel.closeAlbumConsolidation() else goBack()
                            }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                when (gitHubEditField) {
                    GitHubEditField.REPO -> {
                        JournalCenteredInputComposer(
                            title = "GitHub Repo (owner/repo)",
                            state = textFieldState,
                            keyboardOptionsFlow = keyboardOptionsFlow,
                            vibrator = sealedActivity.vibrator,
                            submitLabel = "Save",
                            placeholder = "username/journal-backup",
                            initialCaps = false,
                            onSubmit = { text ->
                                gitHubEditField = null
                                viewModel.updateGitHubRepo(text)
                            },
                            onBack = { gitHubEditField = null },
                            editorKey = "github-repo",
                            isForeground = isForeground,
                        )
                    }
                    GitHubEditField.TOKEN -> {
                        JournalCenteredInputComposer(
                            title = "GitHub Token",
                            state = textFieldState,
                            keyboardOptionsFlow = keyboardOptionsFlow,
                            vibrator = sealedActivity.vibrator,
                            submitLabel = "Save",
                            placeholder = "ghp_… or github_pat_…",
                            initialCaps = false,
                            onSubmit = { text ->
                                gitHubEditField = null
                                viewModel.updateGitHubToken(text)
                            },
                            onBack = { gitHubEditField = null },
                            editorKey = "github-token",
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
                        center = LightTopBarCenter.Text("Sync, Backup & Import"),
                        modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
                    )

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = startPad),
                    ) {
                        Spacer(modifier = Modifier.height(6.dp))

                        status?.let { msg ->
                            LightText(
                                text = msg,
                                variant = LightTextVariant.Detail,
                                modifier = Modifier.padding(end = sidePad, bottom = 10.dp),
                            )
                        }

                        if (pendingTranscriptions.isNotEmpty()) {
                            val ready = pendingTranscriptions.count { it.status == PendingTranscriptionStatus.READY }
                            val total = pendingTranscriptions.size
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = sidePad, bottom = 12.dp)
                                    .background(content, RoundedCornerShape(6.dp))
                                    .lightClickable {
                                        viewModel.stopServer()
                                        navigateTo(screenFactory = { act -> TranscriptionReviewScreen(act) })
                                    }
                                    .padding(horizontal = 10.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = if (isQueueProcessing) {
                                        "Transcribing… $ready/$total ready"
                                    } else {
                                        "$total transcription${if (total == 1) "" else "s"} to review"
                                    },
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = bg,
                                )
                                Text(
                                    text = "Review →",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = bg,
                                )
                            }
                        }

                        LightText(
                            text = "LIGHT PHONE DASHBOARD & CLOUD BACKUP",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                        )

                        val dashMediaMb = String.format(
                            java.util.Locale.US,
                            "%.1f MB",
                            dashboardStatus.totalMediaBytes / (1024.0 * 1024.0),
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = sidePad, bottom = 14.dp)
                                .border(
                                    1.dp,
                                    content.copy(alpha = if (dashboardStatus.hasPendingImport) 0.9f else 0.45f),
                                    RoundedCornerShape(6.dp),
                                )
                                .padding(12.dp),
                        ) {
                            val syncedDetail = buildString {
                                append("${dashboardStatus.entryCount} entries · ${dashboardStatus.photoCount} photos · ${dashboardStatus.audioCount} memos ($dashMediaMb)")
                                if (dashboardStatus.hasPendingImport) {
                                    append(" · Import ready")
                                } else {
                                    dashboardStatus.lastSyncedEpochMs?.let { ts ->
                                        val fmt = java.text.SimpleDateFormat("MMM d, h:mm a", java.util.Locale.US)
                                        append(" · Synced ${fmt.format(java.util.Date(ts))}")
                                    }
                                }
                            }
                            LightText(
                                text = syncedDetail,
                                variant = LightTextVariant.Detail,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            LightText(
                                text = "Open Light Phone Dashboard (Tool Manager → Journal) to export a full .zip backup, browse entries & media, or upload a backup into Restore / Import. Automatically included in LightOS Cloud Backups.",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(
                                        if (dashboardStatus.hasPendingImport) {
                                            Modifier.background(content, RoundedCornerShape(5.dp))
                                        } else {
                                            Modifier.border(1.dp, content.copy(alpha = 0.7f), RoundedCornerShape(5.dp))
                                        },
                                    )
                                    .lightClickable { viewModel.syncDashboardNow() }
                                    .padding(vertical = 9.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = when {
                                        isDashboardSyncing -> "Syncing…"
                                        dashboardStatus.hasPendingImport -> "Import Now"
                                        else -> "Sync Dashboard Backup"
                                    },
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (dashboardStatus.hasPendingImport) bg else content,
                                )
                            }
                        }

                        LightText(
                            text = "GITHUB CLOUD SYNC (CELLULAR & WI-FI)",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = sidePad, bottom = 14.dp)
                                .border(1.dp, content.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
                                .padding(12.dp),
                        ) {
                            if (ghReady) {
                                val cleanTok = JournalGitHubSync.sanitizeToken(settings.githubToken)
                                LightText(
                                    text = "Repo: ${JournalGitHubSync.normalizeRepoSlug(settings.githubRepo)}",
                                    variant = LightTextVariant.Detail,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                LightText(
                                    text = "Token: ${JournalGitHubSync.maskToken(cleanTok)} (${cleanTok.length} chars)",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                )
                                if (settings.githubLastSyncStatus.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(2.dp))
                                    LightText(
                                        text = "Last: ${settings.githubLastSyncStatus}",
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                    )
                                }
                                Spacer(modifier = Modifier.height(10.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(content, RoundedCornerShape(5.dp))
                                        .lightClickable { viewModel.syncGitHubNow() }
                                        .padding(vertical = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (isGitHubSyncing) "Syncing…" else "Sync Now",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = bg,
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(5.dp))
                                            .lightClickable { viewModel.toggleGitHubAutoSync() }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LightText(
                                            text = if (settings.githubAutoSync) "Auto: On" else "Auto: Off",
                                            variant = LightTextVariant.Detail,
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(5.dp))
                                            .lightClickable {
                                                textFieldState.setTextAndPlaceCursorAtEnd(settings.githubRepo)
                                                gitHubEditField = GitHubEditField.REPO
                                            }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LightText(text = "Edit Repo", variant = LightTextVariant.Detail)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(5.dp))
                                            .lightClickable {
                                                textFieldState.setTextAndPlaceCursorAtEnd("")
                                                gitHubEditField = GitHubEditField.TOKEN
                                            }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LightText(text = "Edit Token", variant = LightTextVariant.Detail)
                                    }
                                }
                            } else {
                                LightText(
                                    text = "Sync journal entries as Markdown to a private GitHub repo over cellular or Wi-Fi — write from any laptop browser anytime.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(5.dp))
                                            .lightClickable {
                                                textFieldState.setTextAndPlaceCursorAtEnd(settings.githubRepo)
                                                gitHubEditField = GitHubEditField.REPO
                                            }
                                            .padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LightText(
                                            text = if (settings.githubRepo.isBlank()) "Set Repo" else "Repo ✓",
                                            variant = LightTextVariant.Detail,
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(5.dp))
                                            .lightClickable {
                                                textFieldState.setTextAndPlaceCursorAtEnd(settings.githubToken)
                                                gitHubEditField = GitHubEditField.TOKEN
                                            }
                                            .padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LightText(
                                            text = if (settings.githubToken.isBlank()) "Set Token" else "Token ✓",
                                            variant = LightTextVariant.Detail,
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                LightText(
                                    text = "Tip: Start Wi-Fi Browser below to paste your token from a laptop in 5 seconds.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                )
                            }
                        }

                        LightText(
                            text = "WI-FI BROWSER EDITOR & BACKUP",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                        )

                        val mediaMb = String.format(java.util.Locale.US, "%.1f MB", backupSummary.totalMediaBytes / (1024.0 * 1024.0))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = sidePad)
                                .border(1.dp, content.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
                                .padding(12.dp),
                        ) {
                            LightText(
                                text = "${backupSummary.entryCount} entries · ${backupSummary.photoCount} photos · ${backupSummary.audioCount} memos ($mediaMb)",
                                variant = LightTextVariant.Detail,
                                modifier = Modifier.padding(bottom = 6.dp),
                            )
                            if (serverUrl != null) {
                                LightText(
                                    text = "Open in your computer browser on the same Wi-Fi to write/edit live, paste GitHub sync token, or download Complete Backup (.zip):",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = serverUrl!!,
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = content,
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .border(1.dp, content.copy(alpha = 0.7f), RoundedCornerShape(5.dp))
                                        .lightClickable { viewModel.stopServer() }
                                        .padding(vertical = 9.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    LightText(text = "Stop Server", variant = LightTextVariant.Detail)
                                }
                            } else {
                                LightText(
                                    text = "Live laptop browser editor, easy GitHub token paste, 1-click Complete Backup (.zip), and Day One / photo imports.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(content, RoundedCornerShape(5.dp))
                                        .lightClickable { viewModel.startServer() }
                                        .padding(vertical = 11.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "Start Wi-Fi Browser",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = bg,
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                        LightText(
                            text = "REPAIR & CLEAN UP IMPORTS",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = sidePad, bottom = 14.dp)
                                .border(1.dp, content.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
                                .padding(12.dp),
                        ) {
                            LightText(
                                text = repairSummary ?: "Removes duplicate imports, splits any giant combined export entry, and relinks voice memos & photos to their proper entries.",
                                variant = LightTextVariant.Detail,
                                lighten = repairSummary == null,
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(content, RoundedCornerShape(5.dp))
                                    .lightClickable { viewModel.repairAndCleanJournal() }
                                    .padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (isRepairing) "Repairing…" else "Clean Up & Repair Journal",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = bg,
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))
                        LightText(
                            text = "PHONE ALBUM",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = sidePad)
                                .border(1.dp, content.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
                                .padding(12.dp),
                        ) {
                            LightText(
                                text = "Combine notebook photos into an entry.",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(1.dp, content.copy(alpha = 0.7f), RoundedCornerShape(5.dp))
                                    .lightClickable {
                                    viewModel.openAlbumConsolidation {
                                        photoPermissionLauncher?.launch()
                                    }
                                }
                                    .padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                LightText(text = "Select Photos", variant = LightTextVariant.Paragraph)
                            }
                        }

                        if (reports.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(16.dp))
                            LightText(
                                text = "IMPORTED",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                            )
                            reports.forEach { r ->
                                val parts = buildList {
                                    add("${r.entriesImported} entries")
                                    if (r.photosImported > 0) add("${r.photosImported} photos")
                                    if (r.audioImported > 0) add("${r.audioImported} voice")
                                }.joinToString(", ")
                                LightText(
                                    text = "• ${r.sourceLabel}: $parts",
                                    variant = LightTextVariant.Detail,
                                    modifier = Modifier.padding(end = sidePad, bottom = 5.dp),
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(18.dp))
                    }
                }

                if (showAlbum) {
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
                                LightText(text = "Select Photos (${selectedIds.size})", variant = LightTextVariant.Subheading)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (albumImages.isNotEmpty()) {
                                        Box(
                                            modifier = Modifier
                                                .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                                                .lightClickable { viewModel.toggleSelectAllAlbumImages() }
                                                .padding(horizontal = 8.dp, vertical = 4.dp),
                                        ) {
                                            LightText(
                                                text = if (selectedIds.size == albumImages.size) "Clear" else "All",
                                                variant = LightTextVariant.Detail,
                                            )
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .border(1.dp, content.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                            .lightClickable { viewModel.closeAlbumConsolidation() }
                                            .padding(horizontal = 9.dp, vertical = 4.dp),
                                    ) {
                                        LightText(text = "Cancel", variant = LightTextVariant.Detail)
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
                                        text = "Allow Photo Album permission to import photos from your Light Phone camera.",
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
                                            val checked = img.id in selectedIds
                                            var thumb by remember(img.id) { mutableStateOf<ImageBitmap?>(null) }
                                            LaunchedEffect(img.id) {
                                                thumb = viewModel.decodeAlbumThumbnail(img)
                                            }
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .lightClickable { viewModel.toggleAlbumImage(img.id) }
                                                    .padding(vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(48.dp)
                                                        .clip(RoundedCornerShape(4.dp))
                                                        .border(
                                                            width = if (checked) 2.dp else 1.dp,
                                                            color = content.copy(alpha = if (checked) 1f else 0.25f),
                                                            shape = RoundedCornerShape(4.dp),
                                                        ),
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
                                                LightText(
                                                    text = if (checked) "[✓] ${img.name}" else "[ ] ${img.name}",
                                                    variant = LightTextVariant.Paragraph,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                            HorizontalDivider(thickness = 0.5.dp, color = content.copy(alpha = 0.16f))
                                        }
                                    }
                                Spacer(modifier = Modifier.height(8.dp))
                                if (hasTranscriptionKey) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .weight(1.4f)
                                                .background(if (selectedIds.isNotEmpty()) content else bg, RoundedCornerShape(6.dp))
                                                .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                                                .lightClickable {
                                                    if (selectedIds.isNotEmpty()) {
                                                        viewModel.enqueueSelectedAlbumPhotosForTranscription {
                                                            navigateTo(screenFactory = { act ->
                                                                TranscriptionReviewScreen(act)
                                                            })
                                                        }
                                                    }
                                                }
                                                .padding(vertical = 11.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = "Auto-Transcribe (${selectedIds.size})",
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = if (selectedIds.isNotEmpty()) bg else content,
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .weight(0.9f)
                                                .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                                                .lightClickable {
                                                    if (selectedIds.isNotEmpty()) {
                                                        viewModel.importSelectedAlbumPhotos { newId ->
                                                            navigateTo(screenFactory = { act ->
                                                                EntryEditorScreen(act, entryId = newId)
                                                            })
                                                        }
                                                    }
                                                }
                                                .padding(vertical = 11.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = "Photos Only",
                                                fontSize = 12.sp,
                                                color = content,
                                            )
                                        }
                                    }
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(if (selectedIds.isNotEmpty()) content else bg, RoundedCornerShape(6.dp))
                                            .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                                            .lightClickable {
                                                viewModel.importSelectedAlbumPhotos { newId ->
                                                    navigateTo(screenFactory = { act ->
                                                        EntryEditorScreen(act, entryId = newId)
                                                    })
                                                }
                                            }
                                            .padding(vertical = 11.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "Create Entry (${selectedIds.size})",
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (selectedIds.isNotEmpty()) bg else content,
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
            }
        }
    }
}
