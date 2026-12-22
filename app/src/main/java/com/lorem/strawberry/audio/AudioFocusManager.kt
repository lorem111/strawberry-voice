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
    @Volatile
    private var pauseOnTransientLoss: Boolean = true

    private val listener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                logger.d(TAG, "Audio focus lost permanently ($focusChange) — stopping active audio")
                currentLossCallback?.invoke()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                val mode = audioManager.mode
                val inCallOrRing = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
                if (pauseOnTransientLoss || inCallOrRing) {
                    logger.d(TAG, "Audio focus lost transiently ($focusChange, inCall=$inCallOrRing) — pausing")
                    currentLossCallback?.invoke()
                } else {
                    logger.d(TAG, "Ignoring non-call transient audio focus loss while listening/barge-in")
                }
            }
        }
    }

    override fun requestForSpeech(
        useVoiceCommunication: Boolean,
        ignoreTransientLoss: Boolean,
        onFocusLost: () -> Unit
    ): Boolean {
        return requestInternal(
            gainType = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            usage = if (useVoiceCommunication) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_ASSISTANT
            },
            pauseOnTransient = !ignoreTransientLoss,
            onFocusLost = onFocusLost
        )
    }

    override fun requestForListening(onFocusLost: () -> Unit): Boolean {
        // Pause background music/podcasts (GAIN_TRANSIENT) so they don't bleed into the mic,
        // while ignoring non-call transient focus loss from the external Google Speech service.
        return requestInternal(
            gainType = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            usage = AudioAttributes.USAGE_ASSISTANT,
            pauseOnTransient = false,
            onFocusLost = onFocusLost
        )
    }

    private fun requestInternal(
        gainType: Int,
        usage: Int,
        pauseOnTransient: Boolean,
        onFocusLost: () -> Unit
    ): Boolean {
        abandon()
        pauseOnTransientLoss = pauseOnTransient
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
