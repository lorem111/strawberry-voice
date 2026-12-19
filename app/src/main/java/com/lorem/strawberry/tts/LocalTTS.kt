package com.lorem.strawberry.tts

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.TtsEngine
import com.lorem.strawberry.core.TtsState
import com.lorem.strawberry.settings.TtsEngineId

class LocalTTS(
    context: Context,
    private val logger: AppLogger
) : TtsEngine {

    private var tts: TextToSpeech? = null
    private var isInitialized = false
    private val utteranceSeq = AtomicLong(0L)
    @Volatile
    private var activeUtteranceId: String? = null

    private val _state = MutableStateFlow<TtsState>(TtsState.Idle)
    override val state: StateFlow<TtsState> = _state.asStateFlow()

    override val id: String = TtsEngineId.LOCAL

    // Android's built-in TTS uses the device voice; no per-app voice selection
    override var voice: String? = null

    private var _useVoiceCommunication: Boolean = false
    override var useVoiceCommunication: Boolean
        get() = _useVoiceCommunication
        set(value) {
            _useVoiceCommunication = value
            updateAudioAttributes()
        }

    private var _speechRate: Float = 1.0f
    override var speechRate: Float
        get() = _speechRate
        set(value) {
            _speechRate = value.coerceIn(0.6f, 1.5f)
            if (isInitialized) {
                tts?.setSpeechRate(_speechRate)
            }
        }

    companion object {
        private const val TAG = "LocalTTS"
    }

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                isInitialized = true
                val defaultLangResult = tts?.setLanguage(Locale.getDefault())
                if (defaultLangResult == TextToSpeech.LANG_MISSING_DATA ||
                    defaultLangResult == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    tts?.language = Locale.US
                }
                tts?.setSpeechRate(_speechRate)
                updateAudioAttributes()

                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId != null && utteranceId != activeUtteranceId) return
                        _state.value = TtsState.Speaking()
                    }

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId != null && utteranceId != activeUtteranceId) return
                        _state.value = TtsState.Idle
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId != null && utteranceId != activeUtteranceId) return
                        _state.value = TtsState.Error("Voice playback unavailable")
                    }
                })

                logger.d(TAG, "TTS initialized successfully")
            } else {
                _state.value = TtsState.Error("Failed to initialize TTS")
                logger.e(TAG, "TTS initialization failed with status: $status")
            }
        }
    }

    private fun updateAudioAttributes() {
        if (!isInitialized) return

        val audioUsage = if (_useVoiceCommunication) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }

        tts?.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(audioUsage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        logger.d(TAG, "Audio attributes updated: useVoiceCommunication=$_useVoiceCommunication")
    }

    override fun speak(text: String) {
        if (!isInitialized) {
            _state.value = TtsState.Error("Device voice is still starting up — please try again.")
            return
        }

        // Reset stale Error synchronously before queuing new utterance
        _state.value = TtsState.Idle
        val id = "tts_${utteranceSeq.incrementAndGet()}"
        activeUtteranceId = id
        val rc = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        if (rc != TextToSpeech.SUCCESS) {
            _state.value = TtsState.Error("Voice playback unavailable")
        }
    }

    override fun stop() {
        activeUtteranceId = null
        tts?.stop()
        _state.value = TtsState.Idle
    }

    override fun destroy() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        isInitialized = false
    }
}
