package com.lorem.strawberry.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.AudioFocusController
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AudioFocusManager @Inject constructor(
    @ApplicationContext context: Context,
    private val logger: AppLogger
) : AudioFocusController {

    companion object {
        private const val TAG = "AudioFocusManager"
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var activeRequest: AudioFocusRequest? = null
    @Volatile
    private var currentLossCallback: (() -> Unit)? = null

    private val listener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                logger.d(TAG, "Audio focus lost ($focusChange) — pausing playback")
                currentLossCallback?.invoke()
            }
        }
    }

    override fun requestForSpeech(useVoiceCommunication: Boolean, onFocusLost: () -> Unit): Boolean {
        return requestInternal(
            gainType = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            usage = if (useVoiceCommunication) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_ASSISTANT
            },
            onFocusLost = onFocusLost
        )
    }

    override fun requestForListening(onFocusLost: () -> Unit): Boolean {
        return requestInternal(
            gainType = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
            usage = AudioAttributes.USAGE_ASSISTANT,
            onFocusLost = onFocusLost
        )
    }

    private fun requestInternal(gainType: Int, usage: Int, onFocusLost: () -> Unit): Boolean {
        abandon()
        currentLossCallback = onFocusLost
        return try {
            val attrs = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(gainType)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(listener)
                .build()
            val granted = audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (granted) {
                activeRequest = req
            }
            granted
        } catch (e: Exception) {
            logger.w(TAG, "Audio focus request failed: ${e.message}")
            true
        }
    }

    override fun abandon() {
        currentLossCallback = null
        activeRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
            activeRequest = null
        }
    }
}
