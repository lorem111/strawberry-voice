package com.lorem.strawberry.notes

import android.os.SystemClock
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
    val recordingElapsedMs: Long = 0L,
    val committedTranscript: String = "",
    val livePartial: String = "",
    val selectedNoteId: Long? = null,
    val isCleaningUp: Boolean = false,
    val error: String? = null
) {
    val liveTranscript: String
        get() = VoiceNoteFormatter.appendSegment(committedTranscript, livePartial)
}

@HiltViewModel
class VoiceNotesViewModel @Inject constructor(
    private val voiceNoteStore: VoiceNoteStore,
    private val speech: SpeechInput,
    private val orchestrator: ConversationOrchestrator,
    private val audioFocus: AudioFocusController,
    private val engineRegistry: EngineRegistry,
    private val connectivityObserver: ConnectivityObserver,
    private val activationTelemetry: ActivationTelemetry
) : ViewModel() {

    val notes: StateFlow<List<VoiceNoteEntity>> = voiceNoteStore.notes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val audioLevel: StateFlow<Float> = speech.audioLevel

    private val _uiState = MutableStateFlow(VoiceNotesUiState())
    val uiState: StateFlow<VoiceNotesUiState> = _uiState.asStateFlow()

    private var timerJob: Job? = null
    private var speechCollectorJob: Job? = null
    private var partialCollectorJob: Job? = null
    private var restartJob: Job? = null
    private var cleanupJob: Job? = null
    private var recordingStartElapsedMs: Long = 0L
    private var ownsSpeechSession: Boolean = false

    fun selectNote(noteId: Long?) {
        _uiState.update { it.copy(selectedNoteId = noteId, error = null) }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    fun startRecording() {
        if (_uiState.value.isRecording) return

        stopRecordingJobs()
        ownsSpeechSession = true
        orchestrator.setExternalSpeechConsumerActive(true)
        audioFocus.requestForListening {
            // If an incoming phone call steals focus, preserve captured text by pausing cleanly
            pauseRecordingOnFocusLoss()
        }
        speech.resetState()

        recordingStartElapsedMs = SystemClock.elapsedRealtime()
        _uiState.update {
            it.copy(
                isRecording = true,
                recordingElapsedMs = 0L,
                committedTranscript = "",
                livePartial = "",
                selectedNoteId = null,
                error = null
            )
        }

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
                    _uiState.update { it.copy(livePartial = partial) }
                }
            }
        }

        speechCollectorJob = viewModelScope.launch {
            speech.state.collect { speechState ->
                if (!_uiState.value.isRecording) return@collect
                when (speechState) {
                    is SpeechState.Result -> {
                        val segment = speechState.text.trim()
                        _uiState.update { state ->
                            state.copy(
                                committedTranscript = VoiceNoteFormatter.appendSegment(
                                    state.committedTranscript,
                                    segment
                                ),
                                livePartial = ""
                            )
                        }
                        speech.resetState()
                        scheduleSilentDictationRestart(delayMs = 120L)
                    }
                    is SpeechState.Idle -> {
                        // Breath or thinking pause hit the 12s silence window: silently re-arm
                        // so the user can keep rambling continuously until they tap Save.
                        scheduleSilentDictationRestart(delayMs = 250L)
                    }
                    is SpeechState.Listening -> {
                        restartJob?.cancel()
                    }
                    is SpeechState.Error -> {
                        val preserved = _uiState.value.liveTranscript
                        releaseSpeechSession()
                        _uiState.update {
                            it.copy(
                                isRecording = false,
                                committedTranscript = preserved,
                                livePartial = "",
                                error = ConversationOrchestrator.sanitizeUserError(speechState.message)
                            )
                        }
                    }
                }
            }
        }

        speech.startListening(dictationMode = true)
    }

    /** Resume appending onto an already-captured draft after a transient mic error. */
    fun resumeRecordingDraft() {
        val existing = _uiState.value.liveTranscript
        val priorElapsed = _uiState.value.recordingElapsedMs
        stopRecordingJobs()
        ownsSpeechSession = true
        orchestrator.setExternalSpeechConsumerActive(true)
        audioFocus.requestForListening { pauseRecordingOnFocusLoss() }
        speech.resetState()

        recordingStartElapsedMs = SystemClock.elapsedRealtime() - priorElapsed
        _uiState.update {
            it.copy(
                isRecording = true,
                committedTranscript = existing,
                livePartial = "",
                error = null
            )
        }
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
                    _uiState.update { it.copy(livePartial = partial) }
                }
            }
        }
        speechCollectorJob = viewModelScope.launch {
            speech.state.collect { speechState ->
                if (!_uiState.value.isRecording) return@collect
                when (speechState) {
                    is SpeechState.Result -> {
                        _uiState.update { state ->
                            state.copy(
                                committedTranscript = VoiceNoteFormatter.appendSegment(
                                    state.committedTranscript,
                                    speechState.text
                                ),
                                livePartial = ""
                            )
                        }
                        speech.resetState()
                        scheduleSilentDictationRestart(delayMs = 120L)
                    }
                    is SpeechState.Idle -> scheduleSilentDictationRestart(delayMs = 250L)
                    is SpeechState.Listening -> restartJob?.cancel()
                    is SpeechState.Error -> {
                        val preserved = _uiState.value.liveTranscript
                        releaseSpeechSession()
                        _uiState.update {
                            it.copy(
                                isRecording = false,
                                committedTranscript = preserved,
                                livePartial = "",
                                error = ConversationOrchestrator.sanitizeUserError(speechState.message)
                            )
                        }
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

    private fun pauseRecordingOnFocusLoss() {
        if (!_uiState.value.isRecording) return
        val preserved = _uiState.value.liveTranscript
        releaseSpeechSession()
        _uiState.update {
            it.copy(
                isRecording = false,
                committedTranscript = preserved,
                livePartial = ""
            )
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
            _uiState.update {
                it.copy(
                    isRecording = false,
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
                activationTelemetry.trackVoiceNoteSaved(elapsedMs)
                _uiState.update {
                    it.copy(
                        isRecording = false,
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
                _uiState.update {
                    it.copy(
                        isRecording = false,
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
        _uiState.update {
            it.copy(
                isRecording = false,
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
