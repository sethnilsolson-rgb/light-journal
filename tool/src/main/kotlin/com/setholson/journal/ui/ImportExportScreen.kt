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
import com.setholson.journal.data.WifiJournalServer
import com.setholson.journal.db.JournalDatabase
import com.setholson.journal.model.ImportReport
import com.thelightphone.sdk.LightMedia
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.buildDatabase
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

    private val _selectedImageIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedImageIds: StateFlow<Set<Long>> = _selectedImageIds.asStateFlow()

    private val wifiServer = WifiJournalServer(
        repository = repository,
        onImportComplete = { report ->
            _reports.value = listOf(report) + _reports.value
            _status.value = "Imported ${report.entriesImported} entries, ${report.photosImported} photos (${report.sourceLabel})."
        },
    )

    fun startServer() {
        val result = wifiServer.start()
        result.onSuccess { url ->
            _serverUrl.value = url
            _status.value = "Wi-Fi Server running. Open this URL on your computer or other phone."
        }.onFailure { err ->
            _serverUrl.value = null
            _status.value = err.message ?: "Could not start Wi-Fi server."
        }
    }

    fun stopServer() {
        wifiServer.stop()
        _serverUrl.value = null
    }

    fun openAlbumConsolidation() {
        stopServer()
        _showAlbumImport.value = true
        _selectedImageIds.value = emptySet()
        viewModelScope.launch {
            val imgs = withContext(Dispatchers.IO) {
                runCatching { media.loadImages(limit = 60).items }.getOrDefault(emptyList())
            }
            _albumImages.value = imgs
        }
    }

    fun closeAlbumConsolidation() {
        _showAlbumImport.value = false
    }

    fun toggleAlbumImage(id: Long) {
        val cur = _selectedImageIds.value
        _selectedImageIds.value = if (id in cur) cur - id else cur + id
    }

    fun importSelectedAlbumPhotos(onCreated: (Long) -> Unit) {
        val chosen = _albumImages.value.filter { it.id in _selectedImageIds.value }
        if (chosen.isEmpty()) return
        viewModelScope.launch {
            _showAlbumImport.value = false
            _status.value = "Importing ${chosen.size} physical journal page(s)..."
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
                    title = "Physical Journal (${saved.size} ${if (saved.size == 1) "page" else "pages"})",
                    notes = "",
                    dateIso = null,
                    location = repository.getSettings().defaultCity,
                    photoFileNames = saved,
                )
                _status.value = "Saved ${saved.size} page(s) as a journal entry!"
                onCreated(newId)
            } else {
                _status.value = "Could not import selected photos."
            }
        }
    }

    // Battery saver: always shut down Wi-Fi server when leaving screen or sleeping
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

class ImportExportScreen(
    sealedActivity: SealedLightActivity,
) : LightScreen<Unit, ImportExportViewModel>(sealedActivity) {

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

    override val viewModelClass: Class<ImportExportViewModel>
        get() = ImportExportViewModel::class.java

    override fun createViewModel() = ImportExportViewModel(repository, lightContext.media)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val serverUrl by viewModel.serverUrl.collectAsState()
        val status by viewModel.status.collectAsState()
        val reports by viewModel.reports.collectAsState()
        val showAlbum by viewModel.showAlbumImport.collectAsState()
        val albumImages by viewModel.albumImages.collectAsState()
        val selectedIds by viewModel.selectedImageIds.collectAsState()

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val bg = LightThemeTokens.colors.background
            val sidePad = 1.5f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .swipeToBack {
                        if (showAlbum) viewModel.closeAlbumConsolidation() else goBack()
                    },
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    LightTopBar(
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.BACK,
                            onClick = { goBack() },
                        ),
                        center = LightTopBarCenter.Text("Import & Backup"),
                        modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
                    )

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = sidePad),
                    ) {
                        Spacer(modifier = Modifier.height(6.dp))

                        status?.let { msg ->
                            LightText(
                                text = msg,
                                variant = LightTextVariant.Detail,
                                modifier = Modifier.padding(end = sidePad, bottom = 10.dp),
                            )
                        }

                        // 1. Wi-Fi Import & Backup Server (Day One, Notes, Physical Photos)
                        LightText(
                            text = "1. DAY ONE, NOTES & SCANS (WI-FI)",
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
                            if (serverUrl != null) {
                                LightText(text = "Open in browser on same Wi-Fi:", variant = LightTextVariant.Detail, lighten = true)
                                Spacer(modifier = Modifier.height(4.dp))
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
                                    LightText(text = "Stop Wi-Fi Server", variant = LightTextVariant.Detail)
                                }
                            } else {
                                LightText(
                                    text = "Transfer Day One (.zip / .json with photos), Markdown/Text notes, or physical journal scans from your computer—or download a full backup.",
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
                                        text = "Start Wi-Fi Import Server",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = bg,
                                    )
                                }
                            }
                        }

                        // 2. Direct Phone Camera / Album Consolidation
                        Spacer(modifier = Modifier.height(18.dp))
                        LightText(
                            text = "2. PHYSICAL JOURNAL FROM PHONE ALBUM",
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
                                text = "Snap photos of handwritten notebook pages with your Light Phone camera, then combine them into a dated journal entry here.",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(1.dp, content.copy(alpha = 0.7f), RoundedCornerShape(5.dp))
                                    .lightClickable { viewModel.openAlbumConsolidation() }
                                    .padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                LightText(text = "Select Pages from Album", variant = LightTextVariant.Paragraph)
                            }
                        }

                        if (reports.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(18.dp))
                            LightText(
                                text = "SESSION IMPORTS",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = sidePad, bottom = 6.dp),
                            )
                            reports.forEach { r ->
                                LightText(
                                    text = "• ${r.sourceLabel}: ${r.entriesImported} entries, ${r.photosImported} photos (${r.skippedDuplicates} dupes skipped)",
                                    variant = LightTextVariant.Detail,
                                    modifier = Modifier.padding(end = sidePad, bottom = 5.dp),
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(18.dp))
                    }
                }

                // Multi-Select Phone Album Overlay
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
                                LightText(text = "Pick Journal Pages (${selectedIds.size})", variant = LightTextVariant.Subheading)
                                Box(
                                    modifier = Modifier
                                        .border(1.dp, content.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                        .lightClickable { viewModel.closeAlbumConsolidation() }
                                        .padding(horizontal = 9.dp, vertical = 4.dp),
                                ) {
                                    LightText(text = "Cancel", variant = LightTextVariant.Detail)
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            if (albumImages.isEmpty()) {
                                LightText(
                                    text = "No images found in phone album.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                )
                            } else {
                                LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                    albumImages.forEach { img ->
                                        val checked = img.id in selectedIds
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .lightClickable { viewModel.toggleAlbumImage(img.id) }
                                                .padding(vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            LightText(
                                                text = if (checked) "[✓] ${img.name}" else "[ ] ${img.name}",
                                                variant = LightTextVariant.Paragraph,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                        HorizontalDivider(thickness = 0.5.dp, color = content.copy(alpha = 0.16f))
                                    }
                                }
                                Spacer(modifier = Modifier.height(8.dp))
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
                                        text = "Create Entry (${selectedIds.size} selected)",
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
