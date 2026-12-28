package com.lorem.strawberry.conversation

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lorem.strawberry.chat.ImageStore
import com.lorem.strawberry.chat.VoiceNoteEntity
import com.lorem.strawberry.core.ChatSummary
import com.lorem.strawberry.network.ConnectivityObserver
import com.lorem.strawberry.notes.VoiceNoteStore
import com.lorem.strawberry.settings.SettingsDataStore
import com.lorem.strawberry.telemetry.ActivationTelemetry
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

data class AssistantUiState(
    val messages: List<Message> = emptyList(),
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
    val isThinking: Boolean = false,
    val partialSpeech: String = "",
    val error: String? = null,
    val actionNotice: String? = null,
    val ttsLatencyMs: Long? = null,
    val followUpSuggestions: List<String> = emptyList()
)

data class ComposerDraft(
    val generation: Long = 0L,
    val imagePaths: List<String> = emptyList(),
    val importingCount: Int = 0
) {
    val totalSlots: Int get() = imagePaths.size + importingCount
    val canAttachMore: Boolean get() = totalSlots < MAX_ATTACHMENTS

    companion object {
        const val MAX_ATTACHMENTS = 4
    }
}

/**
 * Thin UI adapter: maps the orchestrator's state to AssistantUiState and forwards intents.
 * [audioLevel] is exposed as its own StateFlow so 30fps waveform updates never recompose
 * the message list.
 */
