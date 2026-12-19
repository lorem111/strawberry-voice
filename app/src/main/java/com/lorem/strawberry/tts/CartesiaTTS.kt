package com.lorem.strawberry.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.TtsEngine
import com.lorem.strawberry.core.TtsState
import com.lorem.strawberry.settings.TtsEngineId
import com.lorem.strawberry.telemetry.UsageLogger

@Serializable
data class CartesiaGenerationConfig(
    val speed: Float
)

@Serializable
data class CartesiaRequest(
    val model_id: String,
    val transcript: String,
    val voice: String,
    val output_format: CartesiaOutputFormat,
    val language: String = "en",
    val generation_config: CartesiaGenerationConfig? = null
)

@Serializable
data class CartesiaOutputFormat(
    val container: String,
    val encoding: String,
    val sample_rate: Int
)

class CartesiaTTS(
    private val tokenProvider: suspend (invalidToken: String?) -> String?,
    private val logger: AppLogger
) : TtsEngine {

    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
    }

    @Volatile
    private var audioTrack: AudioTrack? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var speakJob: Job? = null

    private val _state = MutableStateFlow<TtsState>(TtsState.Idle)
    override val state: StateFlow<TtsState> = _state.asStateFlow()

    override val id: String = TtsEngineId.CARTESIA
    override var voice: String? = CartesiaVoices.DEFAULT
    override var useVoiceCommunication: Boolean = false
    override var speechRate: Float = 1.0f

    companion object {
        private const val TAG = "CartesiaTTS"
        private const val SAMPLE_RATE = 24000
        private const val API_URL = "https://api.cartesia.ai/tts/bytes"
        private const val API_VERSION = "2026-08-14"
        private const val MODEL_ID = "sonic-3.6"
    }

    private enum class Attempt { STREAMED, UNAUTHORIZED, FAILED }

    override fun speak(text: String) {
        val voiceId = CartesiaVoices.resolveValid(voice)
        speakJob?.cancel()
        releaseTrack()
        // Reset state synchronously so observers never read a stale Error from a prior utterance
        _state.value = TtsState.Idle
        speakJob = scope.launch {
            try {
                _state.value = TtsState.Speaking()

                logger.d(TAG, "Starting Cartesia streaming TTS...")
                val startTime = System.currentTimeMillis()

                val streamed = streamAudio(text, voiceId, startTime)

                if (streamed) {
                    val durationMs = System.currentTimeMillis() - startTime
                    UsageLogger.logTtsUsage(
                        engine = "cartesia",
                        durationMs = durationMs,
                        textLength = text.length
                    )
                }
            } catch (e: CancellationException) {
                releaseTrack()
                throw e
            } catch (e: Exception) {
                logger.e(TAG, "Cartesia TTS error", e)
                releaseTrack()
                _state.value = TtsState.Error("Voice playback unavailable")
            }
        }
    }

    private suspend fun streamAudio(text: String, voiceId: String, startTime: Long): Boolean {
        var token = tokenProvider(null)
        if (token == null) {
            logger.e(TAG, "No Cartesia token available (not signed in or over quota)")
            releaseTrack()
            _state.value = TtsState.Error("HD voice unavailable — switching to device voice")
            return false
        }

        // Attempt once; on a 401 the token is stale/expired, so refresh and retry once.
        var outcome = streamOnce(text, voiceId, startTime, token)
        if (outcome == Attempt.UNAUTHORIZED) {
            logger.d(TAG, "Cartesia 401 — refreshing token and retrying once")
            token = tokenProvider(token)
            outcome = if (token == null) Attempt.FAILED
                      else streamOnce(text, voiceId, startTime, token)
        }

        if (outcome != Attempt.STREAMED) {
            releaseTrack()
            if (_state.value !is TtsState.Error) {
                _state.value = TtsState.Error("Voice playback unavailable")
            }
            return false
        }

        // Wait briefly for AudioTrack stream buffer to drain
        kotlinx.coroutines.delay(350L)
        cleanup()
        return true
    }

    /** One TTS request+stream attempt. Returns whether it streamed, hit a 401, or otherwise failed. */
    private suspend fun streamOnce(text: String, voiceId: String, startTime: Long, token: String): Attempt {
        var firstChunkReceived = false
        var totalBytesWritten = 0
        var result = Attempt.STREAMED

        // Use preparePost for true streaming - doesn't wait for full response
        client.preparePost(API_URL) {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            header("Cartesia-Version", API_VERSION)
            setBody(
                CartesiaRequest(
                    model_id = MODEL_ID,
                    transcript = text,
                    voice = voiceId,
                    output_format = CartesiaOutputFormat(
                        container = "raw",
                        encoding = "pcm_f32le",
                        sample_rate = SAMPLE_RATE
                    ),
                    generation_config = if (speechRate != 1.0f) {
                        CartesiaGenerationConfig(speed = speechRate.coerceIn(0.6f, 1.5f))
                    } else null
                )
            )
        }.execute { response ->
            if (response.status.value != 200) {
                val errorBody = response.bodyAsText()
                logger.e(TAG, "Cartesia API error: ${response.status} - $errorBody")
                if (response.status.value == 401) {
                    // Let the caller refresh + retry; don't tear down yet.
                    result = Attempt.UNAUTHORIZED
                } else {
                    releaseTrack()
                    _state.value = TtsState.Error("Voice playback unavailable")
                    result = Attempt.FAILED
                }
                return@execute
            }

            // Stream the audio bytes as they arrive
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(8192)
            var carryOver = ByteArray(0) // Hold incomplete float bytes

            try {
                while (!channel.isClosedForRead) {
                    coroutineContext.ensureActive()
                    val bytesRead = channel.readAvailable(buffer)
                    if (bytesRead > 0) {
                        if (!firstChunkReceived) {
                            firstChunkReceived = true
                            initAudioTrack()
                            audioTrack?.play()
                            val latency = System.currentTimeMillis() - startTime
                            _state.value = TtsState.Speaking(latencyMs = latency)
                            logger.d(TAG, "First audio chunk received in ${latency}ms")
                        }

                        // Combine carryover bytes with new data
                        val combined = if (carryOver.isNotEmpty()) {
                            carryOver + buffer.copyOf(bytesRead)
                        } else {
                            buffer.copyOf(bytesRead)
                        }

                        // Only process complete 4-byte floats
                        val usableBytes = (combined.size / 4) * 4
                        val remainder = combined.size % 4

                        if (usableBytes > 0) {
                            val floatCount = usableBytes / 4
                            val floatBuffer = FloatArray(floatCount)
                            ByteBuffer.wrap(combined, 0, usableBytes)
                                .order(ByteOrder.LITTLE_ENDIAN)
                                .asFloatBuffer()
                                .get(floatBuffer)

                            audioTrack?.write(floatBuffer, 0, floatCount, AudioTrack.WRITE_BLOCKING)
                            totalBytesWritten += usableBytes
                        }

                        // Save remainder for next iteration
                        carryOver = if (remainder > 0) {
                            combined.copyOfRange(usableBytes, combined.size)
                        } else {
                            ByteArray(0)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(TAG, "Audio stream interrupted: ${e.message}")
                result = Attempt.FAILED
            }

            if (totalBytesWritten == 0 && result == Attempt.STREAMED) {
                logger.w(TAG, "Audio stream returned 0 bytes")
                result = Attempt.FAILED
            }

            logger.d(TAG, "Streaming complete. Total bytes: $totalBytesWritten, result=$result")
        }

        return result
    }

    private fun initAudioTrack() {
        val bufferSize = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        )

        // Use VOICE_COMMUNICATION for Bluetooth SCO routing in car mode
        val audioUsage = if (useVoiceCommunication) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(audioUsage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun releaseTrack() {
        try {
            audioTrack?.stop()
        } catch (_: Exception) {
        } finally {
            audioTrack?.release()
            audioTrack = null
        }
    }

    private fun cleanup() {
        releaseTrack()
        _state.value = TtsState.Idle
    }

    override fun stop() {
        speakJob?.cancel()
        speakJob = null
        cleanup()
    }

    override fun destroy() {
        stop()
        scope.cancel()
        client.close()
    }
}
