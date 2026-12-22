package com.lorem.strawberry.core

import kotlinx.coroutines.flow.StateFlow

sealed class SpeechState {
    data object Idle : SpeechState()
    data object Listening : SpeechState()
    data class Result(val text: String) : SpeechState()
    data class Error(val message: String) : SpeechState()
}

/**
 * Speech-to-text input source. Implemented by SpeechRecognizerManager; faked in tests.
 */
interface SpeechInput {
    val state: StateFlow<SpeechState>
    val partialResults: StateFlow<String>

    /** Normalized mic input level in 0f..1f for reactive voice visualizers. */
    val audioLevel: StateFlow<Float>

    /** Auto-restart listening after silence/no-match. */
    var continuousListening: Boolean

    fun startListening()

    /** Start listening without the system beep (auto-restarts after TTS). */
    fun startListeningSilent()

    /** Start listening without muting media playback (used for barge-in while TTS is speaking). */
    fun startListeningForBargeIn() = startListeningSilent()

    fun stopListening()

    /**
     * Gracefully end speech capture and request final recognition results if the user has
     * already started speaking; otherwise cancels immediately to Idle.
     */
    fun finishListening() = stopListening()

    fun resetState()

    fun destroy()
}
