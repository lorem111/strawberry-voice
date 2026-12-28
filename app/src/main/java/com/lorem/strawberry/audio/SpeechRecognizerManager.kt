package com.lorem.strawberry.audio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.os.HandlerCompat
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.SpeechInput
import com.lorem.strawberry.core.SpeechState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "SpeechRecognizerManager"

@Singleton
class SpeechRecognizerManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: AppLogger
) : SpeechInput {

    private var speechRecognizer: SpeechRecognizer? = null
    private var cachedExternalComponent: ComponentName? = null
    private var didResolveExternalComponent: Boolean = false

    private var activeAttemptId = 0L
    private var retryCount = 0
    private val maxRetries = 3
    private var consecutiveSilentRestarts = 0
    private val maxSilentRestarts = 15
    private var lastWasSilent = false
    private var lastWasBargeIn = false
    @Volatile
    private var lastDictationMode = false

    override val isDictationMode: Boolean
        get() = lastDictationMode

    // Locale fallback & API 33+ recognition support cache
    @Volatile
    private var installedOnDeviceLanguages: List<String> = emptyList()
    @Volatile
    private var supportedOnDeviceLanguages: List<String> = emptyList()
    @Volatile
    private var onlineSupportedLanguages: List<String> = emptyList()
    @Volatile
    private var didProbeSupport: Boolean = false
    @Volatile
    private var isProbingSupport: Boolean = false
    @Volatile
    private var resolvedWorkingLocale: String? = null
    private val didTriggerDownloadFor: MutableSet<String> = mutableSetOf()

    private var currentCandidates: List<String?> = emptyList()
    private var currentCandidateIndex: Int = 0
    private var currentLocaleTag: String? = null

    // Per-attempt live capture state (main thread only)
    private var activeAttemptSpeechStarted = false
    private var activeAttemptLastPartial = ""
    private var activeAttemptFinishing = false
    private var activeAttemptReadyAtMs = 0L
    private var activeAttemptPeakLevel = 0f
    private var activeAttemptLastVoiceAtMs = 0L
    private var noSpeechRunnable: Runnable? = null
    private var silenceTailRunnable: Runnable? = null
    private var firstPartialTimeoutRunnable: Runnable? = null
    private var maxCaptureRunnable: Runnable? = null

    private val _state = MutableStateFlow<SpeechState>(SpeechState.Idle)
    override val state: StateFlow<SpeechState> = _state.asStateFlow()

    private val _partialResults = MutableStateFlow("")
    override val partialResults: StateFlow<String> = _partialResults.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    override val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    // Dedicated token so cancelling session timers NEVER wipes unmute safety, model-download cleanup,
    // or queued cross-thread runOnMain calls.
    private val sessionToken = Any()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // Continuous listening mode - auto-restart after silence/no match
    override var continuousListening: Boolean = false

    // Flag to prevent auto-restart when manually stopped or when processing a result
    @Volatile
    private var shouldAutoRestart: Boolean = true

    // Track if we muted audio (to restore it)
    @Volatile
    private var didMuteAudio: Boolean = false
    private val unmuteSafetyRunnable = Runnable { unmuteBeep() }

    companion object {
        private const val STARTUP_WATCHDOG_MS = 3_000L
        private const val NO_SPEECH_TIMEOUT_MS = 4_500L
        private const val DICTATION_NO_SPEECH_TIMEOUT_MS = 12_000L
        private const val FIRST_PARTIAL_TIMEOUT_MS = 8_000L
        private const val MAX_CAPTURE_MS = 30_000L
        private const val DICTATION_MAX_CAPTURE_MS = 120_000L
        private const val SILENCE_TAIL_FINISH_MS = 1_300L
        private const val DICTATION_SILENCE_TAIL_FINISH_MS = 3_500L
        private const val END_OF_SPEECH_WATCHDOG_MS = 3_500L
        private const val FINISH_WATCHDOG_MS = 1_500L
        private const val DESTROY_COOLDOWN_MS = 60L
        private const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
        private const val ERROR_LANGUAGE_UNAVAILABLE = 13
        private const val ERROR_SERVER_DISCONNECTED = 11
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun postSessionDelayed(delayMs: Long, block: () -> Unit) {
        HandlerCompat.postDelayed(mainHandler, Runnable(block), sessionToken, delayMs)
    }

    private fun cancelSessionCallbacks() {
        noSpeechRunnable = null
        silenceTailRunnable = null
        firstPartialTimeoutRunnable = null
        maxCaptureRunnable = null
        mainHandler.removeCallbacksAndMessages(sessionToken)
    }

    private fun cancelNoSpeechTimer() {
        noSpeechRunnable?.let { mainHandler.removeCallbacks(it) }
        noSpeechRunnable = null
    }

    private fun cancelFirstPartialTimer() {
        firstPartialTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        firstPartialTimeoutRunnable = null
    }

    private fun armFirstPartialTimer(attemptId: Long) {
        cancelFirstPartialTimer()
        val r = Runnable {
            if (attemptId != activeAttemptId) return@Runnable
            if (activeAttemptFinishing || activeAttemptLastPartial.isNotBlank()) return@Runnable
            logger.w(
                TAG,
                "No partial/final result within ${FIRST_PARTIAL_TIMEOUT_MS}ms after speech onset (attempt=$attemptId) — ending listen cleanly"
            )
            activeAttemptId++
            cancelSessionCallbacks()
            unmuteBeep()
            _audioLevel.value = 0f
            destroyRecognizerLocked()
            _partialResults.value = ""
            if (continuousListening && shouldAutoRestart && !lastWasBargeIn && consecutiveSilentRestarts < maxSilentRestarts) {
                consecutiveSilentRestarts++
                val backoffMs = 350L * consecutiveSilentRestarts.coerceAtMost(6)
                postSessionDelayed(backoffMs) {
                    if (continuousListening && shouldAutoRestart) {
                        startAttempt(silent = true, bargeIn = lastWasBargeIn, forceRecreate = true)
                    }
                }
            } else if (_state.value is SpeechState.Listening) {
                _state.value = SpeechState.Idle
            }
        }
        firstPartialTimeoutRunnable = r
        HandlerCompat.postDelayed(mainHandler, r, sessionToken, FIRST_PARTIAL_TIMEOUT_MS)
    }

    private fun armMaxCaptureTimer(attemptId: Long) {
        maxCaptureRunnable?.let { mainHandler.removeCallbacks(it) }
        maxCaptureRunnable = null
        val maxCaptureMs = if (lastDictationMode) DICTATION_MAX_CAPTURE_MS else MAX_CAPTURE_MS
        val r = Runnable {
            if (attemptId != activeAttemptId) return@Runnable
            if (activeAttemptFinishing) return@Runnable
            logger.w(TAG, "Max capture watchdog (${maxCaptureMs}ms) reached (attempt=$attemptId) — finalizing speech")
            finishListening()
        }
        maxCaptureRunnable = r
        HandlerCompat.postDelayed(mainHandler, r, sessionToken, maxCaptureMs)
    }

    private fun armNoSpeechTimer(attemptId: Long) {
        cancelNoSpeechTimer()
        val timeoutMs = if (lastDictationMode) DICTATION_NO_SPEECH_TIMEOUT_MS else NO_SPEECH_TIMEOUT_MS
        val r = Runnable {
            if (attemptId != activeAttemptId) return@Runnable
            if (activeAttemptSpeechStarted || activeAttemptLastPartial.isNotBlank()) return@Runnable
            logger.d(TAG, "No speech detected within ${timeoutMs}ms (attempt=$attemptId, dictation=$lastDictationMode) — ending listen cleanly")
            activeAttemptId++
            cancelSessionCallbacks()
            unmuteBeep()
            _audioLevel.value = 0f
            runCatching { speechRecognizer?.cancel() }
            if (continuousListening && shouldAutoRestart && !lastDictationMode && consecutiveSilentRestarts < maxSilentRestarts) {
                consecutiveSilentRestarts++
                val backoffMs = 350L * consecutiveSilentRestarts.coerceAtMost(6)
                postSessionDelayed(backoffMs) {
                    if (continuousListening && shouldAutoRestart) {
                        startAttempt(silent = true, bargeIn = lastWasBargeIn, forceRecreate = false)
                    }
                }
            } else {
                _state.value = SpeechState.Idle
            }
        }
        noSpeechRunnable = r
        HandlerCompat.postDelayed(mainHandler, r, sessionToken, timeoutMs)
    }

    private fun bumpSilenceTailTimer(attemptId: Long) {
        silenceTailRunnable?.let { mainHandler.removeCallbacks(it) }
        silenceTailRunnable = null
        if (activeAttemptFinishing || activeAttemptLastPartial.isBlank()) return
        val tailFinishMs = if (lastDictationMode) DICTATION_SILENCE_TAIL_FINISH_MS else SILENCE_TAIL_FINISH_MS
        val r = Runnable {
            if (attemptId != activeAttemptId || activeAttemptFinishing) return@Runnable
            val quietForMs = SystemClock.elapsedRealtime() - activeAttemptLastVoiceAtMs
            if (quietForMs >= tailFinishMs - 100L && activeAttemptLastPartial.isNotBlank()) {
                logger.d(TAG, "Silence tail (${quietForMs}ms) after partial — finalizing speech")
                finishListening()
            }
        }
        silenceTailRunnable = r
        HandlerCompat.postDelayed(mainHandler, r, sessionToken, tailFinishMs)
    }

    private fun createAttemptListener(attemptId: Long): RecognitionListener = object : RecognitionListener {
        private var terminated = false

        private fun isStale(): Boolean = terminated || attemptId != activeAttemptId

        override fun onReadyForSpeech(params: Bundle?) {
            if (isStale()) {
                logger.d(TAG, "Ignoring stale onReadyForSpeech (attempt=$attemptId, active=$activeAttemptId)")
                return
            }
            cancelSessionCallbacks()
            activeAttemptReadyAtMs = SystemClock.elapsedRealtime()
            activeAttemptLastVoiceAtMs = activeAttemptReadyAtMs
            logger.d(TAG, "onReadyForSpeech (attempt=$attemptId, locale=${currentLocaleTag ?: "default"})")
            retryCount = 0
            currentLocaleTag?.let { resolvedWorkingLocale = it }
            _state.value = SpeechState.Listening
            _partialResults.value = ""

            // End listening promptly if the user stays silent (instead of waiting 10+ seconds),
            // and enforce an upper capture deadline so OEM speech services never hang Listening forever.
            if (!lastWasBargeIn) {
                armNoSpeechTimer(attemptId)
                armMaxCaptureTimer(attemptId)
            }

            if (didMuteAudio) {
                mainHandler.postDelayed({ unmuteBeep() }, 100L)
            }
        }

        override fun onBeginningOfSpeech() {
            if (isStale()) return
            logger.d(TAG, "onBeginningOfSpeech (attempt=$attemptId)")
            activeAttemptSpeechStarted = true
            activeAttemptLastVoiceAtMs = SystemClock.elapsedRealtime()
            cancelNoSpeechTimer()
            if (activeAttemptLastPartial.isBlank()) {
                armFirstPartialTimer(attemptId)
            }
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (isStale()) return
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            if (normalized > activeAttemptPeakLevel) {
                activeAttemptPeakLevel = normalized
            }
            if (normalized >= 0.25f) {
                activeAttemptLastVoiceAtMs = SystemClock.elapsedRealtime()
                if (activeAttemptLastPartial.isNotBlank()) {
                    bumpSilenceTailTimer(attemptId)
                }
            }
            val prev = _audioLevel.value
            val alpha = if (normalized > prev) 0.65f else 0.35f
            _audioLevel.value = prev + (normalized - prev) * alpha
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            if (isStale()) return
            logger.d(TAG, "onEndOfSpeech (attempt=$attemptId)")
            _audioLevel.value = 0f

            cancelSessionCallbacks()
            postSessionDelayed(END_OF_SPEECH_WATCHDOG_MS) {
                if (isStale()) return@postSessionDelayed
                terminated = true
                destroyRecognizerLocked()
                val fallback = activeAttemptLastPartial.trim()
                if (fallback.isNotEmpty()) {
                    logger.w(TAG, "onEndOfSpeech watchdog committing partial result (chars=${fallback.length})")
                    consecutiveSilentRestarts = 0
                    _partialResults.value = ""
                    _state.value = SpeechState.Result(fallback)
                } else {
                    logger.w(TAG, "onEndOfSpeech watchdog timed out without result — returning to idle")
                    _state.value = SpeechState.Idle
                }
            }
        }

        override fun onError(error: Int) {
            if (isStale()) {
                logger.d(TAG, "Ignoring stale onError($error) (attempt=$attemptId, active=$activeAttemptId)")
                return
            }
            // Latch terminal immediately so trailing callbacks (e.g. SODA firing onReadyForSpeech
            // 7ms after ERROR_LANGUAGE_NOT_SUPPORTED) can NEVER hijack UI state!
            terminated = true
            cancelSessionCallbacks()
            _audioLevel.value = 0f
            unmuteBeep()

            val partialSnapshot = activeAttemptLastPartial.trim()
            logger.d(
                TAG,
                "onError: $error (attempt=$attemptId, locale=${currentLocaleTag ?: "default"}, retry=$retryCount, partialChars=${partialSnapshot.length})"
            )

            // Tear down failed recognizer cleanly on errors that leave the service wedged.
            val isSilence = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (!isSilence) {
                destroyRecognizerLocked()
            }

            // 1. Unsupported / unavailable locale (e.g. en-MY on SODA): silently advance fallback chain!
            if (error == ERROR_LANGUAGE_NOT_SUPPORTED || error == ERROR_LANGUAGE_UNAVAILABLE) {
                if (error == ERROR_LANGUAGE_UNAVAILABLE) {
                    currentLocaleTag?.let { maybeTriggerModelDownload(it) }
                }
                if (currentLocaleTag != null && resolvedWorkingLocale == currentLocaleTag) {
                    resolvedWorkingLocale = null
                }
                if (shouldAutoRestart && currentCandidateIndex + 1 < currentCandidates.size) {
                    currentCandidateIndex++
                    val nextLocale = currentCandidates[currentCandidateIndex]
                    logger.w(
                        TAG,
                        "Locale '${currentLocaleTag ?: "default"}' failed (code=$error); falling back to '${nextLocale ?: "default"}'"
                    )
                    postSessionDelayed(DESTROY_COOLDOWN_MS) {
                        if (shouldAutoRestart && attemptId == activeAttemptId) {
                            startAttempt(silent = lastWasSilent, bargeIn = lastWasBargeIn, forceRecreate = true)
                        }
                    }
                    return
                }
            }

            // 2. User-requested finishListening() resulting in ERROR_CLIENT: commit partial if any
            if (error == SpeechRecognizer.ERROR_CLIENT && activeAttemptFinishing) {
                if (partialSnapshot.isNotEmpty()) {
                    logger.d(TAG, "Committing partial result on finishListening client cancel (chars=${partialSnapshot.length})")
                    consecutiveSilentRestarts = 0
                    _partialResults.value = ""
                    _state.value = SpeechState.Result(partialSnapshot)
                } else {
                    _state.value = SpeechState.Idle
                }
                return
            }

            // 3. Transient server disconnect (11), busy recognizer (8), or unsolicited client error (5):
            //    cleanly recreate and retry.
            if (error == ERROR_SERVER_DISCONNECTED ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                error == SpeechRecognizer.ERROR_CLIENT
            ) {
                if (retryCount < maxRetries && shouldAutoRestart) {
                    retryCount++
                    val backoffMs = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 300L else 180L
                    logger.d(TAG, "Transient recognizer error $error, retrying ($retryCount/$maxRetries) in ${backoffMs}ms")
                    postSessionDelayed(backoffMs) {
                        if (shouldAutoRestart && attemptId == activeAttemptId) {
                            startAttempt(silent = lastWasSilent, bargeIn = lastWasBargeIn, forceRecreate = true)
                        }
                    }
                    return
                }
                logger.w(TAG, "Transient error $error persisted after $maxRetries retries")
                _state.value = if (error == SpeechRecognizer.ERROR_CLIENT) {
                    SpeechState.Idle
                } else {
                    SpeechState.Error(
                        if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                            "Microphone is busy — please try again in a moment."
                        } else {
                            "Speech service disconnected — please try again."
                        }
                    )
                }
                return
            }

            // 4. Silence / no-match: commit captured partial words if any, else idle or continuous restart
            if (isSilence) {
                if (partialSnapshot.isNotEmpty()) {
                    logger.d(TAG, "Recovering captured partial speech on silence/no-match ($error, chars=${partialSnapshot.length})")
                    consecutiveSilentRestarts = 0
                    _partialResults.value = ""
                    _state.value = SpeechState.Result(partialSnapshot)
                    return
                }
                if (continuousListening && shouldAutoRestart && consecutiveSilentRestarts < maxSilentRestarts) {
                    consecutiveSilentRestarts++
                    val backoffMs = 350L * consecutiveSilentRestarts.coerceAtMost(6)
                    logger.d(
                        TAG,
                        "Continuous mode: auto-restarting (#$consecutiveSilentRestarts in ${backoffMs}ms, bargeIn=$lastWasBargeIn)"
                    )
                    // Keep Listening state without emitting Idle so FGS and UI never flicker
                    postSessionDelayed(backoffMs) {
                        if (continuousListening && shouldAutoRestart && attemptId == activeAttemptId) {
                            startAttempt(silent = true, bargeIn = lastWasBargeIn, forceRecreate = false)
                        }
                    }
                    return
                }
                logger.d(TAG, "Silence/no-match ($error), going to idle")
                _state.value = SpeechState.Idle
                return
            }

            val message = when (error) {
                SpeechRecognizer.ERROR_AUDIO -> "Couldn't access the microphone — please try again."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required for voice input."
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network issue during speech recognition — please try again."
                SpeechRecognizer.ERROR_SERVER -> "Speech service temporarily unavailable — please try again."
                ERROR_LANGUAGE_NOT_SUPPORTED,
                ERROR_LANGUAGE_UNAVAILABLE -> "Speech recognition language pack unavailable — check Google Speech Services in Android settings."
                else -> "Couldn't hear you clearly — please try again."
            }
            _state.value = SpeechState.Error(message)
        }

        override fun onResults(results: Bundle?) {
            if (isStale()) return
            terminated = true
            cancelSessionCallbacks()
            _audioLevel.value = 0f
            consecutiveSilentRestarts = 0

            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val bestMatch = matches?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
            val text = bestMatch.ifBlank { activeAttemptLastPartial.trim() }
            _partialResults.value = ""
            logger.d(TAG, "onResults (attempt=$attemptId, chars=${text.length})")
            _state.value = if (text.isNotEmpty()) {
                SpeechState.Result(text)
            } else {
                SpeechState.Idle
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (isStale()) return
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = matches?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
            if (text.isNotEmpty()) {
                activeAttemptSpeechStarted = true
                activeAttemptLastVoiceAtMs = SystemClock.elapsedRealtime()
                activeAttemptLastPartial = text
                cancelNoSpeechTimer()
                cancelFirstPartialTimer()
                bumpSilenceTailTimer(attemptId)
                _partialResults.value = text
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    override fun startListening(dictationMode: Boolean) {
        logger.d(TAG, "startListening(dictationMode=$dictationMode) called")
        beginSession(silent = false, bargeIn = false, resetSilentCounter = true, dictationMode = dictationMode)
    }

    override fun startListeningSilent(dictationMode: Boolean) {
        logger.d(TAG, "startListeningSilent(dictationMode=$dictationMode) called")
        beginSession(silent = true, bargeIn = false, resetSilentCounter = false, dictationMode = dictationMode)
    }

    override fun startListeningForBargeIn() {
        logger.d(TAG, "startListeningForBargeIn() called")
        beginSession(silent = false, bargeIn = true, resetSilentCounter = false, dictationMode = false)
    }

    private fun beginSession(
        silent: Boolean,
        bargeIn: Boolean,
        resetSilentCounter: Boolean,
        dictationMode: Boolean
    ) {
        retryCount = 0
        if (resetSilentCounter) consecutiveSilentRestarts = 0
        shouldAutoRestart = true
        lastWasSilent = silent
        lastWasBargeIn = bargeIn
        lastDictationMode = dictationMode

        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            logger.e(TAG, "Speech recognition not available")
            _state.value = SpeechState.Error("Speech recognition isn't available on this device.")
            return
        }

        runOnMain {
            if (!shouldAutoRestart) return@runOnMain
            currentCandidates = SpeechLocaleResolver.buildCandidates(
                deviceLocale = Locale.getDefault(),
                installedOnDevice = installedOnDeviceLanguages,
                onlineSupported = onlineSupportedLanguages,
                preferredWorking = resolvedWorkingLocale
            )
            currentCandidateIndex = 0
            startAttempt(silent = silent, bargeIn = bargeIn, forceRecreate = false)
        }
    }

    private fun startAttempt(silent: Boolean, bargeIn: Boolean, forceRecreate: Boolean) {
        if (!shouldAutoRestart) return
        cancelSessionCallbacks()

        val attemptId = ++activeAttemptId
        activeAttemptSpeechStarted = false
        activeAttemptLastPartial = ""
        activeAttemptFinishing = false
        activeAttemptReadyAtMs = 0L
        activeAttemptPeakLevel = 0f
        _partialResults.value = ""
        _audioLevel.value = 0f

        // Give instant visual feedback on manual tap (never overwrite Speaking during barge-in)
        if (!bargeIn) {
            _state.value = SpeechState.Listening
        }

        if (silent && !bargeIn) {
            muteBeep()
        }

        val needsDelay = forceRecreate && speechRecognizer != null
        if (forceRecreate) {
            destroyRecognizerLocked()
        }

        val launchBlock = {
            if (shouldAutoRestart && attemptId == activeAttemptId) {
                try {
                    val recognizer = speechRecognizer ?: createExternalSpeechRecognizer()?.also {
                        speechRecognizer = it
                    }
                    if (recognizer == null) {
                        logger.e(TAG, "Failed to create SpeechRecognizer")
                        unmuteBeep()
                        _state.value = SpeechState.Error("Couldn't initialize speech recognition.")
                    } else {
                        probeRecognitionSupportOnce(recognizer)

                        val localeTag = currentCandidates.getOrNull(currentCandidateIndex)
                        currentLocaleTag = localeTag
                        val intent = buildRecognizerIntent(localeTag)

                        recognizer.setRecognitionListener(createAttemptListener(attemptId))
                        logger.d(
                            TAG,
                            "Starting SpeechRecognizer (attempt=$attemptId, locale=${localeTag ?: "default"}, reused=${!needsDelay && !forceRecreate})"
                        )
                        recognizer.startListening(intent)

                        // Startup watchdog: retry once on same locale (3s) if OEM service hangs
                        postSessionDelayed(STARTUP_WATCHDOG_MS) {
                            if (attemptId != activeAttemptId) return@postSessionDelayed
                            logger.w(TAG, "Startup watchdog fired (attempt=$attemptId, locale=${localeTag ?: "default"})")
                            destroyRecognizerLocked()
                            unmuteBeep()
                            if (shouldAutoRestart && retryCount < 1) {
                                retryCount++
                                startAttempt(silent = silent, bargeIn = bargeIn, forceRecreate = true)
                            } else {
                                _state.value = SpeechState.Error("Speech service didn't respond — please try again.")
                            }
                        }
                    }
                } catch (e: Exception) {
                    logger.e(TAG, "Error creating/starting speech recognition", e)
                    destroyRecognizerLocked()
                    unmuteBeep()
                    _state.value = SpeechState.Error("Couldn't start voice listening — please try again.")
                }
            }
        }

        if (needsDelay) {
            postSessionDelayed(DESTROY_COOLDOWN_MS, launchBlock)
        } else {
            launchBlock()
        }
    }

    private fun buildRecognizerIntent(localeTag: String?): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            if (lastDictationMode) {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2_500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3_500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 3_000L)
            } else {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_100L)
            }
            // On Android 14+ (API 34+), enable automatic multi-language detection & switching
            // so users can speak any supported language naturally without manual locale switching.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                putExtra(
                    RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH,
                    RecognizerIntent.LANGUAGE_SWITCH_BALANCED
                )
            }
            if (!localeTag.isNullOrBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, localeTag)
            }
        }
    }

    private fun probeRecognitionSupportOnce(recognizer: SpeechRecognizer) {
        if (didProbeSupport || isProbingSupport || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        probeRecognitionSupportApi33(recognizer)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun probeRecognitionSupportApi33(recognizer: SpeechRecognizer) {
        isProbingSupport = true
        runCatching {
            val probeIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            }
            recognizer.checkRecognitionSupport(
                probeIntent,
                ContextCompat.getMainExecutor(context),
                object : RecognitionSupportCallback {
                    override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                        isProbingSupport = false
                        didProbeSupport = true
                        installedOnDeviceLanguages = recognitionSupport.installedOnDeviceLanguages
                        supportedOnDeviceLanguages = recognitionSupport.supportedOnDeviceLanguages
                        onlineSupportedLanguages = recognitionSupport.onlineLanguages
                        logger.d(
                            TAG,
                            "RecognitionSupport: installed=$installedOnDeviceLanguages, online=${onlineSupportedLanguages.take(8)} (${onlineSupportedLanguages.size} total)"
                        )
                    }

                    override fun onError(error: Int) {
                        isProbingSupport = false
                        logger.d(TAG, "checkRecognitionSupport unavailable (code=$error)")
                    }
                }
            )
        }.onFailure {
            isProbingSupport = false
            logger.d(TAG, "checkRecognitionSupport threw: ${it.message}")
        }
    }

    private fun maybeTriggerModelDownload(localeTag: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (supportedOnDeviceLanguages.none { it.equals(localeTag, ignoreCase = true) }) return
        if (!didTriggerDownloadFor.add(localeTag)) return
        runCatching {
            val dlIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            }
            val tmp = createExternalSpeechRecognizer() ?: return
            tmp.triggerModelDownload(dlIntent)
            logger.d(TAG, "Triggered background speech model download for $localeTag")
            // Posted WITHOUT sessionToken so cancelSessionCallbacks() never leaks this ServiceConnection
            mainHandler.postDelayed({ runCatching { tmp.destroy() } }, 1_000L)
        }
    }

    private fun destroyRecognizerLocked() {
        val current = speechRecognizer ?: return
        speechRecognizer = null
        runCatching { current.cancel() }
        runCatching { current.destroy() }
    }

    /**
     * Avoid accidentally binding to our own stub [AssistantRecognitionService] when the user
     * selects Strawberry as the system Default Digital Assistant.
     */
    private fun createExternalSpeechRecognizer(): SpeechRecognizer? {
        if (!didResolveExternalComponent) {
            didResolveExternalComponent = true
            cachedExternalComponent = runCatching {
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
        }

        val component = cachedExternalComponent
        return if (component != null) {
            SpeechRecognizer.createSpeechRecognizer(context, component)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
    }

    override fun finishListening() {
        runOnMain {
            val partial = activeAttemptLastPartial.trim()
            val recognizer = speechRecognizer
            val elapsedSinceReady = if (activeAttemptReadyAtMs > 0L) {
                SystemClock.elapsedRealtime() - activeAttemptReadyAtMs
            } else 0L
            // Support short utterances ("yes", "stop") where partials lag ~300ms behind RMS speech onset
            val likelySpoke = activeAttemptSpeechStarted ||
                partial.isNotEmpty() ||
                (elapsedSinceReady >= 350L && activeAttemptPeakLevel >= 0.15f)

            if (recognizer == null || !likelySpoke) {
                stopListening()
                return@runOnMain
            }

            val snapAttempt = activeAttemptId
            activeAttemptFinishing = true
            shouldAutoRestart = false
            _audioLevel.value = 0f
            logger.d(TAG, "finishListening(): requesting final results (partialChars=${partial.length}, peak=$activeAttemptPeakLevel)")
            runCatching { recognizer.stopListening() }

            cancelSessionCallbacks()
            postSessionDelayed(FINISH_WATCHDOG_MS) {
                if (snapAttempt != activeAttemptId) return@postSessionDelayed
                activeAttemptId++
                destroyRecognizerLocked()
                unmuteBeep()
                val text = activeAttemptLastPartial.trim()
                _partialResults.value = ""
                if (text.isNotEmpty()) {
                    logger.d(TAG, "finishListening watchdog committing partial (chars=${text.length})")
                    _state.value = SpeechState.Result(text)
                } else if (_state.value is SpeechState.Listening) {
                    _state.value = SpeechState.Idle
                }
            }
        }
    }

    override fun stopListening() {
        shouldAutoRestart = false
        lastDictationMode = false
        _audioLevel.value = 0f
        runOnMain {
            activeAttemptId++
            activeAttemptFinishing = false
            activeAttemptSpeechStarted = false
            activeAttemptLastPartial = ""
            activeAttemptReadyAtMs = 0L
            activeAttemptPeakLevel = 0f
            cancelSessionCallbacks()
            unmuteBeep()
            destroyRecognizerLocked()
            _partialResults.value = ""
            if (_state.value is SpeechState.Listening) {
                _state.value = SpeechState.Idle
            }
        }
    }

    override fun resetState() {
        _state.value = SpeechState.Idle
        _partialResults.value = ""
        _audioLevel.value = 0f
    }

    override fun destroy() {
        shouldAutoRestart = false
        runOnMain {
            activeAttemptId++
            cancelSessionCallbacks()
            unmuteBeep()
            destroyRecognizerLocked()
        }
    }

    private fun muteBeep() {
        try {
            if (didMuteAudio) {
                // Re-arm safety timer if already muted
                mainHandler.removeCallbacks(unmuteSafetyRunnable)
                mainHandler.postDelayed(unmuteSafetyRunnable, 1_500L)
                return
            }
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
            mainHandler.postDelayed(unmuteSafetyRunnable, 1_500L)
            logger.d(TAG, "Muted beep sound")
        } catch (e: Exception) {
            logger.e(TAG, "Failed to mute beep", e)
        }
    }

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
