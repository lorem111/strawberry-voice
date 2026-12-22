package com.lorem.strawberry.conversation

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lorem.strawberry.chat.ImageStore
import com.lorem.strawberry.core.ChatSummary
import com.lorem.strawberry.network.ConnectivityObserver
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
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

/**
 * Thin UI adapter: maps the orchestrator's state to AssistantUiState and forwards intents.
 * [audioLevel] is exposed as its own StateFlow so 30fps waveform updates never recompose
 * the message list.
 */
@HiltViewModel
class AssistantViewModel @Inject constructor(
    private val orchestrator: ConversationOrchestrator,
    private val imageStore: ImageStore,
    connectivityObserver: ConnectivityObserver
) : ViewModel() {

    val isOnline: StateFlow<Boolean> = connectivityObserver.isOnline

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

    val activeChatId: StateFlow<Long?> = orchestrator.activeChatId

    private val _pendingImagePaths = MutableStateFlow<List<String>>(emptyList())
    val pendingImagePaths: StateFlow<List<String>> = _pendingImagePaths.asStateFlow()
    private var inFlightImageImports = 0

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

    fun sendMessage(text: String) {
        orchestrator.sendTextMessage(text, _pendingImagePaths.value)
        _pendingImagePaths.value = emptyList()
    }

    fun attachImage(uri: Uri) {
        if (_pendingImagePaths.value.size + inFlightImageImports >= 4) return
        inFlightImageImports++
        viewModelScope.launch {
            try {
                val imported = imageStore.importImage(uri)
                if (imported != null) {
                    if (_pendingImagePaths.value.size < 4) {
                        _pendingImagePaths.value = _pendingImagePaths.value + imported
                    } else {
                        runCatching { java.io.File(imported).delete() }
                    }
                } else {
                    orchestrator.showTransientError("Couldn't attach this image — please try another.")
                }
            } finally {
                inFlightImageImports = (inFlightImageImports - 1).coerceAtLeast(0)
            }
        }
    }

    fun removePendingImage(path: String) {
        _pendingImagePaths.value = _pendingImagePaths.value - path
        runCatching { java.io.File(path).delete() }
    }

    fun newChat() = orchestrator.newChat()

    fun selectChat(chatId: Long) = orchestrator.selectChat(chatId)

    fun deleteChat(chatId: Long) = orchestrator.deleteChat(chatId)
}
