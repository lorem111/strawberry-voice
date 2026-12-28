package com.lorem.strawberry.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.TtsEngine
import com.lorem.strawberry.core.TtsState
import com.lorem.strawberry.settings.TtsEngineId
import com.lorem.strawberry.telemetry.UsageLogger
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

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

/**
 * Streaming HD voice synthesizer with gapless single-AudioTrack session reuse,
 * next-sentence prefetching, and accurate playbackHeadPosition drain detection.
 */
class CartesiaTTS(
    private val tokenProvider: suspend (invalidToken: String?) -> String?,
    private val logger: AppLogger
) : TtsEngine {

    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 15_000
            requestTimeoutMillis = 30_000
        }
    }

    private val trackLock = Any()
    private val trackGeneration = AtomicLong(0L)
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var trackVoiceComm: Boolean = false
    @Volatile
    private var sessionMode: Boolean = false
    @Volatile
    private var sessionFramesWritten: Long = 0L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var speakJob: Job? = null
    private var endSessionJob: Job? = null

    private val prefetchLock = Any()
    private var prefetchedKey: String? = null
    private var prefetchedDeferred: Deferred<ByteArray?>? = null

    private val _state = MutableStateFlow<TtsState>(TtsState.Idle)
    override val state: StateFlow<TtsState> = _state.asStateFlow()

    override val id: String = TtsEngineId.CARTESIA
    @Volatile
    override var voice: String? = CartesiaVoices.DEFAULT
    @Volatile
    override var useVoiceCommunication: Boolean = false
    @Volatile
    override var speechRate: Float = 1.0f

    companion object {
        private const val TAG = "CartesiaTTS"
        private const val SAMPLE_RATE = 24000
        private const val API_URL = "https://api.cartesia.ai/tts/bytes"
        private const val API_VERSION = "2026-08-14"
        private const val MODEL_ID = "sonic-3.6"
    }

    private enum class Attempt { STREAMED, UNAUTHORIZED, FAILED }

    override fun beginSession() {
        endSessionJob?.cancel()
        endSessionJob = null
        sessionMode = true
        sessionFramesWritten = 0L
        clearPrefetch()
    }

    override fun prefetch(text: String) {
        val voiceId = CartesiaVoices.resolveValid(voice)
        val key = "$voiceId|$speechRate|$text"
        synchronized(prefetchLock) {
            if (prefetchedKey == key && prefetchedDeferred?.isCancelled == false) return
            prefetchedDeferred?.cancel()
            prefetchedKey = key
            prefetchedDeferred = scope.async {
                downloadFullPcm(text, voiceId)
            }
        }
    }

    override fun endSession() {
        sessionMode = false
        clearPrefetch()
        endSessionJob?.cancel()
        val myGen = trackGeneration.get()
        endSessionJob = scope.launch {
            drainAndReleaseSession(myGen)
        }
    }

    override suspend fun endSessionAndAwaitPlayback() {
        sessionMode = false
        clearPrefetch()
        endSessionJob?.cancel()
        endSessionJob = null
        val myGen = trackGeneration.get()
        drainAndReleaseSession(myGen)
    }

    private suspend fun drainAndReleaseSession(expectedGeneration: Long) {
        try {
            drainPlaybackHead(maxWaitMs = 2500L, expectedGeneration = expectedGeneration)
        } finally {
            var released = false
            synchronized(trackLock) {
                if (trackGeneration.get() == expectedGeneration) {
                    releaseTrackLocked()
                    released = true
                }
            }
            if (released && _state.value is TtsState.Speaking) {
                _state.value = TtsState.Idle
            }
        }
    }

    /**
     * Synchronously claims any matching prefetched [Deferred] before returning so callers
     * can safely invoke [prefetch] for the following sentence immediately after [speak].
     */
    override fun speak(text: String) {
        val voiceId = CartesiaVoices.resolveValid(voice)
        endSessionJob?.cancel()
        endSessionJob = null
        speakJob?.cancel()
        if (!sessionMode) {
            releaseTrack()
            sessionFramesWritten = 0L
        }
        _state.value = TtsState.Speaking()

        val prefetchKey = "$voiceId|$speechRate|$text"
        val existingPrefetch = synchronized(prefetchLock) {
            if (prefetchedKey == prefetchKey) {
                val d = prefetchedDeferred
                prefetchedKey = null
                prefetchedDeferred = null
                d
            } else {
                null
            }
        }

        val appliedRate = speechRate.coerceIn(0.6f, 1.5f)
        val voiceAlias = CartesiaVoices.displayName(voiceId) ?: voiceId.take(8)
        logger.d(
            TAG,
            "TTS speak (voice=$voiceAlias, id=${voiceId.take(8)}, rate=${String.format(Locale.US, "%.2f", appliedRate)}, chars=${text.length}, prefetched=${existingPrefetch != null})"
        )

        speakJob = scope.launch {
            try {
                val startTime = System.currentTimeMillis()

                // Fast path: if sentence was prefetched while previous sentence played, write straight to AudioTrack!
                val prefetchedBytes = existingPrefetch?.await()
                val firstChunkMs: Long? = if (prefetchedBytes != null && prefetchedBytes.size >= 4) {
                    val ttfb = writePcmBytes(prefetchedBytes, startTime)
                    if (ttfb == null) {
                        coroutineContext.ensureActive()
                        releaseTrack()
                        _state.value = TtsState.Error("Voice playback unavailable")
                    }
                    ttfb
                } else {
                    streamAudio(text, voiceId, startTime)
                }

                if (firstChunkMs != null) {
                    UsageLogger.logTtsUsage(
                        engine = "cartesia",
                        durationMs = firstChunkMs.coerceAtLeast(0L),
                        textLength = text.length
                    )
                    if (sessionMode) {
                        // Keep AudioTrack alive for gapless next sentence; drain only at endSession()
                        _state.value = TtsState.Idle
                    } else {
                        val myGen = trackGeneration.get()
                        drainPlaybackHead(maxWaitMs = 2000L, expectedGeneration = myGen)
                        coroutineContext.ensureActive()
                        var released = false
                        synchronized(trackLock) {
                            if (trackGeneration.get() == myGen) {
                                releaseTrackLocked()
                                released = true
                            }
                        }
                        if (released) {
                            _state.value = TtsState.Idle
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (!sessionMode) releaseTrack()
                throw e
            } catch (e: Exception) {
                logger.e(TAG, "Cartesia TTS error", e)
                releaseTrack()
                _state.value = TtsState.Error("Voice playback unavailable")
            }
        }
    }

    private suspend fun downloadFullPcm(text: String, voiceId: String): ByteArray? {
        return try {
            var token = tokenProvider(null) ?: return null
            val first = fetchBytesOnce(text, voiceId, token)
            if (first.first == Attempt.UNAUTHORIZED) {
                token = tokenProvider(token) ?: return null
                val retry = fetchBytesOnce(text, voiceId, token)
                if (retry.first == Attempt.STREAMED) retry.second else null
            } else if (first.first == Attempt.STREAMED) {
                first.second
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.d(TAG, "Prefetch skipped: ${e.message}")
            null
        }
    }

    private suspend fun fetchBytesOnce(text: String, voiceId: String, token: String): Pair<Attempt, ByteArray?> {
        var attempt = Attempt.FAILED
        val out = ByteArrayOutputStream()
        client.preparePost(API_URL) {
            applyRequest(text, voiceId, token)
        }.execute { response ->
            if (response.status.value == 401) {
                attempt = Attempt.UNAUTHORIZED
                return@execute
            }
            if (response.status.value != 200) {
                attempt = Attempt.FAILED
                return@execute
            }
            val channel = response.bodyAsChannel()
            val buf = ByteArray(8192)
            while (!channel.isClosedForRead) {
                coroutineContext.ensureActive()
                val n = channel.readAvailable(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            attempt = if (out.size() >= 4) Attempt.STREAMED else Attempt.FAILED
        }
        return attempt to (if (attempt == Attempt.STREAMED) out.toByteArray() else null)
    }

    private suspend fun writePcmBytes(bytes: ByteArray, startTime: Long): Long? {
        val trackGen = ensureAudioTrack()
        val firstChunkMs = (System.currentTimeMillis() - startTime).coerceAtLeast(0L)
        _state.value = TtsState.Speaking(latencyMs = firstChunkMs)
        val usable = (bytes.size / 4) * 4
        if (usable <= 0) return null
        val chunkBytes = 8192
        var offset = 0
        while (offset < usable) {
            coroutineContext.ensureActive()
            val len = minOf(chunkBytes, usable - offset)
            val floatCount = len / 4
            val floatBuffer = FloatArray(floatCount)
            ByteBuffer.wrap(bytes, offset, len)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asFloatBuffer()
                .get(floatBuffer)
            val written = writeFloatsSafe(trackGen, floatBuffer, floatCount)
            if (written < 0) {
                logger.w(TAG, "AudioTrack write failed (prefetched): code=$written")
                return null
            }
            offset += len
        }
        return firstChunkMs
    }

    private suspend fun writeFloatsSafe(
        expectedGeneration: Long,
        floatBuffer: FloatArray,
        floatCount: Int
    ): Int {
        var offset = 0
        while (offset < floatCount) {
            coroutineContext.ensureActive()
            val written = synchronized(trackLock) {
                if (trackGeneration.get() != expectedGeneration) return AudioTrack.ERROR_INVALID_OPERATION
                val tr = audioTrack ?: return AudioTrack.ERROR_INVALID_OPERATION
                if (tr.state != AudioTrack.STATE_INITIALIZED || tr.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    return AudioTrack.ERROR_INVALID_OPERATION
                }
                val w = tr.write(floatBuffer, offset, floatCount - offset, AudioTrack.WRITE_NON_BLOCKING)
                if (w > 0) sessionFramesWritten += w
                w
            }
            if (written < 0) return written
            offset += written
            if (written == 0) delay(10L)
        }
        return floatCount
    }

    private suspend fun streamAudio(text: String, voiceId: String, startTime: Long): Long? {
        var token = tokenProvider(null)
        if (token == null) {
            logger.e(TAG, "No Cartesia token available (not signed in or over quota)")
            releaseTrack()
            _state.value = TtsState.Error("HD voice unavailable — switching to device voice")
            return null
        }

        var (outcome, firstChunkMs) = streamOnce(text, voiceId, startTime, token)
        if (outcome == Attempt.UNAUTHORIZED) {
            logger.d(TAG, "Cartesia 401 — refreshing token and retrying once")
            token = tokenProvider(token)
            if (token == null) {
                outcome = Attempt.FAILED
                firstChunkMs = null
            } else {
                val retryStart = System.currentTimeMillis()
                val retryResult = streamOnce(text, voiceId, retryStart, token)
                outcome = retryResult.first
                firstChunkMs = retryResult.second
            }
        }

        if (outcome != Attempt.STREAMED || firstChunkMs == null) {
            releaseTrack()
            if (_state.value !is TtsState.Error) {
                _state.value = TtsState.Error("Voice playback unavailable")
            }
            return null
        }
        return firstChunkMs
    }

    private fun HttpRequestBuilder.applyRequest(text: String, voiceId: String, token: String) {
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
    }

    private suspend fun streamOnce(text: String, voiceId: String, startTime: Long, token: String): Pair<Attempt, Long?> {
        var firstChunkMs: Long? = null
        var totalBytesWritten = 0
        var result = Attempt.STREAMED

        client.preparePost(API_URL) {
            applyRequest(text, voiceId, token)
        }.execute { response ->
            if (response.status.value != 200) {
                val errorBody = response.bodyAsText()
                logger.e(TAG, "Cartesia API error: ${response.status} - $errorBody")
                if (response.status.value == 401) {
                    result = Attempt.UNAUTHORIZED
                } else {
                    releaseTrack()
                    _state.value = TtsState.Error("Voice playback unavailable")
                    result = Attempt.FAILED
                }
                return@execute
            }

            val channel = response.bodyAsChannel()
            val buffer = ByteArray(8192)
            var carryOver = ByteArray(0)
            var trackGen = -1L

            try {
                while (!channel.isClosedForRead) {
                    coroutineContext.ensureActive()
                    val bytesRead = channel.readAvailable(buffer)
                    if (bytesRead > 0) {
                        if (firstChunkMs == null) {
                            trackGen = ensureAudioTrack()
                            val latency = (System.currentTimeMillis() - startTime).coerceAtLeast(0L)
                            firstChunkMs = latency
                            _state.value = TtsState.Speaking(latencyMs = latency)
                            val voiceAlias = CartesiaVoices.displayName(voiceId) ?: voiceId.take(8)
                            val appliedRate = speechRate.coerceIn(0.6f, 1.5f)
                            logger.d(
                                TAG,
                                "First audio chunk received in ${latency}ms (voice=$voiceAlias, id=${voiceId.take(8)}, rate=${String.format(Locale.US, "%.2f", appliedRate)})"
                            )
                        }

                        val combined = if (carryOver.isNotEmpty()) {
                            carryOver + buffer.copyOf(bytesRead)
                        } else {
                            buffer.copyOf(bytesRead)
                        }

                        val usableBytes = (combined.size / 4) * 4
                        val remainder = combined.size % 4

                        if (usableBytes > 0) {
                            val floatCount = usableBytes / 4
                            val floatBuffer = FloatArray(floatCount)
                            ByteBuffer.wrap(combined, 0, usableBytes)
                                .order(ByteOrder.LITTLE_ENDIAN)
                                .asFloatBuffer()
                                .get(floatBuffer)

                            val written = writeFloatsSafe(trackGen, floatBuffer, floatCount)
                            if (written < 0) {
                                logger.w(TAG, "AudioTrack write failed (stream): code=$written")
                                result = Attempt.FAILED
                                break
                            }
                            totalBytesWritten += usableBytes
                        }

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
        }

        return result to firstChunkMs
    }

    private fun ensureAudioTrack(): Long = synchronized(trackLock) {
        val existing = audioTrack
        if (existing != null &&
            existing.state == AudioTrack.STATE_INITIALIZED &&
            trackVoiceComm == useVoiceCommunication
        ) {
            if (existing.playState != AudioTrack.PLAYSTATE_PLAYING) {
                existing.play()
            }
            return trackGeneration.get()
        }

        releaseTrackLocked()
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        ).coerceAtLeast(4096)

        val audioUsage = if (useVoiceCommunication) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }

        val created = AudioTrack.Builder()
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
            .setBufferSizeInBytes(minBuf * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        created.play()
        audioTrack = created
        trackVoiceComm = useVoiceCommunication
        sessionFramesWritten = 0L
        trackGeneration.get()
    }

    private suspend fun drainPlaybackHead(maxWaitMs: Long, expectedGeneration: Long) {
        val targetFrames = sessionFramesWritten
        if (targetFrames <= 0L) return
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            val head = synchronized(trackLock) {
                if (trackGeneration.get() != expectedGeneration) return
                val tr = audioTrack ?: return
                if (tr.playState != AudioTrack.PLAYSTATE_PLAYING) return
                tr.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            }
            if (head >= targetFrames - 480L) break
            delay(30L)
        }
    }

    private fun releaseTrackLocked() {
        trackGeneration.incrementAndGet()
        try {
            audioTrack?.stop()
        } catch (_: Exception) {
        } finally {
            audioTrack?.release()
            audioTrack = null
            sessionFramesWritten = 0L
        }
    }

    private fun releaseTrack() = synchronized(trackLock) {
        releaseTrackLocked()
    }

    private fun clearPrefetch() = synchronized(prefetchLock) {
        prefetchedDeferred?.cancel()
        prefetchedDeferred = null
        prefetchedKey = null
    }

    private fun cleanup() {
        releaseTrack()
        _state.value = TtsState.Idle
    }

    override fun stop() {
        sessionMode = false
        clearPrefetch()
        endSessionJob?.cancel()
        endSessionJob = null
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
