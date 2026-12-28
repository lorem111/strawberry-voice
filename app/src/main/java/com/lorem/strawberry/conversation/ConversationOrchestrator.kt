package com.lorem.strawberry.conversation

import com.lorem.strawberry.actions.ActionExecutor
import com.lorem.strawberry.actions.OfflineActionRouter
import com.lorem.strawberry.actions.VoiceAction
import com.lorem.strawberry.actions.VoiceActionParser
import com.lorem.strawberry.audio.AudioCueController
import com.lorem.strawberry.audio.NoOpAudioCueController
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.AudioFocusController
import com.lorem.strawberry.core.ChatStore
import com.lorem.strawberry.core.ChatSummary
import com.lorem.strawberry.core.ChatTurn
import com.lorem.strawberry.core.ForegroundController
import com.lorem.strawberry.core.LlmClient
import com.lorem.strawberry.core.NoOpAudioFocusController
import com.lorem.strawberry.core.ReplyCompletion
import com.lorem.strawberry.core.ScoController
import com.lorem.strawberry.core.SpeechInput
import com.lorem.strawberry.core.SpeechState
import com.lorem.strawberry.core.TtsEngine
import com.lorem.strawberry.core.TtsState
import com.lorem.strawberry.memory.MemoryRepository
import com.lorem.strawberry.llm.WebSearchRouter
import com.lorem.strawberry.memory.MemoryStore
import com.lorem.strawberry.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the conversation loop (listen/type → think → speak → listen) and chat threads.
 * Pure Kotlin apart from the injected interfaces, so the whole loop is unit-testable
 * with fakes.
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
    private val relistenDelayMs: Long = 250,
    private val fallbackTts: StateFlow<TtsEngine?> = MutableStateFlow(null),
    private val actionExecutor: ActionExecutor? = null,
    private val onTurnCompleted: (() -> Unit)? = null,
    private val onError: (() -> Unit)? = null,
    private val onLocalActionCompleted: ((VoiceAction) -> Unit)? = null,
    private val audioFocus: AudioFocusController = NoOpAudioFocusController,
    private val audioCue: AudioCueController = NoOpAudioCueController,
    private val isOnlineProvider: () -> Boolean = { true },
    private val memoryRepository: MemoryRepository? = null
) {

    companion object {
        private const val TAG = "ConversationOrchestrator"
        private const val MAX_TITLE_LENGTH = 40
        private const val MAX_HISTORY_TURNS = 100

        private val ABBREVIATIONS = setOf(
            "dr.", "mr.", "mrs.", "ms.", "prof.", "sr.", "jr.", "st.",
            "vs.", "etc.", "e.g.", "i.e.", "u.s.", "u.k.", "a.m.", "p.m.", "no.", "fig."
        )
        private val CLAUSE_BREAK = Regex("[,;:]\\s|—\\s")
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

        /** Strip markdown formatting & directives so TTS reads natural prose. */
        fun sanitizeForSpeech(text: String): String {
            val withoutMemory = MemoryStore.extractMemoryTags(text).first
            return VoiceActionParser.parse(withoutMemory).displayText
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

        /**
         * Finds the next true sentence boundary in [buffer], skipping common abbreviations
         * ("Dr.", "e.g.", "U.S."), numbered list markers ("1. "), decimal numbers ("3.14"),
         * and unclosed `[ACTION:` or `[MEMORY:` tags.
         */
        fun findSentenceBoundaryEnd(buffer: CharSequence): Int {
            var i = 0
            while (i < buffer.length - 1) {
                val c = buffer[i]
                if ((c == '.' || c == '!' || c == '?') && buffer[i + 1].isWhitespace()) {
                    val prefix = buffer.subSequence(0, i + 1).toString()
                    // Don't split inside an unclosed directive tag
                    val openBracket = prefix.lastIndexOf('[')
                    if (openBracket >= 0 && prefix.indexOf(']', openBracket) == -1) {
                        return -1
                    }
                    if (c == '.') {
                        // Extract token ending at this period
                        val wordStart = prefix.lastIndexOfAny(charArrayOf(' ', '\n', '\t', '(')) + 1
                        val token = prefix.substring(wordStart).lowercase()
                        val isAbbrev = token in ABBREVIATIONS
                        val isSingleInitial = token.length == 2 && token[0].isLetter()
                        val isListNumber = token.dropLast(1).all { it.isDigit() } && token.length <= 4
                        if (isAbbrev || isSingleInitial || isListNumber) {
                            i++
                            continue
                        }
                    }
                    return i + 2
                }
                i++
            }
            return -1
        }

        /** Fast contextual follow-up prompt chips based on the completed assistant reply. */
        fun buildFollowUpSuggestions(userText: String, assistantText: String): List<String> {
            val lower = assistantText.lowercase()
            return when {
                assistantText.contains("```") -> listOf(
                    "Explain this code line by line",
                    "Make it shorter",
                    "Show an example"
                )
                lower.contains("recipe") || lower.contains("ingredients") || lower.contains("cook") -> listOf(
                    "Make it faster",
                    "Suggest substitutions",
                    "Turn into a shopping list"
                )
                assistantText.length > 350 -> listOf(
                    "Summarize in 2 sentences",
                    "Give me a concrete example",
                    "Turn into action items"
                )
                else -> listOf(
                    "Explain deeper",
                    "Give an example",
                    "What should I do next?"
                )
            }
        }
    }

    private val _state = MutableStateFlow<ConversationState>(ConversationState.Idle)
    val state: StateFlow<ConversationState> = _state.asStateFlow()

    private val _activeChatId = MutableStateFlow<Long?>(null)
    val activeChatId: StateFlow<Long?> = _activeChatId.asStateFlow()

    val chats: Flow<List<ChatSummary>> = chatStore.chats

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

    private val _followUpSuggestions = MutableStateFlow<List<String>>(emptyList())
    val followUpSuggestions: StateFlow<List<String>> = _followUpSuggestions.asStateFlow()

    val partialSpeech: StateFlow<String> = speech.partialResults
    val audioLevel: StateFlow<Float> = speech.audioLevel

    private val conversationHistory = mutableListOf<ChatTurn>()
    private val chatCreationMutex = Mutex()
    private var appliedSettings: AppSettings? = null

    private var turnJob: Job? = null
    private var turnGeneration: Long = 0L
    private var relistenJob: Job? = null
    private var selectChatJob: Job? = null
    private var chatSelectionGeneration: Long = 0L
    private var pendingSelectChatId: Long? = null
    private var speechExplicitlyStopped: Boolean = false
    @Volatile
    private var externalSpeechConsumerActive: Boolean = false

    private inner class SpeakSession(
        var tts: TtsEngine,
        var autoRelisten: Boolean = true
    ) {
        val sentences = Channel<String>(Channel.UNLIMITED)
        var producerFinished: Boolean = false
        var playbackFinished: Boolean = false
        var playbackFailed: Boolean = false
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
                if (externalSpeechConsumerActive || speech.isDictationMode) return@collect
                val wordCount = partial.trim().split(Regex("\\s+")).count { it.isNotBlank() }
                if (wordCount >= 2 &&
                    _state.value is ConversationState.Speaking &&
                    settings.value.bargeIn
                ) {
                    logger.d(TAG, "Barge-in: user speech during TTS, cancelling active turn & playback")
                    cancelActiveTurn(resetToIdle = false)
                    audioFocus.requestForListening { stopListening() }
                    setState(ConversationState.Listening)
                }
            }
        }
    }

    // ---- Public intents -----------------------------------------------------------------

    /**
     * Suspends conversation speech-state handling while another screen (e.g. Voice Notes dictation)
     * owns the shared [SpeechInput] instance.
     */
    fun setExternalSpeechConsumerActive(active: Boolean) {
        externalSpeechConsumerActive = active
        if (active) {
            speechExplicitlyStopped = true
            cancelActiveTurn(resetToIdle = true)
            audioFocus.abandon()
        }
    }

    fun startListening() {
        logger.d(TAG, "startListening() called, state=${_state.value}")
        speechExplicitlyStopped = false
        cancelActiveTurn(resetToIdle = false)
        _followUpSuggestions.value = emptyList()
        audioFocus.requestForListening { stopListening() }
        audioCue.playListenStart(settings.value.carMode)
        speech.resetState()
        speech.startListening()
    }

    fun stopListening() {
        speechExplicitlyStopped = true
        relistenJob?.cancel()
        relistenJob = null
        speech.stopListening()
        if (_state.value is ConversationState.Listening) {
            setState(ConversationState.Idle)
        } else if (_state.value is ConversationState.Idle) {
            foreground.setActive(false)
        }
        audioFocus.abandon()
    }

    /**
     * Gracefully end speech capture and commit what the user already spoke;
     * if nothing has been spoken yet, cancels back to Idle.
     */
    fun finishListening() {
        relistenJob?.cancel()
        relistenJob = null
        speech.finishListening()
    }

    fun stopSpeaking() {
        speechExplicitlyStopped = true
        cancelActiveTurn(resetToIdle = true)
        speech.stopListening()
        audioFocus.abandon()
        foreground.setActive(false)
    }

    fun showTransientError(message: String) {
        _lastError.value = message
    }

    fun stopGenerating() {
        cancelActiveTurn(resetToIdle = true)
    }

    fun sendTextMessage(text: String, imagePaths: List<String> = emptyList()) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() && imagePaths.isEmpty()) return
        cancelActiveTurn(resetToIdle = false)
        speech.stopListening()
        submitQuery(
            text = trimmed,
            imagePaths = imagePaths,
            speakResponse = settings.value.speakTypedReplies,
            autoRelisten = false
        )
    }

    fun newChat() {
        chatSelectionGeneration++
        pendingSelectChatId = null
        selectChatJob?.cancel()
        selectChatJob = null
        cancelActiveTurn(resetToIdle = true)
        speech.stopListening()
        _activeChatId.value = null
        conversationHistory.clear()
        _lastError.value = null
        _lastActionNotice.value = null
        _followUpSuggestions.value = emptyList()
    }

    fun selectChat(chatId: Long) {
        if (_activeChatId.value == chatId && pendingSelectChatId == null) return
        if (pendingSelectChatId == chatId && selectChatJob?.isActive == true) return
        val selectionGen = ++chatSelectionGeneration
        pendingSelectChatId = chatId
        selectChatJob?.cancel()
        cancelActiveTurn(resetToIdle = true)
        speech.stopListening()
        _activeChatId.value = null
        conversationHistory.clear()
        _lastError.value = null
        _lastActionNotice.value = null
        _followUpSuggestions.value = emptyList()
        selectChatJob = scope.launch {
            try {
                val loaded = chatStore.getHistory(chatId).map {
                    ChatTurn(role = it.role, text = it.text, imagePaths = it.imagePaths)
                }
                if (selectionGen != chatSelectionGeneration) return@launch
                conversationHistory.clear()
                conversationHistory += loaded
                trimHistory()
                _activeChatId.value = chatId
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e(TAG, "Failed to load chat history for chatId=$chatId", e)
                if (selectionGen == chatSelectionGeneration) {
                    _lastError.value = "Couldn't load that conversation — please try again."
                }
            } finally {
                if (selectionGen == chatSelectionGeneration) {
                    pendingSelectChatId = null
                }
            }
        }
    }

    fun deleteChat(chatId: Long) {
        val isTargetActiveOrPending = _activeChatId.value == chatId || pendingSelectChatId == chatId
        if (isTargetActiveOrPending) {
            newChat()
        }
        scope.launch {
            try {
                chatStore.deleteChat(chatId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e(TAG, "Failed to delete chatId=$chatId", e)
            }
        }
    }

    fun clearError() {
        _lastError.value = null
    }

    fun clearActionNotice() {
        _lastActionNotice.value = null
    }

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

    fun regenerateLastReply() {
        val lastUser = conversationHistory.lastOrNull { it.role == "user" } ?: return
        cancelActiveTurn(resetToIdle = false)
        speech.stopListening()
        submitQuery(lastUser.text, lastUser.imagePaths, speakResponse = false, appendUserTurn = false)
    }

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
        // Run the microphone FGS while actively listening/thinking/speaking or pending auto-relisten
        foreground.setActive(new !is ConversationState.Idle || relistenJob?.isActive == true)
    }

    private fun handleSpeechState(speechState: SpeechState) {
        if (externalSpeechConsumerActive || speech.isDictationMode) return
        when (speechState) {
            is SpeechState.Idle -> {
                if (_state.value is ConversationState.Listening) {
                    setState(ConversationState.Idle)
                    audioFocus.abandon()
                }
            }
            is SpeechState.Listening -> {
                if (_state.value is ConversationState.Speaking) return
                _lastError.value = null
                setState(ConversationState.Listening)
            }
            is SpeechState.Result -> {
                // Reject late results that arrive after the user explicitly stopped listening/speaking
                if (speechExplicitlyStopped) {
                    logger.d(TAG, "Ignoring late speech result after explicit stop")
                    return
                }
                cancelActiveTurn(resetToIdle = false)
                val shouldFollowUp = settings.value.voiceFollowUpLoop || settings.value.continuousListening
                submitQuery(
                    text = speechState.text,
                    imagePaths = emptyList(),
                    speakResponse = true,
                    autoRelisten = shouldFollowUp
                )
            }
            is SpeechState.Error -> {
                // Ignore background barge-in recognizer errors while Thinking or Speaking
                if (_state.value is ConversationState.Speaking || _state.value is ConversationState.Thinking) {
                    logger.d(TAG, "Ignoring speech error during ${_state.value}: ${speechState.message}")
                    return
                }
                _lastError.value = sanitizeUserError(speechState.message)
                onError?.invoke()
                if (_state.value is ConversationState.Listening) {
                    setState(ConversationState.Idle)
                }
                audioFocus.abandon()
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
        speechExplicitlyStopped = false
        cancelSpeakSession()
        audioFocus.requestForListening { stopListening() }
        speech.resetState()
        speech.startListeningSilent()
    }

    // ---- Speak session (gapless sentence-pipelined TTS + prefetch + audio focus) ----------

    private fun ensureSpeakSession(autoRelisten: Boolean = true): Boolean {
        speakSession?.let { existing ->
            return !existing.playbackFailed
        }
        val tts = activeTts.value ?: fallbackTts.value
        if (tts == null) {
            logger.w(TAG, "No TTS engine available, skipping speech")
            return false
        }

        audioFocus.requestForSpeech(
            useVoiceCommunication = settings.value.carMode,
            ignoreTransientLoss = autoRelisten && settings.value.bargeIn
        ) {
            // Phone call or nav turn prompt took focus — pause smoothly
            cancelActiveTurn(resetToIdle = true)
        }

        val session = SpeakSession(tts, autoRelisten = autoRelisten)
        speakSession = session
        tts.beginSession()
        setState(ConversationState.Speaking)

        if (autoRelisten && settings.value.bargeIn) {
            speechExplicitlyStopped = false
            speech.resetState()
            speech.startListeningForBargeIn()
        } else {
            speech.stopListening()
        }

        session.job = scope.launch {
            var pendingNext: String? = null
            val iter = session.sentences.iterator()
            if (iter.hasNext()) {
                pendingNext = iter.next()
            }
            while (pendingNext != null) {
                val current = pendingNext
                // Peek next sentence if already buffered in channel, but only prefetch it AFTER
                // speak(current) has synchronously claimed its own prefetched Deferred.
                val bufferedNext = session.sentences.tryReceive().getOrNull()
                val ok = speakSentenceWithFailover(session, current) {
                    bufferedNext?.let { next -> session.tts.prefetch(next) }
                }
                if (!ok) {
                    session.tts.stop()
                    session.playbackFailed = true
                    break
                }
                pendingNext = bufferedNext ?: if (iter.hasNext()) iter.next() else null
            }
            if (!session.playbackFailed) {
                session.tts.endSessionAndAwaitPlayback()
            }
            session.playbackFinished = true
            tryCompleteSpeakSession(session)
        }
        return true
    }

    private suspend fun speakSentenceWithFailover(
        session: SpeakSession,
        sentence: String,
        onDispatched: () -> Unit = {}
    ): Boolean {
        if (trySpeakOnce(session.tts, sentence, onDispatched)) return true

        val backup = fallbackTts.value
        if (backup != null && backup !== session.tts) {
            logger.w(TAG, "Primary TTS (${session.tts.id}) failed; failing over to ${backup.id}")
            session.tts.stop()
            session.tts = backup
            backup.beginSession()
            _lastError.value = null
            return trySpeakOnce(backup, sentence, onDispatched)
        }
        return false
    }

    private suspend fun trySpeakOnce(
        engine: TtsEngine,
        sentence: String,
        onDispatched: () -> Unit = {}
    ): Boolean {
        val started = CompletableDeferred<TtsState>()
        val finished = CompletableDeferred<TtsState>()
        val armed = AtomicBoolean(false)
        // Dispatchers.Unconfined + UNDISPATCHED observes synchronous Speaking -> Idle transitions
        // immediately before StateFlow can conflate them across dispatchers.
        val observer = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            engine.state.collect { st ->
                if (!armed.get()) return@collect
                if (!started.isCompleted && (st is TtsState.Speaking || st is TtsState.Error)) {
                    started.complete(st)
                }
                if (started.isCompleted && st !is TtsState.Speaking) {
                    finished.complete(st)
                }
            }
        }
        try {
            armed.set(true)
            engine.speak(sentence)
            // speak() has synchronously claimed any matching prefetched Deferred; safe to prefetch next.
            onDispatched()
            val immediate = engine.state.value
            if (immediate is TtsState.Error || immediate is TtsState.Speaking) {
                started.complete(immediate)
            }
            val startState = withTimeoutOrNull(15_000L) { started.await() }
            if (startState == null || startState is TtsState.Error) {
                engine.stop()
                return false
            }
            val afterStart = engine.state.value
            if (afterStart !is TtsState.Speaking) {
                return afterStart !is TtsState.Error
            }
            val endState = withTimeoutOrNull(60_000L) { finished.await() }
            if (endState == null) {
                logger.w(TAG, "TTS completion timed out after 60s on ${engine.id}; stopping engine")
                engine.stop()
                return false
            }
            return endState !is TtsState.Error
        } finally {
            observer.cancel()
        }
    }

    private fun enqueueSentence(sentence: String, autoRelisten: Boolean = true) {
        val clean = sanitizeForSpeech(sentence)
        if (clean.isBlank()) return
        if (!ensureSpeakSession(autoRelisten = autoRelisten)) return
        speakSession?.sentences?.trySend(clean)
    }

    private fun finishSpeakSession(suppressAutoRelisten: Boolean = false) {
        val session = speakSession
        if (session == null) {
            if (_state.value is ConversationState.Thinking) {
                setState(ConversationState.Idle)
            }
            return
        }
        if (suppressAutoRelisten) {
            session.autoRelisten = false
        }
        session.producerFinished = true
        session.sentences.close()
        tryCompleteSpeakSession(session)
    }

    private fun cancelSpeakSession() {
        speakSession?.let {
            it.job?.cancel()
            it.sentences.close()
            it.tts.stop()
        }
        speakSession = null
        audioFocus.abandon()
    }

    private fun tryCompleteSpeakSession(session: SpeakSession) {
        if (speakSession !== session) return
        if (!session.producerFinished || !session.playbackFinished) {
            if (session.playbackFailed && !session.producerFinished && _state.value is ConversationState.Speaking) {
                audioFocus.abandon()
                speech.stopListening()
                setState(ConversationState.Thinking)
            }
            return
        }
        onSpeakSessionComplete(session)
    }

    private fun onSpeakSessionComplete(session: SpeakSession) {
        if (speakSession !== session) return
        speakSession = null
        audioFocus.abandon()
        val isExpectedState = _state.value is ConversationState.Speaking ||
            (session.playbackFailed && _state.value is ConversationState.Thinking)
        if (!isExpectedState) return

        val followUpEnabled = settings.value.voiceFollowUpLoop || settings.value.continuousListening
        val shouldRelisten = session.autoRelisten &&
            !speechExplicitlyStopped &&
            !externalSpeechConsumerActive &&
            !speech.isDictationMode &&
            followUpEnabled
        if (!shouldRelisten) {
            setState(ConversationState.Idle)
            return
        }

        // Launch relistenJob BEFORE transitioning to Idle so setState keeps the FGS warm across the gap
        relistenJob?.cancel()
        relistenJob = scope.launch {
            delay(relistenDelayMs)
            if (_state.value !is ConversationState.Idle || externalSpeechConsumerActive || speechExplicitlyStopped) {
                return@launch
            }
            if (speech.state.value is SpeechState.Listening) {
                setState(ConversationState.Listening)
            } else {
                logger.d(TAG, "Reply finished, triggering silent auto-listen")
                startListeningSilent()
            }
        }
        setState(ConversationState.Idle)
    }

    private fun drainCompleteSentences(buffer: StringBuilder, fastFirstClause: Boolean = false): List<String> {
        val sentences = mutableListOf<String>()
        while (true) {
            val end = findSentenceBoundaryEnd(buffer)
            if (end > 0) {
                val sentence = buffer.substring(0, end).trim()
                buffer.delete(0, end)
                if (sentence.isNotEmpty()) sentences += sentence
                continue
            }
            // Fast first-clause streaming: emit first spoken clause early on a natural pause
            // to shave 400–700ms off Time-To-First-Audio on longer spoken answers.
            if (fastFirstClause && sentences.isEmpty() && buffer.length >= 48) {
                val clauseMatch = CLAUSE_BREAK.find(buffer, startIndex = 36)
                if (clauseMatch != null) {
                    val prefix = buffer.substring(0, clauseMatch.range.last + 1)
                    val openBracket = prefix.lastIndexOf('[')
                    if (openBracket == -1 || prefix.indexOf(']', openBracket) != -1) {
                        val clause = prefix.trim()
                        buffer.delete(0, clauseMatch.range.last + 1)
                        if (clause.isNotEmpty()) sentences += clause
                    }
                }
            }
            break
        }
        return sentences
    }

    private fun buildEffectiveSystemPrompt(): String {
        val base = systemPrompt()
        val mems = memoryRepository?.memories?.value.orEmpty()
        if (mems.isEmpty()) return base
        val memBlock = mems.joinToString("\n") { "- $it" }
        return "$base\n\nPersonal preferences remembered for this user (apply naturally when relevant):\n$memBlock"
    }

    // ---- Query handling -----------------------------------------------------------------

    private fun submitQuery(
        text: String,
        imagePaths: List<String>,
        speakResponse: Boolean,
        appendUserTurn: Boolean = true,
        autoRelisten: Boolean = speakResponse
    ) {
        logger.d(TAG, "User query (speak=$speakResponse, images=${imagePaths.size}, chars=${text.length})")

        cancelActiveTurn(resetToIdle = false)
        val gen = ++turnGeneration
        val selectionGen = chatSelectionGeneration
        val expectedSelectChatId = pendingSelectChatId
        setState(ConversationState.Thinking)
        _streamingText.value = null
        _lastError.value = null
        _lastActionNotice.value = null
        _followUpSuggestions.value = emptyList()

        turnJob = scope.launch {
            try {
                // If the user tapped a chat and immediately sent a message, wait for that selection
                // to finish loading instead of targeting the previous chat.
                val pendingSelect = selectChatJob
                if (pendingSelect != null && pendingSelect.isActive) {
                    pendingSelect.join()
                }
                if (gen != turnGeneration || selectionGen != chatSelectionGeneration) return@launch
                if (expectedSelectChatId != null && _activeChatId.value != expectedSelectChatId) {
                    failThinking("Couldn't load that conversation — please try again.", speakResponse)
                    return@launch
                }

                val chatId = try {
                    ensureActiveChat(text.ifBlank { "Image" }, selectionGen)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e(TAG, "Failed to create chat", e)
                    failThinking("Couldn't save your message — please try again.", speakResponse)
                    return@launch
                } ?: return@launch
                if (gen != turnGeneration || selectionGen != chatSelectionGeneration) return@launch

                // Direct explicit "Remember that ..." capture (works offline too!)
                val explicitMemory = if (appendUserTurn && imagePaths.isEmpty()) {
                    MemoryStore.extractExplicitRemember(text)
                } else null
                if (explicitMemory != null && memoryRepository != null) {
                    if (!persistUserMessage(chatId, text, emptyList(), speakResponse)) return@launch
                    val saved = memoryRepository.addMemory(explicitMemory)
                    conversationHistory.add(ChatTurn(role = "user", text = text))
                    val replyText = if (saved) "Got it — I'll remember that: $explicitMemory." else "I already have that saved in your memory."
                    _lastActionNotice.value = "Remembered: ${explicitMemory.take(42)}"
                    audioCue.playActionDone(settings.value.carMode)
                    persistAssistantMessage(chatId, replyText, replaceLast = false)
                    if (speakResponse) {
                        enqueueSentence(replyText, autoRelisten = autoRelisten)
                        finishSpeakSession(suppressAutoRelisten = !autoRelisten)
                    } else {
                        setState(ConversationState.Idle)
                    }
                    return@launch
                }

                // Offline / zero-latency fast-path for local device actions (timers, alarms, media, open app, maps)
                if (appendUserTurn && imagePaths.isEmpty() && actionExecutor != null) {
                    val localAction = OfflineActionRouter.tryMatch(text)
                    if (localAction != null) {
                        val confirmation = actionExecutor.execute(localAction)
                        if (confirmation != null) {
                            logger.d(TAG, "Executed offline fast-path action (${localAction::class.simpleName})")
                            if (!persistUserMessage(chatId, text, emptyList(), speakResponse)) return@launch
                            conversationHistory.add(ChatTurn(role = "user", text = text))
                            _lastActionNotice.value = confirmation
                            audioCue.playActionDone(settings.value.carMode)
                            val replyText = "$confirmation."
                            persistAssistantMessage(chatId, replyText, replaceLast = false)
                            onLocalActionCompleted?.invoke(localAction)
                            onTurnCompleted?.invoke()
                            if (speakResponse) {
                                enqueueSentence(replyText, autoRelisten = autoRelisten)
                                finishSpeakSession(suppressAutoRelisten = !autoRelisten)
                            } else {
                                setState(ConversationState.Idle)
                            }
                            return@launch
                        }
                    }
                }

                val requestHistory: List<ChatTurn> = if (appendUserTurn) {
                    if (!persistUserMessage(chatId, text, imagePaths, speakResponse)) return@launch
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

                // Fast-fail cleanly when offline instead of hanging on a socket timeout
                if (!isOnlineProvider()) {
                    failThinking("You're offline — please reconnect to ask questions.", speakResponse)
                    return@launch
                }

                // Wait briefly if Guest Mode credentials are still finishing initial provisioning
                // so the very first query after cold install succeeds seamlessly.
                val llm = activeLlm.value
                    ?: withTimeoutOrNull(10_000L) {
                        activeLlm.filterNotNull().first()
                    }
                if (gen != turnGeneration) return@launch
                if (llm == null) {
                    failThinking("Connecting to Strawberry — please try again in a moment.", speakResponse)
                    return@launch
                }

                val streamed = StringBuilder()
                val pendingSentence = StringBuilder()
                var sentFirstChunk = false
                val llmStartNanos = System.nanoTime()
                var loggedTtft = false

                val useWebSearch = WebSearchRouter.shouldUseWebSearch(text, userSettingEnabled = true)
                val result = llm.chat(requestHistory, buildEffectiveSystemPrompt(), useWebSearch = useWebSearch) { delta ->
                    if (gen != turnGeneration) return@chat
                    if (!loggedTtft && delta.isNotEmpty()) {
                        loggedTtft = true
                        val ttftMs = (System.nanoTime() - llmStartNanos) / 1_000_000L
                        logger.d(TAG, "LLM TTFT=${ttftMs}ms (speak=$speakResponse)")
                    }
                    streamed.append(delta)
                    _streamingText.value = VoiceActionParser.stripForStreaming(
                        MemoryStore.stripForStreaming(streamed.toString())
                    )
                    if (speakResponse) {
                        pendingSentence.append(delta)
                        val chunks = drainCompleteSentences(pendingSentence, fastFirstClause = !sentFirstChunk)
                        if (chunks.isNotEmpty()) {
                            sentFirstChunk = true
                            chunks.forEach { enqueueSentence(it, autoRelisten = autoRelisten) }
                        }
                    }
                }

                if (gen != turnGeneration) return@launch

                result.fold(
                    onSuccess = { reply ->
                        val isInterrupted = reply.completion == ReplyCompletion.INTERRUPTED ||
                            reply.completion == ReplyCompletion.PROVIDER_ERROR

                        if (isInterrupted) {
                            val partialDisplay = VoiceActionParser.stripForStreaming(
                                MemoryStore.stripForStreaming(reply.text)
                            ).trim().ifBlank { reply.text.trim() }

                            persistAssistantMessage(
                                chatId = chatId,
                                displayText = partialDisplay,
                                replaceLast = !appendUserTurn
                            )
                            _lastError.value = "Response was interrupted — tap Regenerate to retry."

                            if (speakResponse && speakSession != null) {
                                finishSpeakSession(suppressAutoRelisten = true)
                            } else {
                                setState(ConversationState.Idle)
                            }
                            return@fold
                        }

                        val (noMemText, newMemories) = MemoryStore.extractMemoryTags(reply.text)
                        val parsed = VoiceActionParser.parse(noMemText)

                        val notices = mutableListOf<String>()
                        if (newMemories.isNotEmpty() && memoryRepository != null) {
                            newMemories.forEach { fact ->
                                if (memoryRepository.addMemory(fact)) {
                                    notices += "Remembered: ${fact.take(36)}"
                                }
                            }
                        }

                        val confirmations = if (appendUserTurn && parsed.actions.isNotEmpty() && actionExecutor != null) {
                            parsed.actions.mapNotNull { actionExecutor.execute(it) }
                        } else emptyList()
                        notices += confirmations

                        if (notices.isNotEmpty()) {
                            _lastActionNotice.value = notices.joinToString(" • ")
                            audioCue.playActionDone(settings.value.carMode)
                        }

                        val displayText = parsed.displayText.ifBlank {
                            confirmations.joinToString(". ").ifBlank { "Done." }
                        }

                        persistAssistantMessage(
                            chatId = chatId,
                            displayText = displayText,
                            replaceLast = !appendUserTurn
                        )

                        if (reply.sources.isNotEmpty()) {
                            logger.d(TAG, "Reply sources count=${reply.sources.size}")
                        }

                        _followUpSuggestions.value = buildFollowUpSuggestions(text, displayText)
                        onTurnCompleted?.invoke()

                        if (speakResponse) {
                            val hadSpokenSomething = speakSession != null
                            if (streamed.isEmpty()) {
                                val buffer = StringBuilder(displayText)
                                drainCompleteSentences(buffer).forEach { enqueueSentence(it, autoRelisten = autoRelisten) }
                                enqueueSentence(buffer.toString().trim(), autoRelisten = autoRelisten)
                            } else {
                                val tail = pendingSentence.toString().trim()
                                if (tail.isNotBlank()) {
                                    enqueueSentence(tail, autoRelisten = autoRelisten)
                                } else if (!hadSpokenSomething) {
                                    enqueueSentence(displayText, autoRelisten = autoRelisten)
                                }
                            }
                            finishSpeakSession(suppressAutoRelisten = !autoRelisten)
                        } else {
                            setState(ConversationState.Idle)
                        }
                    },
                    onFailure = { error ->
                        logger.e(TAG, "LLM request failed", error)
                        if (speakSession != null) {
                            cancelSpeakSession()
                        }
                        _streamingText.value = null
                        failThinking(sanitizeUserError(error.message), speakResponse)
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e(TAG, "Unexpected turn failure", e)
                if (gen == turnGeneration) {
                    if (speakSession != null) {
                        cancelSpeakSession()
                    }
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

    private suspend fun persistUserMessage(
        chatId: Long,
        text: String,
        imagePaths: List<String>,
        speakResponse: Boolean
    ): Boolean {
        return try {
            chatStore.appendMessage(chatId, role = "user", text = text, imagePaths = imagePaths)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(TAG, "Failed to persist user message", e)
            failThinking("Couldn't save your message — please try again.", speakResponse)
            false
        }
    }

    private suspend fun persistAssistantMessage(
        chatId: Long,
        displayText: String,
        replaceLast: Boolean
    ) {
        val replacingExisting = replaceLast && conversationHistory.lastOrNull()?.role == "assistant"
        if (replacingExisting) {
            val previousAssistant = conversationHistory.last()
            var deletedOld = false
            try {
                chatStore.deleteLastAssistantMessage(chatId)
                deletedOld = true
                chatStore.appendMessage(chatId, role = "assistant", text = displayText)
                conversationHistory.removeAt(conversationHistory.lastIndex)
                conversationHistory.add(ChatTurn(role = "assistant", text = displayText))
                trimHistory()
                _streamingText.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e(TAG, "Failed to persist regenerated assistant message", e)
                if (deletedOld) {
                    // Best-effort restore so regeneration failure doesn't silently drop prior history
                    try {
                        chatStore.appendMessage(chatId, role = "assistant", text = previousAssistant.text)
                    } catch (restoreErr: CancellationException) {
                        throw restoreErr
                    } catch (_: Exception) {
                    }
                }
                _streamingText.value = displayText
                _lastError.value = "Couldn't save the reply — please try again."
                onError?.invoke()
            }
            return
        }

        try {
            chatStore.appendMessage(chatId, role = "assistant", text = displayText)
            _streamingText.value = null
            conversationHistory.add(ChatTurn(role = "assistant", text = displayText))
            trimHistory()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to persist assistant message: ${e.message}")
            _streamingText.value = displayText
            _lastError.value = "Couldn't save the reply — please try again."
            onError?.invoke()
        }
    }

    private suspend fun ensureActiveChat(firstText: String, expectedSelectionGen: Long): Long? = chatCreationMutex.withLock {
        if (expectedSelectionGen != chatSelectionGeneration) return@withLock null
        _activeChatId.value?.let { return@withLock it }
        val title = cleanChatTitle(firstText)
        val id = chatStore.createChat(title)
        if (expectedSelectionGen != chatSelectionGeneration) {
            try {
                chatStore.deleteChat(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            return@withLock null
        }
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

        // In Car Mode, speak a brief calm notice through the managed speak session so
        // auto-relisten waits until the error finishes playing instead of hearing itself.
        if (wasVoiceQuery && settings.value.carMode) {
            enqueueSentence(message, autoRelisten = true)
            finishSpeakSession()
        } else {
            setState(ConversationState.Idle)
        }
    }

    // ---- Settings -----------------------------------------------------------------------

    private fun applySettings(new: AppSettings) {
        val old = appliedSettings
        appliedSettings = new

        speech.continuousListening = new.continuousListening

        if (old?.carMode != new.carMode) {
            if (new.carMode) {
                logger.d(TAG, "Arming car mode (Bluetooth SCO)")
                sco.start()
            } else if (old != null) {
                logger.d(TAG, "Disabling car mode (Bluetooth SCO)")
                sco.stop()
            }
            foreground.setActive(_state.value !is ConversationState.Idle)
        }
    }
}
