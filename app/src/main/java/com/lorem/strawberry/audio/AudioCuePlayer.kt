package com.lorem.strawberry.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.sin

interface AudioCueController {
    fun playListenStart(useVoiceCommunication: Boolean = false)
    fun playActionDone(useVoiceCommunication: Boolean = false)
}

object NoOpAudioCueController : AudioCueController {
    override fun playListenStart(useVoiceCommunication: Boolean) {}
    override fun playActionDone(useVoiceCommunication: Boolean) {}
}

/**
 * Generates ultra-subtle, crisp sine-envelope earcons in memory (zero asset overhead)
 * so eyes-free / Car Mode users always get gentle auditory confirmation.
 */
@Singleton
class AudioCuePlayer @Inject constructor(
    private val appScope: CoroutineScope
) : AudioCueController {

    companion object {
        private const val SAMPLE_RATE = 24000
    }

    private val listenTone: ShortArray by lazy {
        synthesizeChime(freqStart = 587.33, freqEnd = 880.0, durationMs = 70, gain = 0.08)
    }

    private val doneTone: ShortArray by lazy {
        synthesizeChime(freqStart = 659.25, freqEnd = 987.77, durationMs = 95, gain = 0.09)
    }

    override fun playListenStart(useVoiceCommunication: Boolean) {
        playSamples(listenTone, useVoiceCommunication)
    }

    override fun playActionDone(useVoiceCommunication: Boolean) {
        playSamples(doneTone, useVoiceCommunication)
    }

    private fun playSamples(samples: ShortArray, useVoiceCommunication: Boolean) {
        appScope.launch(Dispatchers.IO) {
            var track: AudioTrack? = null
            try {
                val byteCount = samples.size * 2
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(
                                if (useVoiceCommunication) AudioAttributes.USAGE_VOICE_COMMUNICATION
                                else AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
                            )
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(byteCount)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(samples, 0, samples.size)
                track.play()
                kotlinx.coroutines.delay(140)
            } catch (_: Exception) {
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
            }
        }
    }

    private fun synthesizeChime(
        freqStart: Double,
        freqEnd: Double,
        durationMs: Int,
        gain: Double
    ): ShortArray {
        val total = (SAMPLE_RATE * durationMs) / 1000
        val out = ShortArray(total)
        var phase = 0.0
        for (i in 0 until total) {
            val t = i.toDouble() / total
            val freq = freqStart + (freqEnd - freqStart) * t
            // Smooth Hann fade-in / fade-out envelope (zero click)
            val env = sin(PI * t)
            phase += 2.0 * PI * freq / SAMPLE_RATE
            val sample = (sin(phase) * env * gain * Short.MAX_VALUE).toInt()
            out[i] = sample.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }
}
