package com.lorem.strawberry.di

import android.content.Context
import androidx.room.Room
import com.lorem.strawberry.actions.ActionExecutor
import com.lorem.strawberry.actions.DeviceActionExecutor
import com.lorem.strawberry.audio.AudioCueController
import com.lorem.strawberry.audio.AudioCuePlayer
import com.lorem.strawberry.audio.AudioFocusManager
import com.lorem.strawberry.audio.BluetoothScoManager
import com.lorem.strawberry.audio.SpeechRecognizerManager
import com.lorem.strawberry.chat.ChatDao
import com.lorem.strawberry.chat.ChatDatabase
import com.lorem.strawberry.chat.ImageStore
import com.lorem.strawberry.chat.RoomChatStore
import com.lorem.strawberry.chat.VoiceNoteDao
import com.lorem.strawberry.conversation.ConversationOrchestrator
import com.lorem.strawberry.conversation.ConversationServiceController
import com.lorem.strawberry.core.AndroidAppLogger
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.AudioFocusController
import com.lorem.strawberry.core.ChatStore
import com.lorem.strawberry.core.ForegroundController
import com.lorem.strawberry.core.ImageEncoder
import com.lorem.strawberry.core.ScoController
import com.lorem.strawberry.core.SpeechInput
import com.lorem.strawberry.memory.MemoryRepository
import com.lorem.strawberry.memory.MemoryStore
import com.lorem.strawberry.network.ConnectivityObserver
import com.lorem.strawberry.review.ReviewPromptManager
import com.lorem.strawberry.telemetry.ActivationTelemetry
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class BindingsModule {

    @Binds
    abstract fun bindAppLogger(impl: AndroidAppLogger): AppLogger

    @Binds
    abstract fun bindSpeechInput(impl: SpeechRecognizerManager): SpeechInput

    @Binds
    abstract fun bindScoController(impl: BluetoothScoManager): ScoController

    @Binds
    abstract fun bindForegroundController(impl: ConversationServiceController): ForegroundController

    @Binds
    abstract fun bindChatStore(impl: RoomChatStore): ChatStore

    @Binds
    abstract fun bindImageEncoder(impl: ImageStore): ImageEncoder

    @Binds
    abstract fun bindActionExecutor(impl: DeviceActionExecutor): ActionExecutor

    @Binds
    abstract fun bindAudioFocusController(impl: AudioFocusManager): AudioFocusController

    @Binds
    abstract fun bindAudioCueController(impl: AudioCuePlayer): AudioCueController

    @Binds
    abstract fun bindMemoryRepository(impl: MemoryStore): MemoryRepository
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    /** App-lifetime scope on the main thread: orchestrator + registry state stays single-threaded. */
    @Provides
    @Singleton
    fun provideAppScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Provides
    @Singleton
    fun provideChatDatabase(@ApplicationContext context: Context): ChatDatabase =
        Room.databaseBuilder(context, ChatDatabase::class.java, "chats.db")
            .addMigrations(ChatDatabase.MIGRATION_1_2, ChatDatabase.MIGRATION_2_3)
            .build()

    @Provides
    fun provideChatDao(db: ChatDatabase): ChatDao = db.chatDao()

    @Provides
    fun provideVoiceNoteDao(db: ChatDatabase): VoiceNoteDao = db.voiceNoteDao()

    @Provides
    @Singleton
    fun provideOrchestrator(
        scope: CoroutineScope,
        speech: SpeechInput,
        sco: ScoController,
        chatStore: ChatStore,
        registry: EngineRegistry,
        foreground: ForegroundController,
        logger: AppLogger,
        actionExecutor: ActionExecutor,
        reviewPromptManager: ReviewPromptManager,
        activationTelemetry: ActivationTelemetry,
        audioFocus: AudioFocusController,
        audioCue: AudioCueController,
        connectivityObserver: ConnectivityObserver,
        memoryRepository: MemoryRepository,
        @ApplicationContext context: Context
    ): ConversationOrchestrator = ConversationOrchestrator(
        scope = scope,
        speech = speech,
        sco = sco,
        chatStore = chatStore,
        activeTts = registry.activeTts,
        activeLlm = registry.activeLlm,
        settings = registry.settings,
        foreground = foreground,
        logger = logger,
        systemPrompt = { loadSystemPrompt(context) },
        fallbackTts = registry.fallbackTts,
        actionExecutor = actionExecutor,
        onTurnCompleted = { reviewPromptManager.recordSuccessfulTurn() },
        onError = { reviewPromptManager.recordSessionError() },
        onLocalActionCompleted = { action -> activationTelemetry.trackDeviceActionCompleted(action) },
        audioFocus = audioFocus,
        audioCue = audioCue,
        isOnlineProvider = { connectivityObserver.isOnline.value },
        memoryRepository = memoryRepository
    )

    private fun loadSystemPrompt(context: Context): String = try {
        context.assets.open("system_prompt.txt").bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        "You are a helpful voice assistant. Keep your responses concise and conversational."
    }
}
