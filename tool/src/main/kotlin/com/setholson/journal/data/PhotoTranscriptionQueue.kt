package com.setholson.journal.data

import com.setholson.journal.model.PendingTranscription
import com.setholson.journal.model.PendingTranscriptionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Process-scoped background worker for batch physical journal photo auto-transcription.
 *
 * The moment photos are uploaded via Wi-Fi or picked from the Phone Album, they are persisted
 * into `pending_transcriptions` and auto-transcribed sequentially in the background (with
 * automatic handwritten-date extraction and transient retry). Completed items wait in the
 * Review Queue so the user can compare side-by-side with the zoomable photo, edit if needed,
 * or bulk-approve with Confirm All.
 */
object PhotoTranscriptionQueue {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _items = MutableStateFlow<List<PendingTranscription>>(emptyList())
    val items: StateFlow<List<PendingTranscription>> = _items.asStateFlow()

    private val _isProcessing = MutableStateFlow(false)
    val isProcessing: StateFlow<Boolean> = _isProcessing.asStateFlow()

    private var workerJob: Job? = null
    private var activeRepository: JournalRepository? = null

    fun ensureLoaded(repository: JournalRepository) {
        activeRepository = repository
        scope.launch {
            val all = repository.getAllPendingTranscriptions()
            // Reset any item that was interrupted mid-transcription on an app restart
            var needsWorker = false
            val normalized = all.map { item ->
                if (item.status == PendingTranscriptionStatus.TRANSCRIBING) {
                    needsWorker = true
                    val reset = item.copy(status = PendingTranscriptionStatus.QUEUED)
                    repository.savePendingTranscription(reset)
                    reset
                } else {
                    if (item.status == PendingTranscriptionStatus.QUEUED) needsWorker = true
                    item
                }
            }
            _items.value = normalized
            if (needsWorker) {
                kickWorker(repository)
            }
        }
    }

    /**
     * Persists a batch of `(savedPhotoFileName, originalFileName)` pairs and immediately
     * begins background auto-transcription.
     */
    suspend fun enqueuePhotos(
        repository: JournalRepository,
        photos: List<Pair<String, String>>,
    ): Int {
        if (photos.isEmpty()) return 0
        activeRepository = repository
        val now = System.currentTimeMillis()
        photos.forEachIndexed { idx, (savedName, origName) ->
            repository.savePendingTranscription(
                PendingTranscription(
                    photoFileName = savedName,
                    originalFileName = origName,
                    status = PendingTranscriptionStatus.QUEUED,
                    detectedDateIso = TranscriptionService.extractDateIsoFromText(origName).orEmpty(),
                    createdAtEpochMs = now + idx,
                ),
            )
        }
        refreshFromDb(repository)
        kickWorker(repository)
        return photos.size
    }

    suspend fun updateDraft(
        repository: JournalRepository,
        id: Long,
        dateIso: String,
        title: String,
        transcribedText: String,
    ) {
        val current = _items.value.firstOrNull { it.id == id }
            ?: repository.getPendingTranscriptionById(id)
            ?: return
        val updated = current.copy(
            detectedDateIso = dateIso.trim(),
            title = title.trim(),
            transcribedText = transcribedText,
            status = if (current.status == PendingTranscriptionStatus.FAILED && transcribedText.isNotBlank()) {
                PendingTranscriptionStatus.READY
            } else {
                current.status
            },
        )
        repository.savePendingTranscription(updated)
        refreshFromDb(repository)
    }

    suspend fun confirmItem(repository: JournalRepository, id: Long): Long? {
        val entryId = repository.confirmPendingTranscription(id)
        refreshFromDb(repository)
        return entryId
    }

    suspend fun confirmAllReady(repository: JournalRepository): Int {
        val count = repository.confirmAllReadyTranscriptions()
        refreshFromDb(repository)
        return count
    }

    suspend fun discardItem(repository: JournalRepository, id: Long) {
        repository.discardPendingTranscription(id)
        refreshFromDb(repository)
    }

