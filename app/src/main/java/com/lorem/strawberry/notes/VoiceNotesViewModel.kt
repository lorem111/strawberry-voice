package com.lorem.strawberry.notes

import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lorem.strawberry.chat.VoiceNoteEntity
import com.lorem.strawberry.conversation.ConversationOrchestrator
import com.lorem.strawberry.core.AudioFocusController
import com.lorem.strawberry.core.ChatTurn
import com.lorem.strawberry.core.SpeechInput
import com.lorem.strawberry.core.SpeechState
import com.lorem.strawberry.di.EngineRegistry
import com.lorem.strawberry.network.ConnectivityObserver
import com.lorem.strawberry.telemetry.ActivationTelemetry
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

data class VoiceNotesUiState(
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val recordingElapsedMs: Long = 0L,
    val committedTranscript: String = "",
    val livePartial: String = "",
    val selectedNoteId: Long? = null,
    val isCleaningUp: Boolean = false,
    val error: String? = null
) {
    val liveTranscript: String
        get() = VoiceNoteFormatter.appendSegment(committedTranscript, livePartial)

    val hasActiveDraft: Boolean
        get() = isRecording || isPaused || committedTranscript.isNotBlank()
}

@HiltViewModel
class VoiceNotesViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val voiceNoteStore: VoiceNoteStore,
    private val speech: SpeechInput,
    private val orchestrator: ConversationOrchestrator,
    private val audioFocus: AudioFocusController,
    private val engineRegistry: EngineRegistry,
    private val connectivityObserver: ConnectivityObserver,
    private val activationTelemetry: ActivationTelemetry
) : ViewModel() {

    companion object {
        private const val KEY_DRAFT_TRANSCRIPT = "voice_note_draft_transcript"
        private const val KEY_DRAFT_ELAPSED_MS = "voice_note_draft_elapsed_ms"
        private const val KEY_DRAFT_PAUSED = "voice_note_draft_paused"

        private val SILENT_RESTART_BACKOFF_MS = longArrayOf(250L, 500L, 1_000L, 1_500L)
    }

    val notes: StateFlow<List<VoiceNoteEntity>> = voiceNoteStore.notes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val audioLevel: StateFlow<Float> = speech.audioLevel

    private val _uiState = MutableStateFlow(
        VoiceNotesUiState(
            isPaused = savedStateHandle.get<Boolean>(KEY_DRAFT_PAUSED) == true,
            recordingElapsedMs = savedStateHandle.get<Long>(KEY_DRAFT_ELAPSED_MS) ?: 0L,
            committedTranscript = savedStateHandle.get<String>(KEY_DRAFT_TRANSCRIPT).orEmpty()
        )
    )
    val uiState: StateFlow<VoiceNotesUiState> = _uiState.asStateFlow()

    private var timerJob: Job? = null
    private var speechCollectorJob: Job? = null
    private var partialCollectorJob: Job? = null
    private var restartJob: Job? = null
    private var cleanupJob: Job? = null
    private var recordingStartElapsedMs: Long = 0L
    private var ownsSpeechSession: Boolean = false
    private var silentRestartCount: Int = 0

    fun selectNote(noteId: Long?) {
        _uiState.update { it.copy(selectedNoteId = noteId, error = null) }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    fun startRecording() {
        if (_uiState.value.isRecording) return
        beginListeningSession(existingTranscript = "", priorElapsedMs = 0L)
    }

    /** Open the brain-dump draft pane in paused/typing mode for quiet environments. */
    fun startTypedDraft() {
        releaseSpeechSession()
        _uiState.update {
            it.copy(
                isRecording = false,
                isPaused = true,
                recordingElapsedMs = 0L,
                committedTranscript = "",
                livePartial = "",
                selectedNoteId = null,
                error = null
            )
        }
        persistDraftToSavedState(transcript = "", elapsedMs = 0L, paused = true)
    }

    /** Edit the in-progress draft transcript while paused. */
    fun updateDraftTranscript(text: String) {
        if (_uiState.value.isRecording) return
        _uiState.update { it.copy(committedTranscript = text, livePartial = "", error = null) }
        persistDraftToSavedState(
            transcript = text,
            elapsedMs = _uiState.value.recordingElapsedMs,
            paused = _uiState.value.isPaused
        )
    }

    /** Resume appending onto an already-captured draft after pausing or a transient mic error. */
    fun resumeRecordingDraft() {
        if (_uiState.value.isRecording) return
        val existing = _uiState.value.liveTranscript
        val priorElapsed = _uiState.value.recordingElapsedMs
        beginListeningSession(existingTranscript = existing, priorElapsedMs = priorElapsed)
    }

    /**
     * Cleanly pause an active recording (e.g. when the app moves to background on ON_STOP or
     * loses audio focus), stopping the mic and freezing the timer while preserving captured text.
     */
    fun pauseRecording() {
        val state = _uiState.value
        if (!state.isRecording) return
        val preserved = VoiceNoteFormatter.appendSegment(
            state.committedTranscript,
            state.livePartial.ifBlank { speech.partialResults.value }
        )
        val elapsedMs = if (recordingStartElapsedMs > 0L) {
            (SystemClock.elapsedRealtime() - recordingStartElapsedMs).coerceAtLeast(state.recordingElapsedMs)
        } else {
            state.recordingElapsedMs
        }
        releaseSpeechSession()
        _uiState.update {
            it.copy(
                isRecording = false,
                isPaused = true,
                recordingElapsedMs = elapsedMs,
                committedTranscript = preserved,
                livePartial = ""
            )
        }
        persistDraftToSavedState(transcript = preserved, elapsedMs = elapsedMs, paused = true)
    }

    private fun beginListeningSession(existingTranscript: String, priorElapsedMs: Long) {
        stopRecordingJobs()
        silentRestartCount = 0
        ownsSpeechSession = true
        orchestrator.setExternalSpeechConsumerActive(true)
        audioFocus.requestForListening {
            // If an incoming phone call steals focus, preserve captured text by pausing cleanly
            pauseRecording()
        }
        speech.resetState()

        recordingStartElapsedMs = SystemClock.elapsedRealtime() - priorElapsedMs
        _uiState.update {
            it.copy(
                isRecording = true,
                isPaused = false,
                recordingElapsedMs = priorElapsedMs,
                committedTranscript = existingTranscript,
                livePartial = "",
                selectedNoteId = null,
                error = null
            )
        }
        persistDraftToSavedState(transcript = existingTranscript, elapsedMs = priorElapsedMs, paused = true)

        timerJob = viewModelScope.launch {
            while (isActive) {
                delay(250L)
                val elapsed = (SystemClock.elapsedRealtime() - recordingStartElapsedMs).coerceAtLeast(0L)
                _uiState.update { state ->
                    if (state.isRecording) state.copy(recordingElapsedMs = elapsed) else state
                }
            }
        }

        partialCollectorJob = viewModelScope.launch {
            speech.partialResults.collect { partial ->
                if (_uiState.value.isRecording) {
                    if (partial.isNotBlank()) silentRestartCount = 0
                    _uiState.update { it.copy(livePartial = partial) }
                }
            }
        }

        speechCollectorJob = viewModelScope.launch {
            speech.state.collect { speechState ->
                if (!_uiState.value.isRecording) return@collect
                when (speechState) {
                    is SpeechState.Result -> {
                        silentRestartCount = 0
                        val segment = speechState.text.trim()
                        val updatedTranscript = VoiceNoteFormatter.appendSegment(
                            _uiState.value.committedTranscript,
                            segment
                        )
                        _uiState.update { state ->
                            state.copy(
                                committedTranscript = updatedTranscript,
                                livePartial = ""
                            )
                        }
                        persistDraftToSavedState(
                            transcript = updatedTranscript,
                            elapsedMs = _uiState.value.recordingElapsedMs,
                            paused = true
                        )
                        speech.resetState()
                        scheduleSilentDictationRestart(delayMs = 120L)
                    }
                    is SpeechState.Idle -> {
                        // Breath or thinking pause hit the silence window: silently re-arm with
                        // bounded backoff so quiet pauses don't churn the recognizer rapidly.
                        val idx = silentRestartCount.coerceAtMost(SILENT_RESTART_BACKOFF_MS.lastIndex)
                        val backoffMs = SILENT_RESTART_BACKOFF_MS[idx]
                        silentRestartCount = (silentRestartCount + 1).coerceAtMost(SILENT_RESTART_BACKOFF_MS.size)
                        scheduleSilentDictationRestart(delayMs = backoffMs)
                    }
                    is SpeechState.Listening -> {
                        restartJob?.cancel()
                    }
                    is SpeechState.Error -> {
                        val preserved = _uiState.value.liveTranscript
                        val elapsed = _uiState.value.recordingElapsedMs
                        releaseSpeechSession()
                        _uiState.update {
                            it.copy(
                                isRecording = false,
                                isPaused = true,
                                committedTranscript = preserved,
                                livePartial = "",
                                error = ConversationOrchestrator.sanitizeUserError(speechState.message)
                            )
                        }
                        persistDraftToSavedState(transcript = preserved, elapsedMs = elapsed, paused = true)
                    }
                }
            }
        }

        speech.startListening(dictationMode = true)
    }

    private fun scheduleSilentDictationRestart(delayMs: Long) {
        restartJob?.cancel()
        restartJob = viewModelScope.launch {
            delay(delayMs)
            if (_uiState.value.isRecording && ownsSpeechSession && speech.state.value !is SpeechState.Listening) {
                speech.startListeningSilent(dictationMode = true)
            }
        }
    }

    fun saveRecording() {
        val state = _uiState.value
        val combined = VoiceNoteFormatter.appendSegment(
            state.committedTranscript,
            state.livePartial.ifBlank { speech.partialResults.value }
        )
        val elapsedMs = if (state.isRecording && recordingStartElapsedMs > 0L) {
            (SystemClock.elapsedRealtime() - recordingStartElapsedMs).coerceAtLeast(state.recordingElapsedMs)
        } else {
            state.recordingElapsedMs
        }

        releaseSpeechSession()

        if (combined.isBlank()) {
            clearSavedDraft()
            _uiState.update {
                it.copy(
                    isRecording = false,
                    isPaused = false,
                    recordingElapsedMs = 0L,
                    committedTranscript = "",
                    livePartial = "",
                    error = "Nothing was captured — tap Record and try again."
                )
            }
            return
        }

        viewModelScope.launch {
            try {
                val saved = voiceNoteStore.saveNote(
                    transcript = combined,
                    durationMs = elapsedMs
                )
                clearSavedDraft()
                activationTelemetry.trackVoiceNoteSaved(elapsedMs)
                _uiState.update {
                    it.copy(
                        isRecording = false,
                        isPaused = false,
                        recordingElapsedMs = 0L,
                        committedTranscript = "",
                        livePartial = "",
                        selectedNoteId = saved.id,
                        error = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                persistDraftToSavedState(transcript = combined, elapsedMs = elapsedMs, paused = true)
                _uiState.update {
                    it.copy(
                        isRecording = false,
                        isPaused = true,
                        committedTranscript = combined,
                        livePartial = "",
                        error = "Couldn't save your voice note — please try again."
                    )
                }
            }
        }
    }

    fun cancelRecording() {
        releaseSpeechSession()
        clearSavedDraft()
        _uiState.update {
            it.copy(
                isRecording = false,
                isPaused = false,
                recordingElapsedMs = 0L,
                committedTranscript = "",
                livePartial = "",
                error = null
            )
        }
    }

    fun updateNote(noteId: Long, title: String, transcript: String) {
        viewModelScope.launch {
            runCatching {
                voiceNoteStore.updateNoteContent(noteId, title, transcript)
            }.onFailure {
                _uiState.update { it.copy(error = "Couldn't update note — please try again.") }
            }
        }
    }

    fun deleteNote(noteId: Long) {
        viewModelScope.launch {
            runCatching {
                voiceNoteStore.deleteNote(noteId)
                _uiState.update { state ->
                    if (state.selectedNoteId == noteId) state.copy(selectedNoteId = null) else state
                }
            }.onFailure {
                _uiState.update { it.copy(error = "Couldn't delete note — please try again.") }
            }
        }
    }

    /**
     * Optional 1-tap AI cleanup — ONLY runs when the user explicitly taps "Clean up".
     * Always disables web search so cleanup is fast, private, and cheap.
     */
    fun cleanUpNote(note: VoiceNoteEntity) {
        if (_uiState.value.isCleaningUp) return
        if (!connectivityObserver.isOnline.value) {
            _uiState.update { it.copy(error = "You're offline — reconnect to clean up with AI.") }
            return
        }
        val llm = engineRegistry.activeLlm.value
        if (llm == null) {
            _uiState.update { it.copy(error = "Connecting to Strawberry — try again in a moment.") }
            return
        }

        cleanupJob?.cancel()
        cleanupJob = viewModelScope.launch {
            _uiState.update { it.copy(isCleaningUp = true, error = null) }
            try {
                val result = llm.chat(
                    history = listOf(ChatTurn(role = "user", text = note.transcript)),
                    systemPrompt = VoiceNoteFormatter.CLEANUP_SYSTEM_PROMPT,
                    useWebSearch = false,
                    onDelta = null
                )
                result.fold(
                    onSuccess = { reply ->
                        val cleaned = reply.text.trim()
                        if (cleaned.isNotEmpty()) {
                            voiceNoteStore.updateAiSummary(note.id, cleaned)
                        } else {
                            _uiState.update { it.copy(error = "Couldn't clean up this note — please try again.") }
                        }
                    },
                    onFailure = { err ->
                        _uiState.update {
                            it.copy(error = ConversationOrchestrator.sanitizeUserError(err.message))
                        }
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(error = ConversationOrchestrator.sanitizeUserError(e.message))
                }
            } finally {
                _uiState.update { it.copy(isCleaningUp = false) }
            }
        }
    }

    private fun persistDraftToSavedState(transcript: String, elapsedMs: Long, paused: Boolean) {
        savedStateHandle[KEY_DRAFT_TRANSCRIPT] = transcript
        savedStateHandle[KEY_DRAFT_ELAPSED_MS] = elapsedMs
        savedStateHandle[KEY_DRAFT_PAUSED] = paused
    }

    private fun clearSavedDraft() {
        savedStateHandle[KEY_DRAFT_TRANSCRIPT] = ""
        savedStateHandle[KEY_DRAFT_ELAPSED_MS] = 0L
        savedStateHandle[KEY_DRAFT_PAUSED] = false
    }

    private fun stopRecordingJobs() {
        timerJob?.cancel()
        timerJob = null
        speechCollectorJob?.cancel()
        speechCollectorJob = null
        partialCollectorJob?.cancel()
        partialCollectorJob = null
        restartJob?.cancel()
        restartJob = null
    }

    private fun releaseSpeechSession() {
        stopRecordingJobs()
        if (ownsSpeechSession) {
            ownsSpeechSession = false
            speech.stopListening()
            audioFocus.abandon()
            orchestrator.setExternalSpeechConsumerActive(false)
        }
    }

    override fun onCleared() {
        cleanupJob?.cancel()
        releaseSpeechSession()
        super.onCleared()
    }
}
