package com.lorem.strawberry.core

/**
 * Coordinates Android audio focus so music/podcasts duck smoothly while Strawberry
 * speaks or listens, and playback pauses immediately for incoming calls or nav prompts.
 */
interface AudioFocusController {
    fun requestForSpeech(
        useVoiceCommunication: Boolean,
        ignoreTransientLoss: Boolean = false,
        onFocusLost: () -> Unit
    ): Boolean
    fun requestForListening(onFocusLost: () -> Unit): Boolean
    fun abandon()
}

object NoOpAudioFocusController : AudioFocusController {
    override fun requestForSpeech(
        useVoiceCommunication: Boolean,
        ignoreTransientLoss: Boolean,
        onFocusLost: () -> Unit
    ): Boolean = true
    override fun requestForListening(onFocusLost: () -> Unit): Boolean = true
    override fun abandon() {}
}
