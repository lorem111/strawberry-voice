package com.lorem.strawberry.conversation

import com.lorem.strawberry.actions.ActionExecutor
import com.lorem.strawberry.actions.VoiceActionParser
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.ChatStore
import com.lorem.strawberry.core.ChatSummary
import com.lorem.strawberry.core.ChatTurn
import com.lorem.strawberry.core.ForegroundController
import com.lorem.strawberry.core.LlmClient
import com.lorem.strawberry.core.ScoController
import com.lorem.strawberry.core.SpeechInput
import com.lorem.strawberry.core.SpeechState
import com.lorem.strawberry.core.TtsEngine
import com.lorem.strawberry.core.TtsState
import com.lorem.strawberry.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the conversation loop (listen/type → think → speak → listen) and chat threads.
 * Pure Kotlin apart from the injected interfaces, so the whole loop is unit-testable
 * with fakes.
 *
 * Cross-cutting rules live in [setState]:
 * - entering Thinking in car mode starts the SCO keepalive
 * - leaving Thinking for ANY reason (success, LLM failure, cancel) stops it
 * - the foreground service runs whenever the loop is active or car mode is on
 */
class ConversationOrchestrator(
    private val scope: CoroutineScope,
    private val speech: SpeechInput,
    private val sco: ScoController,
    private val chatStore: ChatStore,
    private val activeTts: StateFlow<TtsEngine?>,
    private val activeLlm: StateFlow<LlmClient?>,
    val settings: StateFlow<AppSettings>,
    private val foreground: ForegroundController,
    private val logger: AppLogger,
    private val systemPrompt: () -> String,
    private val relistenDelayMs: Long = 300,
    private val fallbackTts: StateFlow<TtsEngine?> = MutableStateFlow(null),
    private val actionExecutor: ActionExecutor? = null,
    private val onTurnCompleted: (() -> Unit)? = null,
    private val onError: (() -> Unit)? = null
) {

    companion object {
        private const val TAG = "ConversationOrchestrator"
        private const val MAX_TITLE_LENGTH = 40
        private const val MAX_HISTORY_TURNS = 100

        private val SENTENCE_END = Regex("[.!?]\\s")

        private val MD_CODE_BLOCK = Regex("```[\\s\\S]*?```")
        private val MD_INLINE_CODE = Regex("`([^`]+)`")
        private val MD_LINK = Regex("\\[([^\\]]+)]\\([^)]+\\)")
        private val MD_HEADING = Regex("(?m)^#{1,6}\\s+")
        private val MD_BULLET = Regex("(?m)^\\s*[-*•]\\s+")
        private val MD_EMPHASIS = Regex("[*_~]{1,3}")
        private val MULTI_SPACE = Regex("\\s+")
        private val FILLER_PREFIX = Regex("^(hey\\s+strawberry|ok\\s+strawberry|hi\\s+strawberry|strawberry)[,:\\s]+", RegexOption.IGNORE_CASE)

        /** Clean, readable chat title from the user's first prompt. */
        fun cleanChatTitle(firstText: String): String {
            val cleaned = firstText
                .trim()
                .replace(FILLER_PREFIX, "")
                .replace(MULTI_SPACE, " ")
                .trim()
                .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            if (cleaned.isBlank()) return "New chat"
            if (cleaned.length <= MAX_TITLE_LENGTH) return cleaned
            val cut = cleaned.take(MAX_TITLE_LENGTH)
            val lastSpace = cut.lastIndexOf(' ')
            return if (lastSpace >= 16) cut.substring(0, lastSpace) else cut
        }

        /** Strip markdown formatting so TTS reads natural prose without saying "asterisk". */
        fun sanitizeForSpeech(text: String): String {
            return VoiceActionParser.parse(text).displayText
                .replace(MD_CODE_BLOCK, " ")
                .replace(MD_LINK, "$1")
                .replace(MD_INLINE_CODE, "$1")
                .replace(MD_HEADING, "")
                .replace(MD_BULLET, "")
                .replace(MD_EMPHASIS, "")
                .replace(MULTI_SPACE, " ")
                .trim()
        }

        /** Ensure no provider names, URLs, or exception class names ever surface in UI cards. */
        fun sanitizeUserError(raw: String?): String {
            val text = raw?.trim().orEmpty()
            if (text.isBlank()) return "Something went wrong — please try again."
            val lower = text.lowercase()
            val leaksInternal = lower.contains("openrouter") ||
                lower.contains("cartesia") ||
                lower.contains("vercel") ||
                lower.contains("http://") ||
                lower.contains("https://") ||
                lower.contains("exception") ||
                lower.contains("socket") ||
                lower.contains("unresolved")
            return if (leaksInternal) "Connection issue — please try again." else text
        }
    }

    private val _state = MutableStateFlow<ConversationState>(ConversationState.Idle)
    val state: StateFlow<ConversationState> = _state.asStateFlow()

    private val _activeChatId = MutableStateFlow<Long?>(null)
    val activeChatId: StateFlow<Long?> = _activeChatId.asStateFlow()

    val chats: Flow<List<ChatSummary>> = chatStore.chats

    /** Partial LLM response text while it streams in; null when not streaming. */
    private val _streamingText = MutableStateFlow<String?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val messages: StateFlow<List<Message>> = combine(
        _activeChatId.flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else chatStore.messages(id)
        },
        _state,
        _streamingText
    ) { stored, state, streaming ->
        val base = stored.mapIndexed { idx, it ->
            Message(
                id = "m_${it.id}_$idx",
                content = it.text,
                isUser = it.role == "user",
                imagePaths = it.imagePaths
            )
        }
        when {
            !streaming.isNullOrEmpty() -> base + Message(
                id = "streaming_active",
                content = streaming,
                isUser = false,
                isStreaming = true
            )
            state is ConversationState.Thinking -> base + Message(
                id = "loading_active",
                content = "",
                isUser = false,
                isLoading = true,
                isStreaming = true
            )
            else -> base
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _lastActionNotice = MutableStateFlow<String?>(null)
    val lastActionNotice: StateFlow<String?> = _lastActionNotice.asStateFlow()

    private val _ttsLatencyMs = MutableStateFlow<Long?>(null)
    val ttsLatencyMs: StateFlow<Long?> = _ttsLatencyMs.asStateFlow()

    val partialSpeech: StateFlow<String> = speech.partialResults
    val audioLevel: StateFlow<Float> = speech.audioLevel

    private val conversationHistory = mutableListOf<ChatTurn>()
    private val chatCreationMutex = Mutex()
    private var appliedSettings: AppSettings? = null

    // Tracked jobs + generation token so stop/barge-in/chat-switch/delete never race or bleed
    private var turnJob: Job? = null
    private var turnGeneration: Long = 0L
    private var relistenJob: Job? = null
    private var selectChatJob: Job? = null

    /** Sequential sentence player for the current voice reply, with automatic fallback TTS failover. */
    private inner class SpeakSession(
        var tts: TtsEngine,
        val autoRelisten: Boolean = true
    ) {
        val sentences = Channel<String>(Channel.UNLIMITED)
        var job: Job? = null
    }

    private var speakSession: SpeakSession? = null

    init {
        scope.launch {
            speech.state.collect { handleSpeechState(it) }
        }
        scope.launch {
            @OptIn(ExperimentalCoroutinesApi::class)
            activeTts.flatMapLatest { it?.state ?: flowOf(TtsState.Idle) }
                .collect { handleTtsState(it) }
        }
        scope.launch {
            settings.collect { applySettings(it) }
        }
        scope.launch {
            speech.partialResults.collect { partial ->
                if (partial.isNotBlank() &&
                    _state.value is ConversationState.Speaking &&
                    settings.value.bargeIn
                ) {
                    logger.d(TAG, "Barge-in: user speech during TTS, cancelling active turn & playback")
                    cancelActiveTurn(resetToIdle = false)
                    setState(ConversationState.Listening)
                }
            }
        }
    }

    // ---- Public intents -----------------------------------------------------------------

    fun startListening() {
        logger.d(TAG, "startListening() called, state=${_state.value}")
        cancelActiveTurn(resetToIdle = false)
        speech.resetState()
        speech.startListening()
    }

    fun stopListening() {
        relistenJob?.cancel()
        relistenJob = null
        speech.stopListening()
        if (_state.value is ConversationState.Listening) {
            setState(ConversationState.Idle)
        }
    }

    fun stopSpeaking() {
        cancelActiveTurn(resetToIdle = true)
    }

    /** Stop an in-progress streaming reply or TTS playback immediately. */
    fun stopGenerating() {
        cancelActiveTurn(resetToIdle = true)
    }

    /** Send a typed message (optionally with images). The reply is not spoken. */
    fun sendTextMessage(text: String, imagePaths: List<String> = emptyList()) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() && imagePaths.isEmpty()) return
        cancelActiveTurn(resetToIdle = false)
        speech.stopListening()
        submitQuery(trimmed, imagePaths, speakResponse = false)
    }

    /** Start a fresh thread; it's created lazily on the first message. */
    fun newChat() {
        selectChatJob?.cancel()
        selectChatJob = null
        cancelActiveTurn(resetToIdle = true)
        speech.stopListening()
        _activeChatId.value = null
        conversationHistory.clear()
        _lastError.value = null
        _lastActionNotice.value = null
    }

    fun selectChat(chatId: Long) {
        if (_activeChatId.value == chatId) return
        selectChatJob?.cancel()
        cancelActiveTurn(resetToIdle = true)
        speech.stopListening()
        _lastError.value = null
        _lastActionNotice.value = null
        selectChatJob = scope.launch {
            val loaded = chatStore.getHistory(chatId).map {
                ChatTurn(role = it.role, text = it.text, imagePaths = it.imagePaths)
            }
            conversationHistory.clear()
            conversationHistory += loaded
            trimHistory()
            _activeChatId.value = chatId
        }
    }

    fun deleteChat(chatId: Long) {
        scope.launch {
            if (_activeChatId.value == chatId) {
                newChat()
            }
            chatStore.deleteChat(chatId)
        }
    }

    fun clearError() {
        _lastError.value = null
    }

    fun clearActionNotice() {
        _lastActionNotice.value = null
    }

    /** Speak an existing message aloud (e.g. tap speaker icon on a typed reply). Does not auto-relisten. */
    fun speakMessage(text: String) {
        val clean = sanitizeForSpeech(text)
        if (clean.isBlank()) return
        cancelActiveTurn(resetToIdle = false)
        speech.stopListening()
        val buffer = StringBuilder(clean)
        drainCompleteSentences(buffer).forEach { enqueueSentence(it, autoRelisten = false) }
        enqueueSentence(buffer.toString().trim(), autoRelisten = false)
        finishSpeakSession()
    }

    /** Re-run the most recent user message in the active chat. Preserves old reply if request fails. */
    fun regenerateLastReply() {
        val lastUser = conversationHistory.lastOrNull { it.role == "user" } ?: return
        cancelActiveTurn(resetToIdle = false)
        speech.stopListening()
        submitQuery(lastUser.text, lastUser.imagePaths, speakResponse = false, appendUserTurn = false)
    }

    /** Export active conversation as clean Markdown text for sharing. */
    fun exportActiveChatMarkdown(): String? {
        val list = messages.value.filterNot { it.isLoading || it.isStreaming }
        if (list.isEmpty()) return null
        return list.joinToString("\n\n") { msg ->
            val who = if (msg.isUser) "**You**" else "**Strawberry**"
            val body = msg.content.ifBlank {
                if (msg.imagePaths.isNotEmpty()) "[${msg.imagePaths.size} image(s) attached]" else ""
            }
            "$who\n$body"
        }
    }

    // ---- State machine ------------------------------------------------------------------

    private fun cancelActiveTurn(resetToIdle: Boolean) {
        turnGeneration++
        turnJob?.cancel()
        turnJob = null
        relistenJob?.cancel()
        relistenJob = null
        cancelSpeakSession()
        _streamingText.value = null
        if (resetToIdle && (_state.value is ConversationState.Thinking || _state.value is ConversationState.Speaking)) {
            setState(ConversationState.Idle)
        }
    }

    private fun setState(new: ConversationState) {
        val old = _state.value
        if (old == new) return

        if (old is ConversationState.Thinking) {
            sco.stopKeepalive()
        }
        if (new is ConversationState.Thinking && settings.value.carMode) {
            sco.startKeepalive()
        }

        _state.value = new
        foreground.setActive(new !is ConversationState.Idle || settings.value.carMode)
    }

    private fun handleSpeechState(speechState: SpeechState) {
        when (speechState) {
            is SpeechState.Idle -> {
                if (_state.value is ConversationState.Listening) {
                    setState(ConversationState.Idle)
                }
            }
            is SpeechState.Listening -> {
                if (_state.value is ConversationState.Speaking) return
                _lastError.value = null
                setState(ConversationState.Listening)
            }
            is SpeechState.Result -> {
                cancelActiveTurn(resetToIdle = false)
                submitQuery(speechState.text, imagePaths = emptyList(), speakResponse = true)
            }
            is SpeechState.Error -> {
                _lastError.value = sanitizeUserError(speechState.message)
                onError?.invoke()
                if (_state.value is ConversationState.Listening) {
                    setState(ConversationState.Idle)
                }
            }
        }
    }

    private fun handleTtsState(ttsState: TtsState) {
        when (ttsState) {
            is TtsState.Speaking -> {
                _ttsLatencyMs.value = ttsState.latencyMs
            }
            is TtsState.Error -> {
                _ttsLatencyMs.value = null
                val canFailover = speakSession?.let { s ->
                    val fb = fallbackTts.value
                    fb != null && fb !== s.tts
                } == true
                if (!canFailover) {
                    _lastError.value = sanitizeUserError(ttsState.message)
                    onError?.invoke()
                }
            }
            is TtsState.Idle -> {
                _ttsLatencyMs.value = null
            }
        }
    }

    private fun startListeningSilent() {
        cancelSpeakSession()
        speech.resetState()
        speech.startListeningSilent()
    }

    // ---- Speak session (sentence-pipelined TTS) -------------------------------------------

    private fun ensureSpeakSession(autoRelisten: Boolean = true): Boolean {
        if (speakSession != null) return true
        val tts = activeTts.value ?: fallbackTts.value
        if (tts == null) {
            logger.w(TAG, "No TTS engine available, skipping speech")
            return false
        }

        val session = SpeakSession(tts, autoRelisten = autoRelisten)
        speakSession = session
        setState(ConversationState.Speaking)

        if (autoRelisten && settings.value.bargeIn) {
            speech.resetState()
            speech.startListeningSilent()
        } else {
            speech.stopListening()
        }

        session.job = scope.launch {
            for (sentence in session.sentences) {
                val ok = speakSentenceWithFailover(session, sentence)
                if (!ok) break
            }
            onSpeakSessionComplete(session)
        }
        return true
    }

    private suspend fun speakSentenceWithFailover(session: SpeakSession, sentence: String): Boolean {
        if (trySpeakOnce(session.tts, sentence)) return true

        val backup = fallbackTts.value
        if (backup != null && backup !== session.tts) {
            logger.w(TAG, "Primary TTS (${session.tts.id}) failed; failing over to ${backup.id}")
            session.tts.stop()
            session.tts = backup
            _lastError.value = null
            return trySpeakOnce(backup, sentence)
        }
        return false
    }

    private suspend fun trySpeakOnce(engine: TtsEngine, sentence: String): Boolean {
        engine.speak(sentence)
        val started = withTimeoutOrNull(15_000L) {
            engine.state.first { it is TtsState.Speaking || it is TtsState.Error }
        }
        if (started == null || started is TtsState.Error) {
            engine.stop()
            return false
        }
        val finished = withTimeoutOrNull(60_000L) {
            engine.state.first { it !is TtsState.Speaking }
        }
        return finished != null && finished !is TtsState.Error
    }

    private fun enqueueSentence(sentence: String, autoRelisten: Boolean = true) {
        val clean = sanitizeForSpeech(sentence)
        if (clean.isBlank()) return
        if (!ensureSpeakSession(autoRelisten = autoRelisten)) return
        speakSession?.sentences?.trySend(clean)
    }

    private fun finishSpeakSession() {
        val session = speakSession
        if (session == null) {
            if (_state.value is ConversationState.Thinking) {
                setState(ConversationState.Idle)
            }
            return
        }
        session.sentences.close()
    }

    private fun cancelSpeakSession() {
        speakSession?.let {
            it.job?.cancel()
            it.sentences.close()
            it.tts.stop()
        }
        speakSession = null
    }

    private fun onSpeakSessionComplete(session: SpeakSession) {
        if (speakSession !== session) return
        speakSession = null
        if (_state.value !is ConversationState.Speaking) return

        setState(ConversationState.Idle)
        if (!session.autoRelisten) return

        relistenJob?.cancel()
        relistenJob = scope.launch {
            delay(relistenDelayMs)
            if (_state.value !is ConversationState.Idle) return@launch
            if (speech.state.value is SpeechState.Listening) {
                setState(ConversationState.Listening)
            } else {
                logger.d(TAG, "Reply finished, triggering silent auto-listen")
                startListeningSilent()
            }
        }
    }

    private fun drainCompleteSentences(buffer: StringBuilder): List<String> {
        val sentences = mutableListOf<String>()
        while (true) {
            val match = SENTENCE_END.find(buffer) ?: break
            val end = match.range.last + 1
            // Never split inside an open `[ACTION:...` directive (e.g. "123 Main St.")
            val prefix = buffer.substring(0, end)
            val openBracket = prefix.lastIndexOf('[')
            if (openBracket >= 0 && prefix.indexOf(']', openBracket) == -1) {
                break
            }
            val sentence = prefix.trim()
            buffer.delete(0, end)
            if (sentence.isNotEmpty()) sentences += sentence
        }
        return sentences
    }

    // ---- Query handling -----------------------------------------------------------------

    private fun submitQuery(
        text: String,
        imagePaths: List<String>,
        speakResponse: Boolean,
        appendUserTurn: Boolean = true
    ) {
        logger.d(TAG, "User query (speak=$speakResponse, images=${imagePaths.size}): $text")

        cancelActiveTurn(resetToIdle = false)
        val gen = ++turnGeneration
        setState(ConversationState.Thinking)
        _streamingText.value = null
        _lastError.value = null
        _lastActionNotice.value = null

        turnJob = scope.launch {
            try {
                val chatId = ensureActiveChat(text.ifBlank { "Image" })
                if (gen != turnGeneration) return@launch

                // For Regenerate, keep the prior assistant turn intact until replacement succeeds
                val requestHistory: List<ChatTurn> = if (appendUserTurn) {
                    runCatching {
                        chatStore.appendMessage(chatId, role = "user", text = text, imagePaths = imagePaths)
                    }
                    conversationHistory.add(ChatTurn(role = "user", text = text, imagePaths = imagePaths))
                    trimHistory()
                    conversationHistory.toList()
                } else {
                    if (conversationHistory.lastOrNull()?.role == "assistant") {
                        conversationHistory.dropLast(1)
                    } else {
                        conversationHistory.toList()
                    }
                }

                val llm = activeLlm.value
                if (llm == null) {
                    failThinking("Connecting to Strawberry — please try again in a moment.", speakResponse)
                    return@launch
                }

                val streamed = StringBuilder()
                val pendingSentence = StringBuilder()

                val result = llm.chat(requestHistory, systemPrompt()) { delta ->
                    if (gen != turnGeneration) return@chat
                    streamed.append(delta)
                    _streamingText.value = VoiceActionParser.stripForStreaming(streamed.toString())
                    if (speakResponse) {
                        pendingSentence.append(delta)
                        drainCompleteSentences(pendingSentence).forEach { enqueueSentence(it) }
                    }
                }

                if (gen != turnGeneration) return@launch

                result.fold(
                    onSuccess = { reply ->
                        val parsed = VoiceActionParser.parse(reply.text)

                        // Execute on-device Android voice actions (skip on Regenerate to avoid duplicate timers)
                        val confirmations = if (appendUserTurn && parsed.actions.isNotEmpty() && actionExecutor != null) {
                            parsed.actions.mapNotNull { actionExecutor.execute(it) }
                        } else emptyList()

                        if (confirmations.isNotEmpty()) {
                            _lastActionNotice.value = confirmations.joinToString(" • ")
                        }

                        val displayText = parsed.displayText.ifBlank {
                            confirmations.joinToString(". ").ifBlank { "Done." }
                        }

                        // On Regenerate success, replace the old assistant reply cleanly
                        if (!appendUserTurn && conversationHistory.lastOrNull()?.role == "assistant") {
                            conversationHistory.removeAt(conversationHistory.lastIndex)
                            runCatching { chatStore.deleteLastAssistantMessage(chatId) }
                        }

                        // Clear streaming bubble before persisting to prevent brief duplicate bubble flash
                        _streamingText.value = null
                        conversationHistory.add(ChatTurn(role = "assistant", text = displayText))
                        trimHistory()
                        runCatching {
                            chatStore.appendMessage(chatId, role = "assistant", text = displayText)
                        }.onFailure { e ->
                            logger.w(TAG, "Skipped persisting message (chat likely deleted): ${e.message}")
                        }

                        if (reply.sources.isNotEmpty()) {
                            logger.d(TAG, "Reply sources: ${reply.sources.map { it.title }}")
                        }

                        onTurnCompleted?.invoke()

                        if (speakResponse) {
                            val hadSpokenSomething = speakSession != null
                            if (streamed.isEmpty()) {
                                val buffer = StringBuilder(displayText)
                                drainCompleteSentences(buffer).forEach { enqueueSentence(it) }
                                enqueueSentence(buffer.toString().trim())
                            } else {
                                val tail = pendingSentence.toString().trim()
                                if (tail.isNotBlank()) {
                                    enqueueSentence(tail)
                                } else if (!hadSpokenSomething) {
                                    // Action-only reply: speak the confirmation so hands-free loop stays alive
                                    enqueueSentence(displayText)
                                }
                            }
                            finishSpeakSession()
                        } else {
                            setState(ConversationState.Idle)
                        }
                        _streamingText.value = null
                    },
                    onFailure = { error ->
                        logger.e(TAG, "LLM request failed", error)
                        _streamingText.value = null
                        failThinking(sanitizeUserError(error.message), speakResponse)
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e(TAG, "Unexpected turn failure", e)
                if (gen == turnGeneration) {
                    _streamingText.value = null
                    failThinking("Something went wrong — please try again.", speakResponse)
                }
            } finally {
                if (gen == turnGeneration && _state.value is ConversationState.Thinking && speakSession == null) {
                    _streamingText.value = null
                }
            }
        }
    }

    private suspend fun ensureActiveChat(firstText: String): Long = chatCreationMutex.withLock {
        _activeChatId.value?.let { return@withLock it }
        val title = cleanChatTitle(firstText)
        val id = chatStore.createChat(title)
        _activeChatId.value = id
        id
    }

    private fun trimHistory() {
        while (conversationHistory.size > MAX_HISTORY_TURNS) {
            conversationHistory.removeAt(0)
        }
    }

    private fun failThinking(message: String, wasVoiceQuery: Boolean) {
        _lastError.value = message
        onError?.invoke()
        setState(ConversationState.Idle)

        // In car mode the user can't tap the mic — resume listening after a brief pause
        // so the user has time to glance at the error and the loop survives a blip
        if (wasVoiceQuery && settings.value.carMode) {
            relistenJob?.cancel()
            relistenJob = scope.launch {
                delay(relistenDelayMs)
                if (_state.value is ConversationState.Idle) {
                    startListeningSilent()
                }
            }
        }
    }

    // ---- Settings -----------------------------------------------------------------------

    private fun applySettings(new: AppSettings) {
        val old = appliedSettings
        appliedSettings = new

        speech.continuousListening = new.continuousListening

        if (old?.carMode != new.carMode) {
            if (new.carMode) {
                logger.d(TAG, "Enabling car mode (Bluetooth SCO)")
                sco.start()
            } else if (old != null) {
                logger.d(TAG, "Disabling car mode (Bluetooth SCO)")
                sco.stop()
            }
            foreground.setActive(_state.value !is ConversationState.Idle || new.carMode)
        }
    }
}
