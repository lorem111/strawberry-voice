package com.lorem.strawberry.audio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.SpeechInput
import com.lorem.strawberry.core.SpeechState

private const val TAG = "SpeechRecognizerManager"

@Singleton
class SpeechRecognizerManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: AppLogger
) : SpeechInput {

    private var speechRecognizer: SpeechRecognizer? = null
    private var retryCount = 0
    private val maxRetries = 3
    private var consecutiveSilentRestarts = 0
    private val maxSilentRestarts = 15
    private var sessionSeq = 0L
    private var lastWasSilent = false

    private val _state = MutableStateFlow<SpeechState>(SpeechState.Idle)
    override val state: StateFlow<SpeechState> = _state.asStateFlow()

    private val _partialResults = MutableStateFlow("")
    override val partialResults: StateFlow<String> = _partialResults.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    override val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // Continuous listening mode - auto-restart after silence/no match
    override var continuousListening: Boolean = false

    // Flag to prevent auto-restart when manually stopped or when processing a result
    private var shouldAutoRestart: Boolean = true

    // Track if we muted audio (to restore it)
    @Volatile
    private var didMuteAudio: Boolean = false
    private val unmuteSafetyRunnable = Runnable { unmuteBeep() }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            logger.d(TAG, "onReadyForSpeech")
            retryCount = 0
            sessionSeq++
            _state.value = SpeechState.Listening
            _partialResults.value = ""

            // Unmute after beep would have played (if we muted)
            if (didMuteAudio) {
                mainHandler.postDelayed({
                    unmuteBeep()
                }, 100)
            }
        }

        override fun onBeginningOfSpeech() {
            logger.d(TAG, "onBeginningOfSpeech")
        }

        override fun onRmsChanged(rmsdB: Float) {
            // Typical Android SpeechRecognizer RMS ranges roughly from -2 dB (quiet) to 10 dB (loud)
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            // Light exponential smoothing for silky visual animation
            _audioLevel.value = (_audioLevel.value * 0.45f) + (normalized * 0.55f)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            logger.d(TAG, "onEndOfSpeech")
            _audioLevel.value = 0f
        }

        override fun onError(error: Int) {
            logger.d(TAG, "onError: $error, retryCount: $retryCount")
            _audioLevel.value = 0f
            // Never leave STREAM_MUSIC muted if recognition failed before onReadyForSpeech
            unmuteBeep()

            // Error 11 (ERROR_SERVER_DISCONNECTED) can resolve or require a clean restart
            if (error == 11) {
                val snapSession = sessionSeq
                logger.d(TAG, "Error 11, waiting 200ms for recognizer recovery...")
                mainHandler.postDelayed({
                    if (sessionSeq != snapSession) return@postDelayed
                    if (retryCount < maxRetries && shouldAutoRestart) {
                        retryCount++
                        logger.d(TAG, "Error 11 did not recover, retrying ($retryCount/$maxRetries)")
                        startListeningInternal(silent = lastWasSilent)
                    } else {
                        logger.d(TAG, "Error 11 did not recover after max retries, going to idle")
                        _state.value = SpeechState.Idle
                    }
                }, 200)
                return
            }

            // Silence/no-match errors: go to idle cleanly without showing an error card
            val isSilence = error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (error == SpeechRecognizer.ERROR_CLIENT) {
                logger.d(TAG, "Client cancel/reset, going to idle")
                _state.value = SpeechState.Idle
                return
            }

            if (isSilence) {
                logger.d(TAG, "Silence/no-match, going to idle")
                _state.value = SpeechState.Idle

                if (continuousListening && shouldAutoRestart && consecutiveSilentRestarts < maxSilentRestarts) {
                    consecutiveSilentRestarts++
                    val backoffMs = (350L * consecutiveSilentRestarts.coerceAtMost(6))
                    logger.d(TAG, "Continuous mode: auto-restarting silently (#$consecutiveSilentRestarts in ${backoffMs}ms)")
                    mainHandler.postDelayed({
                        if (continuousListening && shouldAutoRestart) {
                            startListeningSilent()
                        }
                    }, backoffMs)
                }
                return
            }

            val message = when (error) {
                SpeechRecognizer.ERROR_AUDIO -> "Couldn't access the microphone — please try again."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required for voice input."
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network issue during speech recognition — please try again."
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Microphone is busy — please try again in a moment."
                SpeechRecognizer.ERROR_SERVER -> "Speech service temporarily unavailable — please try again."
                else -> "Couldn't hear you clearly — please try again."
            }
            _state.value = SpeechState.Error(message)
        }

        override fun onResults(results: Bundle?) {
            _audioLevel.value = 0f
            consecutiveSilentRestarts = 0
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = matches?.firstOrNull()?.trim() ?: ""
            logger.d(TAG, "onResults: $text")
            _state.value = if (text.isNotEmpty()) {
                SpeechState.Result(text)
            } else {
                SpeechState.Idle
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            _partialResults.value = matches?.firstOrNull() ?: ""
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    override fun startListening() {
        logger.d(TAG, "startListening() called")
        retryCount = 0
        consecutiveSilentRestarts = 0
        shouldAutoRestart = true
        lastWasSilent = false
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            logger.e(TAG, "Speech recognition not available")
            _state.value = SpeechState.Error("Speech recognition not available")
            return
        }
        startListeningInternal(silent = false)
    }

    /**
     * Start listening silently (mute the beep) - used for continuous mode restarts.
     */
    override fun startListeningSilent() {
        logger.d(TAG, "startListeningSilent() called")
        retryCount = 0
        shouldAutoRestart = true
        lastWasSilent = true
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            logger.e(TAG, "Speech recognition not available")
            _state.value = SpeechState.Error("Speech recognition not available")
            return
        }
        startListeningInternal(silent = true)
    }

    /**
     * Start listening for barge-in while TTS is speaking — never mutes STREAM_MUSIC.
     */
    override fun startListeningForBargeIn() {
        logger.d(TAG, "startListeningForBargeIn() called")
        retryCount = 0
        shouldAutoRestart = true
        lastWasSilent = false
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            logger.e(TAG, "Speech recognition not available")
            _state.value = SpeechState.Error("Speech recognition not available")
            return
        }
        startListeningInternal(silent = false)
    }

    private fun startListeningInternal(silent: Boolean = false) {
        logger.d(TAG, "startListeningInternal() called, retryCount: $retryCount, silent: $silent")

        // Mute beep if silent mode requested
        if (silent) {
            muteBeep()
        }

        mainHandler.post {
            if (!shouldAutoRestart) return@post
            try {
                logger.d(TAG, "Destroying old recognizer")
                speechRecognizer?.destroy()
                speechRecognizer = null

                // Small delay to let the old recognizer fully release
                mainHandler.postDelayed({
                    if (!shouldAutoRestart) return@postDelayed
                    try {
                        logger.d(TAG, "Creating new SpeechRecognizer")
                        speechRecognizer = createExternalSpeechRecognizer()

                        if (speechRecognizer == null) {
                            logger.e(TAG, "Failed to create SpeechRecognizer")
                            _state.value = SpeechState.Error("Failed to create speech recognizer")
                            return@postDelayed
                        }

                        speechRecognizer?.setRecognitionListener(recognitionListener)

                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                        }

                        logger.d(TAG, "Calling speechRecognizer.startListening()")
                        speechRecognizer?.startListening(intent)
                        logger.d(TAG, "speechRecognizer.startListening() called successfully")
                    } catch (e: Exception) {
                        logger.e(TAG, "Error creating/starting speech recognition", e)
                        unmuteBeep()
                        _state.value = SpeechState.Error("Couldn't start voice listening — please try again.")
                    }
                }, 100) // 100ms delay after destroy
            } catch (e: Exception) {
                logger.e(TAG, "Error destroying speech recognition", e)
            }
        }
    }

    /**
     * Avoid accidentally binding to our own stub [AssistantRecognitionService] when the user
     * selects Strawberry as the system Default Digital Assistant.
     */
    private fun createExternalSpeechRecognizer(): SpeechRecognizer? {
        val externalComponent = runCatching {
            val services = context.packageManager.queryIntentServices(
                Intent(RecognitionService.SERVICE_INTERFACE),
                0
            )
            val candidates = services
                .mapNotNull { it.serviceInfo }
                .filter { it.packageName != context.packageName }
            val preferred = candidates.firstOrNull {
                it.packageName == "com.google.android.tts" ||
                    it.packageName == "com.google.android.as" ||
                    it.packageName == "com.google.android.googlequicksearchbox"
            } ?: candidates.firstOrNull()
            preferred?.let { ComponentName(it.packageName, it.name) }
        }.getOrNull()

        return if (externalComponent != null) {
            SpeechRecognizer.createSpeechRecognizer(context, externalComponent)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
    }

    override fun stopListening() {
        shouldAutoRestart = false
        _audioLevel.value = 0f
        runOnMain {
            mainHandler.removeCallbacksAndMessages(null)
            unmuteBeep()
            try {
                speechRecognizer?.cancel()
            } catch (e: Exception) {
                logger.w(TAG, "Error cancelling recognizer: ${e.message}")
            }
            if (_state.value is SpeechState.Listening) {
                _state.value = SpeechState.Idle
            }
        }
    }

    /**
     * Temporarily pause auto-restart (e.g., when TTS is speaking).
     * Call resumeAutoRestart() when ready to listen again.
     */
    fun pauseAutoRestart() {
        shouldAutoRestart = false
    }

    /**
     * Resume auto-restart after pausing (e.g., when TTS finishes).
     */
    fun resumeAutoRestart() {
        shouldAutoRestart = true
    }

    override fun resetState() {
        _state.value = SpeechState.Idle
        _partialResults.value = ""
        _audioLevel.value = 0f
    }

    override fun destroy() {
        shouldAutoRestart = false
        runOnMain {
            mainHandler.removeCallbacksAndMessages(null)
            unmuteBeep() // Ensure we don't leave audio muted
            speechRecognizer?.destroy()
            speechRecognizer = null
        }
    }

    /**
     * Mute the beep sound that plays when speech recognition starts.
     * Only used in continuous mode to avoid repeated beeps, and never while
     * media/TTS audio is playing or when the user already muted STREAM_MUSIC.
     */
    private fun muteBeep() {
        try {
            if (didMuteAudio) return
            val alreadyMuted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
            if (alreadyMuted || audioManager.isMusicActive) {
                logger.d(TAG, "Skipping beep mute (alreadyMuted=$alreadyMuted, musicActive=${audioManager.isMusicActive})")
                return
            }
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_MUTE,
                0
            )
            didMuteAudio = true
            mainHandler.removeCallbacks(unmuteSafetyRunnable)
            mainHandler.postDelayed(unmuteSafetyRunnable, 1500)
            logger.d(TAG, "Muted beep sound")
        } catch (e: Exception) {
            logger.e(TAG, "Failed to mute beep", e)
        }
    }

    /**
     * Unmute the audio after speech recognition has started.
     */
    private fun unmuteBeep() {
        mainHandler.removeCallbacks(unmuteSafetyRunnable)
        if (!didMuteAudio) return
        try {
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_UNMUTE,
                0
            )
            didMuteAudio = false
            logger.d(TAG, "Unmuted beep sound")
        } catch (e: Exception) {
            logger.e(TAG, "Failed to unmute beep", e)
        }
    }
}