    fun retryItem(repository: JournalRepository, id: Long) {
        activeRepository = repository
        scope.launch {
            val existing = repository.getPendingTranscriptionById(id) ?: return@launch
            repository.savePendingTranscription(
                existing.copy(
                    status = PendingTranscriptionStatus.QUEUED,
                    errorMessage = "",
                ),
            )
            refreshFromDb(repository)
            kickWorker(repository)
        }
    }

    fun retryAllFailed(repository: JournalRepository) {
        activeRepository = repository
        scope.launch {
            val all = repository.getAllPendingTranscriptions()
            var requeued = false
            for (item in all) {
                if (item.status == PendingTranscriptionStatus.FAILED) {
                    repository.savePendingTranscription(
                        item.copy(status = PendingTranscriptionStatus.QUEUED, errorMessage = ""),
                    )
                    requeued = true
                }
            }
            refreshFromDb(repository)
            if (requeued) kickWorker(repository)
        }
    }

    private suspend fun refreshFromDb(repository: JournalRepository) {
        _items.value = repository.getAllPendingTranscriptions()
    }

    @Synchronized
    private fun kickWorker(repository: JournalRepository) {
        if (workerJob?.isActive == true) return
        workerJob = scope.launch {
            _isProcessing.value = true
            try {
                while (isActive) {
                    val all = repository.getAllPendingTranscriptions()
                    _items.value = all
                    val next = all.firstOrNull { it.status == PendingTranscriptionStatus.QUEUED }
                        ?: break

                    val settings = repository.getSettings()
                    if (!TranscriptionService.isConfigured(settings)) {
                        // Mark all queued items clearly if API key isn't set yet
                        val missingKeyMsg = "Add a Gemini or OpenAI key in Settings or Wi-Fi Import."
                        all.filter { it.status == PendingTranscriptionStatus.QUEUED }.forEach { queued ->
                            repository.savePendingTranscription(
                                queued.copy(
                                    status = PendingTranscriptionStatus.FAILED,
                                    errorMessage = missingKeyMsg,
                                ),
                            )
                        }
                        refreshFromDb(repository)
                        break
                    }

                    val working = next.copy(
                        status = PendingTranscriptionStatus.TRANSCRIBING,
                        errorMessage = "",
                    )
                    repository.savePendingTranscription(working)
                    refreshFromDb(repository)

                    val photoFile = repository.getPhotoFile(working.photoFileName)
                    val result = try {
                        var attempt = TranscriptionService.transcribeJournalPhotoWithDate(
                            file = photoFile,
                            originalFileName = working.originalFileName,
                            settings = settings,
                        )
                        // One gentle retry for transient network / rate-limit errors
                        if (attempt is StructuredPhotoTranscriptionResult.Error && !attempt.missingKey) {
                            delay(1_800L)
                            attempt = TranscriptionService.transcribeJournalPhotoWithDate(
                                file = photoFile,
                                originalFileName = working.originalFileName,
                                settings = settings,
                            )
                        }
                        attempt
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        StructuredPhotoTranscriptionResult.Error(
                            e.message?.take(120) ?: "Transcription failed.",
                        )
                    }

                    // Re-read in case user deleted the item while OCR was in flight
                    val latest = repository.getPendingTranscriptionById(working.id) ?: continue
                    when (val r = result) {
                        is StructuredPhotoTranscriptionResult.Success -> {
                            repository.savePendingTranscription(
                                latest.copy(
                                    status = PendingTranscriptionStatus.READY,
                                    detectedDateIso = r.payload.dateIso ?: latest.detectedDateIso,
                                    title = latest.title.ifBlank { r.payload.title },
                                    transcribedText = r.payload.body,
                                    errorMessage = "",
                                ),
                            )
                        }
                        is StructuredPhotoTranscriptionResult.Error -> {
                            repository.savePendingTranscription(
                                latest.copy(
                                    status = PendingTranscriptionStatus.FAILED,
                                    errorMessage = r.message,
                                ),
                            )
                        }
                    }
                    refreshFromDb(repository)
                    // Small pacing pause to stay polite on Gemini free-tier RPM limits
                    delay(350L)
                }
            } finally {
                _isProcessing.value = false
                refreshFromDb(repository)
            }
        }
    }
}