@HiltViewModel
class AssistantViewModel @Inject constructor(
    private val orchestrator: ConversationOrchestrator,
    private val imageStore: ImageStore,
    private val voiceNoteStore: VoiceNoteStore,
    private val settingsDataStore: SettingsDataStore,
    private val activationTelemetry: ActivationTelemetry,
    connectivityObserver: ConnectivityObserver
) : ViewModel() {

    val isOnline: StateFlow<Boolean> = connectivityObserver.isOnline

    val showHabitPrompt: StateFlow<Boolean> = settingsDataStore.showHabitPrompt
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Dedicated high-frequency audio level stream isolated from main UI state. */
    val audioLevel: StateFlow<Float> = orchestrator.audioLevel

    private val coreState = combine(
        orchestrator.state,
        orchestrator.messages,
        orchestrator.partialSpeech,
        orchestrator.lastError,
        orchestrator.ttsLatencyMs
    ) { state, messages, partial, error, latency ->
        AssistantUiState(
            messages = messages,
            isListening = state is ConversationState.Listening,
            isSpeaking = state is ConversationState.Speaking,
            isThinking = state is ConversationState.Thinking,
            partialSpeech = partial,
            error = error,
            ttsLatencyMs = latency
        )
    }

    val uiState: StateFlow<AssistantUiState> = combine(
        coreState,
        orchestrator.lastActionNotice,
        orchestrator.followUpSuggestions
    ) { base, notice, followUps ->
        base.copy(actionNotice = notice, followUpSuggestions = followUps)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AssistantUiState())

    val chats: StateFlow<List<ChatSummary>> = orchestrator.chats
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val voiceNotes: StateFlow<List<VoiceNoteEntity>> = voiceNoteStore.notes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val activeChatId: StateFlow<Long?> = orchestrator.activeChatId

    private val _composerDraft = MutableStateFlow(ComposerDraft())
    val composerDraft: StateFlow<ComposerDraft> = _composerDraft.asStateFlow()

    fun startListening() = orchestrator.startListening()

    fun stopListening() = orchestrator.stopListening()

    fun finishListening() = orchestrator.finishListening()

    fun stopSpeaking() = orchestrator.stopSpeaking()

    fun stopGenerating() = orchestrator.stopGenerating()

    fun speakMessage(text: String) = orchestrator.speakMessage(text)

    fun regenerateLastReply() = orchestrator.regenerateLastReply()

    fun exportActiveChatMarkdown(): String? = orchestrator.exportActiveChatMarkdown()

    fun clearError() = orchestrator.clearError()

    fun clearActionNotice() = orchestrator.clearActionNotice()

    fun trackMicPermissionResult(granted: Boolean) {
        activationTelemetry.trackMicPermissionResult(granted)
    }

    fun onHabitPromptDismissed() {
        viewModelScope.launch { settingsDataStore.dismissHabitPrompt() }
    }

    fun onHabitPromptWidgetPinned() {
        viewModelScope.launch { settingsDataStore.dismissHabitPrompt() }
        activationTelemetry.trackWidgetPinned(entryPoint = "habit_banner")
    }

    /**
     * Submit the current composer message + attachments.
     * Returns false without sending if any image import is still in flight or there is nothing to send.
     */
    fun sendMessage(text: String): Boolean {
        var imagesToSend: List<String> = emptyList()
        var accepted = false
        _composerDraft.update { current ->
            imagesToSend = emptyList()
            accepted = false
            if (current.importingCount > 0) {
                current
            } else if (text.isBlank() && current.imagePaths.isEmpty()) {
                current
            } else {
                imagesToSend = current.imagePaths
                accepted = true
                ComposerDraft(generation = current.generation + 1)
            }
        }
        if (!accepted) return false
        orchestrator.sendTextMessage(text, imagesToSend)
        return true
    }

    fun attachImage(uri: Uri) {
        var capturedGen = -1L
        var reserved = false
        _composerDraft.update { current ->
            capturedGen = -1L
            reserved = false
            if (!current.canAttachMore) {
                current
            } else {
                capturedGen = current.generation
                reserved = true
                current.copy(importingCount = current.importingCount + 1)
            }
        }
        if (!reserved) return

        viewModelScope.launch {
            var imported: String? = null
            try {
                imported = imageStore.importImage(uri)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                imported = null
            }

            var shouldDelete = false
            var showError = false
            _composerDraft.update { current ->
                shouldDelete = false
                showError = false
                if (current.generation != capturedGen) {
                    // Draft was reset (chat switched or message sent) while import was in flight.
                    shouldDelete = imported != null
                    current
                } else {
                    val nextImporting = (current.importingCount - 1).coerceAtLeast(0)
                    if (imported != null && current.imagePaths.size < ComposerDraft.MAX_ATTACHMENTS) {
                        current.copy(
                            imagePaths = current.imagePaths + imported,
                            importingCount = nextImporting
                        )
                    } else {
                        shouldDelete = imported != null
                        showError = imported == null
                        current.copy(importingCount = nextImporting)
                    }
                }
            }

            if (shouldDelete && imported != null) {
                deleteFilesAsync(listOf(imported))
            }
            if (showError) {
                orchestrator.showTransientError("Couldn't attach this image — please try another.")
            }
        }
    }

    fun removePendingImage(path: String) {
        var removed = false
        _composerDraft.update { current ->
            removed = path in current.imagePaths
            if (removed) {
                current.copy(imagePaths = current.imagePaths - path)
            } else {
                current
            }
        }
        if (removed) {
            deleteFilesAsync(listOf(path))
        }
    }

    fun newChat() {
        resetDraftAndDeleteAbandonedImages()
        orchestrator.newChat()
    }

    fun selectChat(chatId: Long) {
        resetDraftAndDeleteAbandonedImages()
        orchestrator.selectChat(chatId)
    }

    fun deleteChat(chatId: Long) {
        if (activeChatId.value == chatId) {
            resetDraftAndDeleteAbandonedImages()
        }
        orchestrator.deleteChat(chatId)
    }

    private fun resetDraftAndDeleteAbandonedImages() {
        var abandoned: List<String> = emptyList()
        _composerDraft.update { current ->
            abandoned = current.imagePaths
            ComposerDraft(generation = current.generation + 1)
        }
        deleteFilesAsync(abandoned)
    }

    private fun deleteFilesAsync(paths: List<String>) {
        if (paths.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO + NonCancellable) {
            paths.forEach { path -> runCatching { File(path).delete() } }
        }
    }
}
