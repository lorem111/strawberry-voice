package com.lorem.strawberry.conversation

import com.lorem.strawberry.actions.ActionExecutor
import com.lorem.strawberry.actions.OfflineActionRouter
import com.lorem.strawberry.actions.VoiceAction
import com.lorem.strawberry.actions.VoiceActionParser
import com.lorem.strawberry.core.ChatTurn
import com.lorem.strawberry.core.LlmClient
import com.lorem.strawberry.core.LlmReply
import com.lorem.strawberry.core.ReplyCompletion
import com.lorem.strawberry.core.TtsEngine
import com.lorem.strawberry.memory.MemoryStore
import com.lorem.strawberry.settings.AppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Orchestrator collectors run on runTest's backgroundScope, so tests drive them with
 * runCurrent()/advanceTimeBy() — advanceUntilIdle() intentionally skips background work.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationOrchestratorTest {

    private val speech = FakeSpeechInput()
    private val sco = FakeSco()
    private val tts = FakeTts()
    private val foreground = FakeForeground()
    private val chatStore = FakeChatStore()
    private val activeTts = MutableStateFlow<TtsEngine?>(tts)
    private val activeLlm = MutableStateFlow<LlmClient?>(null)
    private val settings = MutableStateFlow(AppSettings())

    private fun TestScope.createOrchestrator(): ConversationOrchestrator {
        val orchestrator = ConversationOrchestrator(
            scope = backgroundScope,
            speech = speech,
            sco = sco,
            chatStore = chatStore,
            activeTts = activeTts,
            activeLlm = activeLlm,
            settings = settings,
            foreground = foreground,
            logger = NoopLogger(),
            systemPrompt = { "test prompt" }
        )
        runCurrent() // let the collectors start
        return orchestrator
    }

    @Test
    fun `voice utterance flows through llm to tts, then auto-relistens`() = runTest {
        activeLlm.value = FakeLlm(Result.success(LlmReply("hi there")))
        val orchestrator = createOrchestrator()

        speech.emitResult("hello")
        runCurrent()

        assertEquals(listOf("hi there"), tts.spoken)
        assertEquals(ConversationState.Speaking, orchestrator.state.value)
        assertEquals(2, orchestrator.messages.value.size)
        assertEquals("hello", orchestrator.messages.value[0].content)
        assertEquals("hi there", orchestrator.messages.value[1].content)
        assertFalse(orchestrator.messages.value.any { it.isLoading })

        tts.finishSpeaking()
        runCurrent()
        advanceTimeBy(301)
        runCurrent()

        assertEquals(1, speech.silentStartCalls)
        assertEquals(ConversationState.Listening, orchestrator.state.value)
    }

    @Test
    fun `typed message gets reply but is not spoken`() = runTest {
        activeLlm.value = FakeLlm(Result.success(LlmReply("typed reply")))
        val orchestrator = createOrchestrator()

        orchestrator.sendTextMessage("hello from keyboard")
        runCurrent()

        assertTrue(tts.spoken.isEmpty())
        assertEquals(ConversationState.Idle, orchestrator.state.value)
        assertEquals(2, orchestrator.messages.value.size)
        assertEquals("typed reply", orchestrator.messages.value[1].content)
        // No auto-relisten for typed messages
        assertEquals(0, speech.silentStartCalls)
    }

    @Test
    fun `typed message with images carries them into history and store`() = runTest {
        val llm = FakeLlm(Result.success(LlmReply("nice photos")))
        activeLlm.value = llm
        val orchestrator = createOrchestrator()

        orchestrator.sendTextMessage("what is this?", imagePaths = listOf("/data/img.jpg", "/data/img2.jpg"))
        runCurrent()

        assertEquals(listOf("/data/img.jpg", "/data/img2.jpg"), llm.lastHistory.first().imagePaths)
        assertEquals(listOf("/data/img.jpg", "/data/img2.jpg"), orchestrator.messages.value[0].imagePaths)
    }

    @Test
    fun `first message creates a chat titled from the text`() = runTest {
        activeLlm.value = FakeLlm(Result.success(LlmReply("reply")))
        val orchestrator = createOrchestrator()

        assertNull(orchestrator.activeChatId.value)
        orchestrator.sendTextMessage("plan my weekend trip to the mountains please and thanks")
        runCurrent()

        assertNotNull(orchestrator.activeChatId.value)
        val chat = chatStore.chats.first().single()
        assertTrue(chat.title.length <= 40)
        assertTrue(chat.title.startsWith("Plan my weekend trip"))
    }

    @Test
    fun `switching chats loads that thread's history for the llm`() = runTest {
        val llm = FakeLlm(Result.success(LlmReply("first reply")))
        activeLlm.value = llm
        val orchestrator = createOrchestrator()

        orchestrator.sendTextMessage("first chat message")
        runCurrent()
        val firstChatId = orchestrator.activeChatId.value!!

        orchestrator.newChat()
        runCurrent()
        orchestrator.sendTextMessage("second chat message")
        runCurrent()
        assertEquals(1, llm.lastHistory.size) // fresh thread: only the new user turn

        orchestrator.selectChat(firstChatId)
        runCurrent()
        assertEquals(firstChatId, orchestrator.activeChatId.value)
        assertEquals(2, orchestrator.messages.value.size)

        orchestrator.sendTextMessage("follow-up in first chat")
        runCurrent()
        // History: first message, first reply, follow-up
        assertEquals(3, llm.lastHistory.size)
        assertEquals("first chat message", llm.lastHistory[0].text)
    }

    @Test
    fun `deleting the active chat resets to a fresh thread`() = runTest {
        activeLlm.value = FakeLlm(Result.success(LlmReply("reply")))
        val orchestrator = createOrchestrator()

        orchestrator.sendTextMessage("hello")
        runCurrent()
        val chatId = orchestrator.activeChatId.value!!

        orchestrator.deleteChat(chatId)
        runCurrent()

        assertNull(orchestrator.activeChatId.value)
        assertTrue(orchestrator.messages.value.isEmpty())
        assertTrue(chatStore.chats.first().isEmpty())
    }

    @Test
    fun `llm failure surfaces error, shows no loading bubble, returns to idle`() = runTest {
        activeLlm.value = FakeLlm(Result.failure(Exception("boom")))
        val orchestrator = createOrchestrator()

        speech.emitResult("hello")
        runCurrent()

        assertEquals(ConversationState.Idle, orchestrator.state.value)
        assertNotNull(orchestrator.lastError.value)
        assertTrue(orchestrator.lastError.value!!.contains("boom"))
        // User message persisted, loading bubble gone
        assertEquals(1, orchestrator.messages.value.size)
        assertTrue(orchestrator.messages.value[0].isUser)
        assertFalse(orchestrator.messages.value.any { it.isLoading })
        assertTrue(tts.spoken.isEmpty())
    }

    @Test
    fun `car mode keepalive starts on thinking and stops on llm failure`() = runTest {
        settings.value = AppSettings(carMode = true)
        activeLlm.value = FakeLlm(Result.failure(Exception("network down")))
        createOrchestrator()

        speech.emitResult("hello")
        runCurrent()

        // The keepalive must not leak when the LLM fails (the original car-mode bug)
        assertEquals(1, sco.keepaliveStartCount)
        assertFalse(sco.keepaliveActive)
        assertEquals(1, sco.keepaliveStopCount)

        // Car mode speaks the error notice first, then resumes listening after it finishes
        assertEquals(1, tts.spoken.size)
        tts.finishSpeaking()
        runCurrent()
        advanceTimeBy(301)
        runCurrent()
        assertEquals(1, speech.silentStartCalls)
    }

    @Test
    fun `car mode keepalive stops when speaking starts`() = runTest {
        settings.value = AppSettings(carMode = true)
        activeLlm.value = FakeLlm(Result.success(LlmReply("answer")))
        val orchestrator = createOrchestrator()

        speech.emitResult("question")
        runCurrent()

        assertFalse(sco.keepaliveActive)
        assertEquals(1, sco.keepaliveStartCount)
        assertEquals(1, sco.keepaliveStopCount)
        assertEquals(ConversationState.Speaking, orchestrator.state.value)
    }

    @Test
    fun `missing llm produces friendly configuration error`() = runTest {
        activeLlm.value = null
        val orchestrator = createOrchestrator()

        speech.emitResult("hello")
        runCurrent()
        // Wait past the 10s guest-provisioning grace window
        advanceTimeBy(10_001)
        runCurrent()

        assertEquals(ConversationState.Idle, orchestrator.state.value)
        assertTrue(orchestrator.lastError.value!!.contains("Connecting to Strawberry"))
    }

    @Test
    fun `first guest query waits for delayed llm provisioning and succeeds once`() = runTest {
        activeLlm.value = null
        val orchestrator = createOrchestrator()

        orchestrator.sendTextMessage("what is 2 plus 2?")
        runCurrent()
        assertEquals(ConversationState.Thinking, orchestrator.state.value)

        // Credentials finish provisioning 500ms later
        advanceTimeBy(500)
        val readyLlm = FakeLlm(Result.success(LlmReply("4.")))
        activeLlm.value = readyLlm
        runCurrent()

        assertEquals(ConversationState.Idle, orchestrator.state.value)
        assertNull(orchestrator.lastError.value)
        assertEquals(2, orchestrator.messages.value.size)
        assertEquals("4.", orchestrator.messages.value[1].content)
    }

    @Test
    fun `stopSpeaking stops barge-in mic and ignores late speech results`() = runTest {
        settings.value = AppSettings(bargeIn = true)
        activeLlm.value = FakeLlm(Result.success(LlmReply("a very long reply.")))
        val orchestrator = createOrchestrator()

        speech.emitResult("hi")
        runCurrent()
        assertEquals(ConversationState.Speaking, orchestrator.state.value)

        orchestrator.stopSpeaking()
        runCurrent()
        assertEquals(ConversationState.Idle, orchestrator.state.value)
        assertFalse(foreground.serviceRunning)

        // A late SpeechState.Result from the cancelled recognizer must be ignored
        val beforeCount = orchestrator.messages.value.size
        speech.emitResult("ghost utterance")
        runCurrent()
        assertEquals(beforeCount, orchestrator.messages.value.size)
        assertEquals(ConversationState.Idle, orchestrator.state.value)
    }

    @Test
    fun `voice reply strips markdown syntax before sending to tts`() = runTest {
        activeLlm.value = FakeLlm(Result.success(LlmReply("**Hello** *world*! Check [this link](https://example.com) and `code`.")))
        val orchestrator = createOrchestrator()

        speech.emitResult("format test")
        runCurrent()

        assertEquals("Hello world!", tts.spoken.first())
        tts.finishSpeaking()
        runCurrent()
        assertEquals(listOf("Hello world!", "Check this link and code."), tts.spoken)
        // Original rich text is preserved in chat bubbles
        assertEquals("**Hello** *world*! Check [this link](https://example.com) and `code`.", orchestrator.messages.value[1].content)
    }

    @Test
    fun `missing tts still records the reply and returns to idle`() = runTest {
        activeTts.value = null
        activeLlm.value = FakeLlm(Result.success(LlmReply("text only")))
        val orchestrator = createOrchestrator()

        speech.emitResult("hello")
        runCurrent()

        assertEquals(ConversationState.Idle, orchestrator.state.value)
        assertEquals("text only", orchestrator.messages.value[1].content)
    }

    @Test
    fun `newChat starts a fresh thread and history`() = runTest {
        activeLlm.value = FakeLlm(Result.success(LlmReply("reply")))
        val orchestrator = createOrchestrator()

        speech.emitResult("hello")
        runCurrent()
        orchestrator.newChat()
        runCurrent()

        assertTrue(orchestrator.messages.value.isEmpty())
        assertNull(orchestrator.lastError.value)
        assertEquals(ConversationState.Idle, orchestrator.state.value)

        // Next utterance starts a fresh history (just the new user message)
        val llm = FakeLlm(Result.success(LlmReply("fresh")))
        activeLlm.value = llm
        speech.emitResult("new conversation")
        runCurrent()
        assertEquals(1, llm.lastHistory.count { it.role == "user" })
    }

    @Test
    fun `streamed reply speaks sentence by sentence as deltas arrive`() = runTest {
        activeLlm.value = FakeLlm(
            Result.success(LlmReply("Hello there. How are you today")),
            deltas = listOf("Hello ", "there. ", "How are ", "you today")
        )
        val orchestrator = createOrchestrator()

        speech.emitResult("hi")
        runCurrent()

        // First complete sentence is already playing while the rest streams/queues
        assertEquals(listOf("Hello there."), tts.spoken)
        assertEquals(ConversationState.Speaking, orchestrator.state.value)

        tts.finishSpeaking() // first sentence done -> queued sentence starts
        runCurrent()
        assertEquals(listOf("Hello there.", "How are you today"), tts.spoken)
        assertEquals(ConversationState.Speaking, orchestrator.state.value)

        tts.finishSpeaking() // second sentence done -> session drains
        runCurrent()
        advanceTimeBy(301)
        runCurrent()
        assertEquals(ConversationState.Listening, orchestrator.state.value)
    }

    @Test
    fun `streamed text appears as a transient bubble while thinking`() = runTest {
        // Reply with no sentence terminator: stays in Thinking while streaming
        activeLlm.value = FakeLlm(
            Result.success(LlmReply("partial answer")),
            deltas = listOf("partial ", "answer")
        )
        val orchestrator = createOrchestrator()

        orchestrator.sendTextMessage("question")
        runCurrent()

        // Stream completed: persisted message visible, no transient bubble left
        assertEquals(2, orchestrator.messages.value.size)
        assertEquals("partial answer", orchestrator.messages.value[1].content)
        assertFalse(orchestrator.messages.value.any { it.isLoading })
    }

    @Test
    fun `barge-in cancels playback and returns to listening`() = runTest {
        settings.value = AppSettings(bargeIn = true)
        activeLlm.value = FakeLlm(Result.success(LlmReply("a very long reply.")))
        val orchestrator = createOrchestrator()

        speech.emitResult("hi")
        runCurrent()
        assertEquals(ConversationState.Speaking, orchestrator.state.value)
        // Barge-in keeps the mic hot during TTS
        assertEquals(1, speech.silentStartCalls)

        // User starts talking over the assistant
        speech.partialResults.value = "wait actually"
        runCurrent()

        assertEquals(ConversationState.Listening, orchestrator.state.value)
        // A new utterance then flows through normally
        activeLlm.value = FakeLlm(Result.success(LlmReply("interrupted reply.")))
        speech.emitResult("wait actually tell me a joke")
        runCurrent()
        assertEquals(ConversationState.Speaking, orchestrator.state.value)
        assertTrue(tts.spoken.contains("interrupted reply."))
    }

    @Test
    fun `history sent to llm is capped at 100 turns`() = runTest {
        val llm = FakeLlm(Result.success(LlmReply("ok")))
        activeLlm.value = llm
        val orchestrator = createOrchestrator()

        repeat(60) { i ->
            orchestrator.sendTextMessage("message $i")
            runCurrent()
        }

        // 60 exchanges = 120 turns; cap keeps the most recent 100 (99 prior + the new one)
        assertEquals(100, llm.lastHistory.size)
        assertEquals("message 59", llm.lastHistory.last().text)
    }

    @Test
    fun `car mode setting toggles sco connection`() = runTest {
        createOrchestrator()

        settings.value = AppSettings(carMode = true)
        runCurrent()
        assertTrue(sco.scoStarted)

        settings.value = AppSettings(carMode = false)
        runCurrent()
        assertFalse(sco.scoStarted)
    }

    @Test
    fun `foreground service tracks conversation activity`() = runTest {
        activeLlm.value = FakeLlm(Result.success(LlmReply("hi")))
        val orchestrator = createOrchestrator()

        orchestrator.startListening()
        runCurrent()
        assertTrue(foreground.serviceRunning)

        speech.emitResult("hello")
        runCurrent()
        assertTrue(foreground.serviceRunning) // speaking

        tts.finishSpeaking()
        runCurrent()
        orchestrator.stopListening()
        speech.resetState()
        runCurrent()
        assertFalse(foreground.serviceRunning)
    }

    @Test
    fun `primary tts failure seamlessly fails over to fallback local tts`() = runTest {
        val primary = FakeTts(id = "cartesia", failNextSpeak = true)
        val backup = FakeTts(id = "local")
        activeTts.value = primary
        activeLlm.value = FakeLlm(Result.success(LlmReply("Backup voice works.")))

        val orchestrator = ConversationOrchestrator(
            scope = backgroundScope,
            speech = speech,
            sco = sco,
            chatStore = chatStore,
            activeTts = activeTts,
            activeLlm = activeLlm,
            settings = settings,
            foreground = foreground,
            logger = NoopLogger(),
            systemPrompt = { "test" },
            fallbackTts = MutableStateFlow(backup)
        )
        runCurrent()

        speech.emitResult("hello")
        runCurrent()

        assertTrue(primary.spoken.isEmpty())
        assertEquals(listOf("Backup voice works."), backup.spoken)
        assertEquals(ConversationState.Speaking, orchestrator.state.value)
        assertNull(orchestrator.lastError.value)
    }

    @Test
    fun `voice action parser extracts timer and strips raw directive tag`() {
        val parsed = VoiceActionParser.parse("Setting a timer for 10 minutes!\n[ACTION:timer|600|Pasta]")
        assertEquals("Setting a timer for 10 minutes!", parsed.displayText)
        assertEquals(1, parsed.actions.size)
        assertEquals(VoiceAction.SetTimer(600, "Pasta"), parsed.actions.first())
    }

    @Test
    fun `regenerate replaces last assistant message instead of duplicating`() = runTest {
        val llm = FakeLlm(Result.success(LlmReply("first answer")))
        activeLlm.value = llm
        val orchestrator = createOrchestrator()

        orchestrator.sendTextMessage("question")
        runCurrent()
        assertEquals(2, orchestrator.messages.value.size)
        assertEquals("first answer", orchestrator.messages.value[1].content)

        llm.reply = Result.success(LlmReply("better answer"))
        orchestrator.regenerateLastReply()
        runCurrent()

        assertEquals(2, orchestrator.messages.value.size)
        assertEquals("question", orchestrator.messages.value[0].content)
        assertEquals("better answer", orchestrator.messages.value[1].content)
    }

    @Test
    fun `offline action router matches timers, media, navigation, and ignores chat`() {
        assertEquals(
            VoiceAction.SetTimer(300, "pasta"),
            OfflineActionRouter.tryMatch("Set a 5 minute timer for pasta")
        )
        assertEquals(
            VoiceAction.SetAlarm(7, 30, "gym"),
            OfflineActionRouter.tryMatch("Set an alarm for 7:30 am for gym")
        )
        assertEquals(
            VoiceAction.MediaControl("pause"),
            OfflineActionRouter.tryMatch("pause music")
        )
        assertEquals(
            VoiceAction.Navigate("home"),
            OfflineActionRouter.tryMatch("navigate to home")
        )
        assertEquals(
            VoiceAction.OpenApp("Spotify"),
            OfflineActionRouter.tryMatch("open Spotify")
        )
        assertNull(OfflineActionRouter.tryMatch("explain quantum computing simply"))
    }

    @Test
    fun `smart sentence splitter skips abbreviations and decimals`() = runTest {
        activeLlm.value = FakeLlm(
            Result.success(LlmReply("Dr. Smith paid 3.14 dollars on St. Patrick's Day. Everything worked great!"))
        )
        createOrchestrator()

        speech.emitResult("test abbreviations")
        runCurrent()

        assertEquals(listOf("Dr. Smith paid 3.14 dollars on St. Patrick's Day."), tts.spoken)
        tts.finishSpeaking()
        runCurrent()
        assertEquals(
            listOf("Dr. Smith paid 3.14 dollars on St. Patrick's Day.", "Everything worked great!"),
            tts.spoken
        )
    }

    @Test
    fun `memory parser extracts inline tags and explicit remember commands`() {
        val (cleaned, facts) = MemoryStore.extractMemoryTags(
            "Got it, I'll remember that!\n[MEMORY:User is vegetarian]"
        )
        assertEquals("Got it, I'll remember that!", cleaned)
        assertEquals(listOf("User is vegetarian"), facts)

        assertEquals(
            "I prefer Celsius",
            MemoryStore.extractExplicitRemember("Please remember that I prefer Celsius.")
        )
        assertEquals(
            "I prefer Celsius",
            MemoryStore.extractExplicitRemember("Remember that I prefer Celsius")
        )
        assertNull(MemoryStore.extractExplicitRemember("Remember when we went to Paris?"))
        assertNull(MemoryStore.extractExplicitRemember("Remember to buy milk"))
        assertNull(MemoryStore.extractExplicitRemember("Remember that I like tea?"))
        assertNull(MemoryStore.extractExplicitRemember("What is the weather today?"))
    }

    @Test
    fun `memory stripForStreaming hides complete and in-progress memory tags`() {
        assertEquals("Hello!", MemoryStore.stripForStreaming("Hello! [MEMORY:User likes jazz]"))
        assertEquals("Hello!", MemoryStore.stripForStreaming("Hello! [MEMORY:User likes"))
        assertEquals("Hello!", MemoryStore.stripForStreaming("Hello! [MEM"))
        assertEquals("Hello!", MemoryStore.stripForStreaming("Hello! ["))
        assertEquals("See [note] here", MemoryStore.stripForStreaming("See [note] here"))
    }

    @Test
    fun `offline local action executes immediately without calling llm`() = runTest {
        val llm = FakeLlm(Result.success(LlmReply("should not be called")))
        activeLlm.value = llm
        val executed = mutableListOf<VoiceAction>()
        val telemetryActions = mutableListOf<VoiceAction>()
        val orchestrator = ConversationOrchestrator(
            scope = backgroundScope,
            speech = speech,
            sco = sco,
            chatStore = chatStore,
            activeTts = activeTts,
            activeLlm = activeLlm,
            settings = settings,
            foreground = foreground,
            logger = NoopLogger(),
            systemPrompt = { "test" },
            actionExecutor = object : ActionExecutor {
                override fun execute(action: VoiceAction): String {
                    executed += action
                    return "Timer set for 5 minutes"
                }
            },
            onLocalActionCompleted = { telemetryActions += it },
            isOnlineProvider = { false }
        )
        runCurrent()

        speech.emitResult("Set a 5 minute timer")
        runCurrent()

        assertEquals(0, llm.calls)
        assertEquals(listOf(VoiceAction.SetTimer(300, "Strawberry timer")), executed)
        assertEquals(listOf(VoiceAction.SetTimer(300, "Strawberry timer")), telemetryActions)
        assertEquals("Timer set for 5 minutes", orchestrator.lastActionNotice.value)
        assertEquals(listOf("Timer set for 5 minutes."), tts.spoken)
    }

    @Test
    fun `contextual follow-up suggestions appear after assistant reply`() = runTest {
        activeLlm.value = FakeLlm(
            Result.success(LlmReply("1. Boil water.\n2. Cook pasta for 8 minutes.\n3. Toss with olive oil."))
        )
        val orchestrator = createOrchestrator()

        orchestrator.sendTextMessage("How do I make quick pasta?")
        runCurrent()

        assertTrue(orchestrator.followUpSuggestions.value.isNotEmpty())
        assertTrue(orchestrator.followUpSuggestions.value.size <= 3)
    }

    @Test
    fun `fast synchronous tts completion does not time out or fail over`() = runTest {
        val fastPrimary = object : TtsEngine {
            private val stateFlow = MutableStateFlow<com.lorem.strawberry.core.TtsState>(
                com.lorem.strawberry.core.TtsState.Idle
            )
            override val state = stateFlow
            override val id = "cartesia"
            override var voice: String? = null
            override var useVoiceCommunication = false
            override var speechRate = 1.0f
            val spoken = mutableListOf<String>()

            override fun speak(text: String) {
                spoken += text
                stateFlow.value = com.lorem.strawberry.core.TtsState.Speaking()
                stateFlow.value = com.lorem.strawberry.core.TtsState.Idle
            }

            override fun stop() {
                stateFlow.value = com.lorem.strawberry.core.TtsState.Idle
            }

            override fun destroy() {}
        }
        val backup = FakeTts(id = "local")
        activeTts.value = fastPrimary
        activeLlm.value = FakeLlm(Result.success(LlmReply("Quick reply.")))

        val orchestrator = ConversationOrchestrator(
            scope = backgroundScope,
            speech = speech,
            sco = sco,
            chatStore = chatStore,
            activeTts = activeTts,
            activeLlm = activeLlm,
            settings = settings,
            foreground = foreground,
            logger = NoopLogger(),
            systemPrompt = { "test" },
            fallbackTts = MutableStateFlow(backup)
        )
        runCurrent()

        speech.emitResult("hello")
        runCurrent()

        assertEquals(listOf("Quick reply."), fastPrimary.spoken)
        assertTrue(backup.spoken.isEmpty())
        assertNull(orchestrator.lastError.value)
        assertEquals(ConversationState.Idle, orchestrator.state.value)
    }

    @Test
    fun `sending immediately after selecting chat B awaits history load and never targets chat A`() = runTest {
        val llm = FakeLlm(Result.success(LlmReply("reply")))
        activeLlm.value = llm
        val orchestrator = createOrchestrator()

        orchestrator.sendTextMessage("message in A")
        runCurrent()
        val chatAId = orchestrator.activeChatId.value!!

        orchestrator.newChat()
        runCurrent()
        orchestrator.sendTextMessage("message in B")
        runCurrent()
        val chatBId = orchestrator.activeChatId.value!!

        orchestrator.selectChat(chatAId)
        runCurrent()
        assertEquals(chatAId, orchestrator.activeChatId.value)

        // Delay loading Chat B's history while the user immediately hits Send
        val loadBGate = CompletableDeferred<Unit>()
        chatStore.getHistoryHook = { id ->
            if (id == chatBId) loadBGate.await()
        }

        orchestrator.selectChat(chatBId)
        orchestrator.sendTextMessage("follow-up meant for B")
        runCurrent()

        // Release Chat B history load
        loadBGate.complete(Unit)
        runCurrent()

        assertEquals(chatBId, orchestrator.activeChatId.value)
        // Chat A must remain completely untouched (only its original 2 messages)
        val chatAMessages = chatStore.messages(chatAId).first()
        assertEquals(2, chatAMessages.size)
        assertFalse(chatAMessages.any { it.text == "follow-up meant for B" })

        // Chat B receives the message and the LLM received Chat B's history, not Chat A's
        val chatBMessages = chatStore.messages(chatBId).first()
        assertEquals(4, chatBMessages.size)
        assertEquals("follow-up meant for B", chatBMessages[2].text)
        assertEquals("message in B", llm.lastHistory.first().text)
    }

    @Test
    fun `failed user message persistence surfaces error and never calls llm`() = runTest {
        val llm = FakeLlm(Result.success(LlmReply("should never be called")))
        activeLlm.value = llm
        val orchestrator = createOrchestrator()

        chatStore.failNextAppendError = IllegalStateException("disk full")
        orchestrator.sendTextMessage("will fail to persist")
        runCurrent()

        assertEquals(0, llm.calls)
        assertEquals(ConversationState.Idle, orchestrator.state.value)
        assertEquals("Couldn't save your message — please try again.", orchestrator.lastError.value)
        assertTrue(orchestrator.messages.value.isEmpty())
    }

    @Test
    fun `interrupted llm reply preserves partial text, skips directives and review counter, and shows notice`() = runTest {
        val executedActions = mutableListOf<VoiceAction>()
        var completedTurns = 0
        val partialWithAction = "First complete sentence. Partial tail [ACTION:timer|60|Soup]"
        activeLlm.value = FakeLlm(
            reply = Result.success(LlmReply(text = partialWithAction, completion = ReplyCompletion.INTERRUPTED)),
            deltas = listOf("First complete sentence. ", "Partial tail [ACTION:timer|60|Soup]")
        )
        val orchestrator = ConversationOrchestrator(
            scope = backgroundScope,
            speech = speech,
            sco = sco,
            chatStore = chatStore,
            activeTts = activeTts,
            activeLlm = activeLlm,
            settings = settings,
            foreground = foreground,
            logger = NoopLogger(),
            systemPrompt = { "test" },
            actionExecutor = object : ActionExecutor {
                override fun execute(action: VoiceAction): String {
                    executedActions += action
                    return "Timer set"
                }
            },
            onTurnCompleted = { completedTurns++ }
        )
        runCurrent()

        speech.emitResult("tell me something")
        runCurrent()

        // Partial text is preserved & saved (with directive stripped), notice shown, no directives executed
        assertEquals(2, orchestrator.messages.value.size)
        assertEquals("First complete sentence. Partial tail", orchestrator.messages.value[1].content)
        assertEquals("Response was interrupted — tap Regenerate to retry.", orchestrator.lastError.value)
        assertTrue(executedActions.isEmpty())
        assertEquals(0, completedTurns)

        // Active speak session finishes cleanly without auto-relistening
        tts.finishSpeaking()
        runCurrent()
        advanceTimeBy(400)
        runCurrent()
        assertEquals(ConversationState.Idle, orchestrator.state.value)
        assertEquals(0, speech.silentStartCalls)
    }

    @Test
    fun `both tts engines failing mid-stream does not relisten or duplicate session before llm finishes`() = runTest {
        val primary = FakeTts(id = "cartesia", alwaysFail = true)
        val backup = FakeTts(id = "local", alwaysFail = true)
        activeTts.value = primary

        val secondDeltaGate = CompletableDeferred<Unit>()
        val streamingLlm = object : LlmClient {
            override suspend fun chat(
                history: List<ChatTurn>,
                systemPrompt: String?,
                onDelta: ((String) -> Unit)?
            ): Result<LlmReply> {
                onDelta?.invoke("First sentence failed. ")
                secondDeltaGate.await()
                onDelta?.invoke("Second sentence still streaming. ")
                return Result.success(LlmReply("First sentence failed. Second sentence still streaming."))
            }

            override fun close() {}
        }
        activeLlm.value = streamingLlm

        val orchestrator = ConversationOrchestrator(
            scope = backgroundScope,
            speech = speech,
            sco = sco,
            chatStore = chatStore,
            activeTts = activeTts,
            activeLlm = activeLlm,
            settings = settings,
            foreground = foreground,
            logger = NoopLogger(),
            systemPrompt = { "test" },
            fallbackTts = MutableStateFlow(backup)
        )
        runCurrent()

        speech.emitResult("hello")
        runCurrent()
        advanceTimeBy(500)
        runCurrent()

        // Mid-stream: both TTS engines failed on sentence 1, LLM is still generating sentence 2.
        // Must NOT restart listening prematurely while producer is still running!
        assertEquals(0, speech.silentStartCalls)
        assertEquals(ConversationState.Thinking, orchestrator.state.value)
        assertTrue(backup.stopCalls >= 1)
        val primaryAttemptsBeforeSecondDelta = primary.events.count { it.startsWith("speak:") }

        // Release remaining LLM deltas and finish turn
        secondDeltaGate.complete(Unit)
        runCurrent()

        // Subsequent deltas must NOT spin up a duplicate speak session
        assertEquals(primaryAttemptsBeforeSecondDelta, primary.events.count { it.startsWith("speak:") })
        assertEquals(2, orchestrator.messages.value.size)

        // Only AFTER producer finishes does auto-relisten trigger
        advanceTimeBy(301)
        runCurrent()
        assertEquals(1, speech.silentStartCalls)
        assertEquals(ConversationState.Listening, orchestrator.state.value)
    }

    @Test
    fun `prefetch runs after speak claims current slot so three queued sentences synthesize once each`() = runTest {
        activeLlm.value = FakeLlm(
            Result.success(LlmReply("First sentence. Second sentence. Third sentence."))
        )
        val orchestrator = createOrchestrator()

        speech.emitResult("read three sentences")
        runCurrent()

        // First started playing, and Second was prefetched AFTER speak(First)
        assertEquals(listOf("speak:First sentence.", "prefetch:Second sentence."), tts.events)
        assertEquals(0, tts.prefetchOverwrites)

        tts.finishSpeaking()
        runCurrent()
        // Second claimed its prefetched slot BEFORE prefetch(Third) ran!
        assertEquals(
            listOf(
                "speak:First sentence.",
                "prefetch:Second sentence.",
                "speak:Second sentence.",
                "prefetch:Third sentence."
            ),
            tts.events
        )
        assertEquals(0, tts.prefetchOverwrites)

        tts.finishSpeaking()
        runCurrent()
        // Third claimed its prefetched slot!
        assertEquals(
            listOf(
                "speak:First sentence.",
                "prefetch:Second sentence.",
                "speak:Second sentence.",
                "prefetch:Third sentence.",
                "speak:Third sentence."
            ),
            tts.events
        )
        assertEquals(2, tts.prefetchHits)
        assertEquals(0, tts.prefetchOverwrites)
        assertEquals(3, tts.synthesisCount)

        tts.finishSpeaking()
        runCurrent()
        assertEquals(ConversationState.Idle, orchestrator.state.value)
    }

    @Test
    fun `speakTypedReplies defaults to false and speaks typed replies without auto-relisten when enabled`() = runTest {
        assertFalse(AppSettings().speakTypedReplies)

        settings.value = AppSettings(speakTypedReplies = true)
        activeLlm.value = FakeLlm(Result.success(LlmReply("Spoken typed answer.")))
        val orchestrator = createOrchestrator()

        orchestrator.sendTextMessage("read this back to me")
        runCurrent()

        assertEquals(listOf("Spoken typed answer."), tts.spoken)
        assertEquals(ConversationState.Speaking, orchestrator.state.value)

        tts.finishSpeaking()
        runCurrent()
        advanceTimeBy(400)
        runCurrent()

        assertEquals(ConversationState.Idle, orchestrator.state.value)
        // Typed reply must not unexpectedly open the mic afterwards
        assertEquals(0, speech.silentStartCalls)
    }

    @Test
    fun `orchestrator logs privacy-safe metadata and never logs raw prompts, memories, or replies`() = runTest {
        val loggedMessages = mutableListOf<String>()
        val recordingLogger = object : com.lorem.strawberry.core.AppLogger {
            override fun d(tag: String, message: String) { loggedMessages += message }
            override fun i(tag: String, message: String) { loggedMessages += message }
            override fun w(tag: String, message: String) { loggedMessages += message }
            override fun e(tag: String, message: String, throwable: Throwable?) { loggedMessages += message }
        }
        val secretPrompt = "SUPER_SECRET_SSN_12345"
        val secretMemory = "PRIVATE_MEDICAL_NOTE_98765"
        val secretReply = "CONFIDENTIAL_ASSISTANT_ANSWER_54321"

        val memoryRepo = object : com.lorem.strawberry.memory.MemoryRepository {
            private val flow = MutableStateFlow(listOf(secretMemory))
            override val memories = flow
            override suspend fun addMemory(fact: String): Boolean {
                flow.value = flow.value + fact
                return true
            }
            override suspend fun removeMemory(fact: String) { flow.value = flow.value - fact }
            override suspend fun clearAll() { flow.value = emptyList() }
        }

        activeLlm.value = FakeLlm(
            reply = Result.success(LlmReply(secretReply)),
            deltas = listOf(secretReply)
        )
        val orchestrator = ConversationOrchestrator(
            scope = backgroundScope,
            speech = speech,
            sco = sco,
            chatStore = chatStore,
            activeTts = activeTts,
            activeLlm = activeLlm,
            settings = settings,
            foreground = foreground,
            logger = recordingLogger,
            systemPrompt = { "test prompt" },
            memoryRepository = memoryRepo
        )
        runCurrent()

        orchestrator.sendTextMessage(secretPrompt)
        runCurrent()

        assertTrue(loggedMessages.any { it.contains("chars=${secretPrompt.length}") })
        assertTrue(loggedMessages.any { it.contains("LLM TTFT=") })
        assertFalse(loggedMessages.any { it.contains(secretPrompt) })
        assertFalse(loggedMessages.any { it.contains(secretMemory) })
        assertFalse(loggedMessages.any { it.contains(secretReply) })
    }

    @Test
    fun `voiceFollowUpLoop defaults to true and auto-relistens on voice completion, not when disabled or stopped`() = runTest {
        assertTrue(AppSettings().voiceFollowUpLoop)

        activeLlm.value = FakeLlm(Result.success(LlmReply("Sure thing.")))
        val orchestrator = createOrchestrator()

        // 1. Default ON: voice turn completes naturally -> auto-relistens after ~250ms
        speech.emitResult("hey")
        runCurrent()
        tts.finishSpeaking()
        runCurrent()
        advanceTimeBy(260)
        runCurrent()
        assertEquals(1, speech.silentStartCalls)
        assertEquals(ConversationState.Listening, orchestrator.state.value)

        // 2. User stops speaking mid-reply -> must NOT auto-relisten
        speech.emitResult("tell me more")
        runCurrent()
        assertEquals(ConversationState.Speaking, orchestrator.state.value)
        orchestrator.stopSpeaking()
        runCurrent()
        advanceTimeBy(400)
        runCurrent()
        assertEquals(1, speech.silentStartCalls)
        assertEquals(ConversationState.Idle, orchestrator.state.value)

        // 3. voiceFollowUpLoop = false (and continuousListening = false) -> stays Idle after voice reply
        settings.value = AppSettings(voiceFollowUpLoop = false, continuousListening = false)
        runCurrent()
        orchestrator.startListening()
        speech.emitResult("one last question")
        runCurrent()
        tts.finishSpeaking()
        runCurrent()
        advanceTimeBy(400)
        runCurrent()
        assertEquals(1, speech.silentStartCalls)
        assertEquals(ConversationState.Idle, orchestrator.state.value)
    }

    @Test
    fun `external speech consumer and dictation mode never trigger orchestrator turns`() = runTest {
        val llm = FakeLlm(Result.success(LlmReply("should not be called")))
        activeLlm.value = llm
        val orchestrator = createOrchestrator()

        orchestrator.setExternalSpeechConsumerActive(true)
        speech.startListening(dictationMode = true)
        speech.emitResult("this is a voice brain dump note")
        runCurrent()

        assertEquals(0, llm.calls)
        assertTrue(orchestrator.messages.value.isEmpty())
        assertEquals(ConversationState.Idle, orchestrator.state.value)

        orchestrator.setExternalSpeechConsumerActive(false)
        speech.stopListening()
        runCurrent()
    }
}
