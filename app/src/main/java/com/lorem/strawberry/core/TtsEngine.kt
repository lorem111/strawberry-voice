package com.lorem.strawberry.core

import kotlinx.coroutines.flow.StateFlow

/**
 * Playback state shared by all TTS engines.
 */
sealed interface TtsState {
    data object Idle : TtsState

    /** [latencyMs] is time-to-first-audio, when the engine can measure it. */
    data class Speaking(val latencyMs: Long? = null) : TtsState

    data class Error(val message: String) : TtsState
}

/**
 * A speech synthesizer. Implementations: CartesiaTTS (streaming), LocalTTS (on-device).
 * New engines only need to implement this and be wired in EngineRegistry.
 */
interface TtsEngine {
    /** Stable id matching [com.lorem.strawberry.settings.TtsEngineId]. */
    val id: String

    val state: StateFlow<TtsState>

    /** Engine-specific voice id; null means the engine default. */
    var voice: String?

    /** When true, play with USAGE_VOICE_COMMUNICATION so audio routes through Bluetooth SCO. */
    var useVoiceCommunication: Boolean

    /** Playback speed multiplier (e.g. 0.75f..1.5f; 1.0f = normal). */
    var speechRate: Float

    fun speak(text: String)

    /** Optional hint that a multi-sentence reply is starting (enables gapless AudioTrack reuse). */
    fun beginSession() {}

    /** Optional hint to prefetch the next sentence while the current one plays. */
    fun prefetch(text: String) {}

    /** Optional hint that a multi-sentence reply has finished draining. */
    fun endSession() {}

    /**
     * End the multi-sentence session and suspend until buffered audio has finished playing
     * (cancellable on barge-in / stop). Default delegates to [endSession].
     */
    suspend fun endSessionAndAwaitPlayback() {
        endSession()
    }

    fun stop()

    /** Release all resources. The engine must not be used afterwards. */
    fun destroy()
}
