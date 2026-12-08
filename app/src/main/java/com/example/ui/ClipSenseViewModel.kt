package com.example.ui

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.VideoIntelligenceService
import com.example.data.AnalysisStore
import com.example.media.MediaCollectionException
import com.example.media.MediaCollector
import com.example.model.ChatTurn
import com.example.model.VideoAnalysis
import com.example.model.VideoSourceType
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

sealed interface ProcessingState {
    data object Idle : ProcessingState
    data class Collecting(val status: String) : ProcessingState
    data class Analyzing(val status: String, val streamedChars: Int) : ProcessingState
    data class Error(val message: String) : ProcessingState
}

enum class LibraryFilter(val label: String) {
    ALL("All"),
    STARRED("Starred"),
    URL("Links"),
    DRIVE("Drive"),
    DEVICE("Device")
}

class ClipSenseViewModel(
    private val store: AnalysisStore,
    private val mediaCollector: MediaCollector,
    private val aiService: VideoIntelligenceService,
    private val currentUserId: String
) : ViewModel() {

    val analysesState: StateFlow<UiState<List<VideoAnalysis>>> = store.observeAnalyses()
        .map<List<VideoAnalysis>, UiState<List<VideoAnalysis>>> { UiState.Success(it) }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing analyses", rootError)
            emit(UiState.Error(rootError.message ?: "Failed to load saved analyses."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UiState.Loading
        )

    private val _processingState = MutableStateFlow<ProcessingState>(ProcessingState.Idle)
    val processingState: StateFlow<ProcessingState> = _processingState.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedFilter = MutableStateFlow(LibraryFilter.ALL)
    val selectedFilter: StateFlow<LibraryFilter> = _selectedFilter.asStateFlow()

    private val _pendingOpenAnalysisId = MutableStateFlow<String?>(null)
    val pendingOpenAnalysisId: StateFlow<String?> = _pendingOpenAnalysisId.asStateFlow()

    private val _chatHistoryMap = MutableStateFlow<Map<String, List<ChatTurn>>>(emptyMap())
    val chatHistoryMap: StateFlow<Map<String, List<ChatTurn>>> = _chatHistoryMap.asStateFlow()

    private val _isChatLoading = MutableStateFlow(false)
    val isChatLoading: StateFlow<Boolean> = _isChatLoading.asStateFlow()

    private val _chatError = MutableStateFlow<String?>(null)
    val chatError: StateFlow<String?> = _chatError.asStateFlow()

    private var activeJob: Job? = null

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSelectedFilter(filter: LibraryFilter) {
        _selectedFilter.value = filter
    }

    fun consumePendingOpenAnalysisId() {
        _pendingOpenAnalysisId.value = null
    }

    fun dismissProcessingError() {
        if (_processingState.value is ProcessingState.Error) {
            _processingState.value = ProcessingState.Idle
        }
    }

    fun cancelActiveProcessing() {
        activeJob?.cancel()
        activeJob = null
        _processingState.value = ProcessingState.Idle
    }

    fun analyzeFromLink(rawUrl: String) {
        if (rawUrl.isBlank()) {
            _processingState.value = ProcessingState.Error("Please paste a video link first.")
            return
        }
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            runIngestionAndAnalysis {
                mediaCollector.collectFromLink(rawUrl) { status ->
                    _processingState.value = ProcessingState.Collecting(status)
                }
            }
        }
    }

    fun analyzeFromUri(uri: Uri) {
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            runIngestionAndAnalysis {
                mediaCollector.collectFromUri(uri) { status ->
                    _processingState.value = ProcessingState.Collecting(status)
                }
            }
        }
    }

    private suspend fun runIngestionAndAnalysis(
        collectBlock: suspend () -> com.example.media.PreparedMediaPayload
    ) {
        _processingState.value = ProcessingState.Collecting("Preparing media source...")
        try {
            val payload = collectBlock()
            _processingState.value = ProcessingState.Analyzing(
                status = "Transcribing audio & analyzing video...",
                streamedChars = 0
            )
            val parsed = aiService.analyzeMedia(payload) { chars ->
                _processingState.value = ProcessingState.Analyzing(
                    status = "Detecting wordings & compiling sense...",
                    streamedChars = chars
                )
            }

            val toSave = VideoAnalysis(
                userId = currentUserId,
                title = parsed.title,
                sourceType = payload.sourceType.name,
                sourceLabel = payload.sourceLabel,
                sourceUrl = payload.sourceUrl,
                durationLabel = payload.durationLabel,
                language = parsed.language,
                toneAndMood = parsed.toneAndMood,
                summary = parsed.summary,
                compiledSense = parsed.compiledSense,
                feedback = parsed.feedback,
                fullTranscript = parsed.fullTranscript,
                detectedWordings = parsed.detectedWordings,
                transcriptSegments = parsed.transcriptSegments,
                actionItems = parsed.actionItems,
                userNotes = "",
                starred = false
            )

            val saveResult = store.createAnalysis(toSave)
            saveResult.fold(
                onSuccess = { createdId ->
                    _processingState.value = ProcessingState.Idle
                    _pendingOpenAnalysisId.value = createdId
                },
                onFailure = { error ->
                    _processingState.value = ProcessingState.Error(
                        error.localizedMessage ?: "Analysis succeeded, but saving to your library failed."
                    )
                }
            )
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "AI analysis timed out", e)
            _processingState.value = ProcessingState.Error(
                "Analysis timed out. Please try a shorter clip or check your connection."
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: MediaCollectionException) {
            Log.w(TAG, "Media collection issue: ${e.message}")
            _processingState.value = ProcessingState.Error(e.message ?: "Unable to collect media.")
        } catch (e: Exception) {
            Log.e(TAG, "Video analysis failed", e)
            _processingState.value = ProcessingState.Error(
                e.localizedMessage ?: "Could not analyze this recording. Please try again."
            )
        }
    }

    fun observeSingleAnalysis(analysisId: String): Flow<UiState<VideoAnalysis?>> =
        store.observeAnalysis(analysisId)
            .map<VideoAnalysis?, UiState<VideoAnalysis?>> { UiState.Success(it) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val rootError = firestoreError ?: error
                emit(UiState.Error(rootError.message ?: "Failed to load analysis."))
            }

    fun toggleStar(analysis: VideoAnalysis) {
        viewModelScope.launch {
            store.updateAnalysisMeta(
                analysisId = analysis.id,
                title = analysis.title,
                userNotes = analysis.userNotes,
                starred = !analysis.starred
            )
        }
    }

    fun saveTitleAndNotes(analysis: VideoAnalysis, newTitle: String, newNotes: String) {
        viewModelScope.launch {
            store.updateAnalysisMeta(
                analysisId = analysis.id,
                title = newTitle,
                userNotes = newNotes,
                starred = analysis.starred
            )
        }
    }

    fun deleteAnalysis(analysisId: String, onDeleted: () -> Unit = {}) {
        viewModelScope.launch {
            val res = store.deleteAnalysis(analysisId)
            if (res.isSuccess) {
                onDeleted()
            }
        }
    }

    fun askFollowUpQuestion(analysis: VideoAnalysis, question: String) {
        val trimmed = question.trim()
        if (trimmed.isEmpty() || _isChatLoading.value) return

        val existing = _chatHistoryMap.value[analysis.id].orEmpty()
        val withUserTurn = existing + ChatTurn(isUser = true, text = trimmed)
        _chatHistoryMap.value = _chatHistoryMap.value + (analysis.id to withUserTurn)
        _isChatLoading.value = true
        _chatError.value = null

        viewModelScope.launch {
            try {
                val reply = aiService.askFollowUp(analysis, existing, trimmed)
                val updated = withUserTurn + ChatTurn(isUser = false, text = reply)
                _chatHistoryMap.value = _chatHistoryMap.value + (analysis.id to updated)
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Follow-up chat timed out", e)
                _chatError.value = "Response timed out. Please try again."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Follow-up chat failed", e)
                _chatError.value = e.localizedMessage ?: "Failed to answer question."
            } finally {
                _isChatLoading.value = false
            }
        }
    }

    fun filterAnalyses(
        items: List<VideoAnalysis>,
        query: String,
        filter: LibraryFilter
    ): List<VideoAnalysis> {
        val q = query.trim().lowercase()
        return items.filter { item ->
            val matchesFilter = when (filter) {
                LibraryFilter.ALL -> true
                LibraryFilter.STARRED -> item.starred
                LibraryFilter.URL -> item.resolvedSourceType == VideoSourceType.URL
                LibraryFilter.DRIVE -> item.resolvedSourceType == VideoSourceType.DRIVE
                LibraryFilter.DEVICE -> item.resolvedSourceType == VideoSourceType.DEVICE
            }
            if (!matchesFilter) return@filter false
            if (q.isEmpty()) return@filter true

            item.title.lowercase().contains(q) ||
                item.summary.lowercase().contains(q) ||
                item.fullTranscript.lowercase().contains(q) ||
                item.sourceLabel.lowercase().contains(q) ||
                item.detectedWordings.any { it.phrase.lowercase().contains(q) }
        }
    }

    private companion object {
        const val TAG = "ClipSenseVM"
        const val STOP_TIMEOUT_MILLIS = 5000L
    }
}
