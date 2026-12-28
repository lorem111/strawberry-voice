package com.lorem.strawberry.llm

import com.lorem.strawberry.BuildConfig
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.ChatTurn
import com.lorem.strawberry.core.ImageEncoder
import com.lorem.strawberry.core.LlmClient
import com.lorem.strawberry.core.LlmReply
import com.lorem.strawberry.core.ReplyCompletion
import com.lorem.strawberry.settings.LlmModelId
import com.lorem.strawberry.telemetry.UsageLogger
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

// content is either a plain string or an array of typed parts (text / image_url)
@Serializable
data class OrRequestMessage(
    val role: String,
    val content: JsonElement
)

@Serializable
data class StreamOptions(
    // No default: kotlinx omits default-valued fields (encodeDefaults=false), which
    // would send `usage:{}` and make OpenRouter reject the request with a 400.
    val include: Boolean
)

@Serializable
data class ReasoningOptions(
    // No defaults: kotlinx omits default-valued fields when encodeDefaults=false.
    val effort: String,
    val exclude: Boolean
)

@Serializable
data class ChatRequest(
    val model: String? = null,
    val models: List<String>? = null,
    val messages: List<OrRequestMessage>,
    val stream: Boolean = false,
    // Asks OpenRouter to attach token usage to the final stream chunk
    val usage: StreamOptions? = null,
    val reasoning: ReasoningOptions? = null
)

// Streaming (SSE) chunk models
@Serializable
data class StreamDelta(
    val content: String? = null
)

@Serializable
data class StreamChoice(
    val delta: StreamDelta? = null,
    @SerialName("finish_reason")
    val finishReason: String? = null
)

@Serializable
data class StreamError(
    val message: String? = null
)

@Serializable
data class StreamChunk(
    val choices: List<StreamChoice> = emptyList(),
    val usage: UsageInfo? = null,
    val model: String? = null,
    val error: StreamError? = null
)

@Serializable
data class OrResponseMessage(
    val role: String,
    val content: String
)

@Serializable
data class ChatChoice(
    val message: OrResponseMessage,
    @SerialName("finish_reason")
    val finishReason: String? = null
)

@Serializable
data class UsageInfo(
    @SerialName("prompt_tokens")
    val promptTokens: Int = 0,
    @SerialName("completion_tokens")
    val completionTokens: Int = 0,
    @SerialName("total_tokens")
    val totalTokens: Int = 0
)

@Serializable
data class ChatResponse(
    val id: String? = null,
    val choices: List<ChatChoice>,
    val usage: UsageInfo? = null,
    val model: String? = null
)

class OpenRouterApi(
    private val apiKey: String,
    private val logger: AppLogger,
    private val imageEncoder: ImageEncoder,
    var model: String = LlmModelId.GUEST_FREE
) : LlmClient {

    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                isLenient = true
            })
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            requestTimeoutMillis = 60_000
            socketTimeoutMillis = 60_000
        }
        install(Logging) {
            // BODY would leak the Authorization header to Logcat in release builds
            level = if (BuildConfig.DEBUG) LogLevel.INFO else LogLevel.NONE
        }
    }

    companion object {
        private const val TAG = "OpenRouterApi"
        private const val API_URL = "https://openrouter.ai/api/v1/chat/completions"
        private val FREE_FALLBACK_MODELS = listOf(
            LlmModelId.GUEST_FREE,
            "openrouter/free"
        )
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** When true, route through OpenRouter's web-search plugin (":online" = default Exa search). */
    var webSearch: Boolean = false

    private fun buildRequest(
        messages: List<OrRequestMessage>,
        stream: Boolean,
        effectiveWebSearch: Boolean = webSearch
    ): ChatRequest {
        val isFree = LlmModelId.isFreeModel(model)
        val useFallbackList = model == LlmModelId.GUEST_FREE
        val effectiveModel = when {
            useFallbackList -> null
            // Never append ":online" to ":free" models (OpenRouter rejects ":free:online")
            effectiveWebSearch && !isFree -> "$model:online"
            else -> model
        }
        val reasoning = if (isFree) {
            // Avoid burning tokens on hidden reasoning before emitting spoken content
            ReasoningOptions(effort = "none", exclude = true)
        } else {
            null
        }
        return ChatRequest(
            model = effectiveModel,
            models = if (useFallbackList) FREE_FALLBACK_MODELS else null,
            messages = messages,
            stream = stream,
            usage = if (stream) StreamOptions(include = true) else null,
            reasoning = reasoning
        )
    }

    private fun friendlyHttpError(status: HttpStatusCode): String = when (status.value) {
        401 -> "Session expired — please sign in again in Settings."
        402 -> "Usage limit reached — upgrade to Strawberry Pro in Settings to continue."
        429 -> "The AI service is busy right now — please try again in a few seconds."
        else -> "Connection issue (${status.value}) — please try again."
    }

    override suspend fun chat(
        history: List<ChatTurn>,
        systemPrompt: String?,
        onDelta: ((String) -> Unit)?
    ): Result<LlmReply> = chat(history, systemPrompt, useWebSearch = null, onDelta = onDelta)

    override suspend fun chat(
        history: List<ChatTurn>,
        systemPrompt: String?,
        useWebSearch: Boolean?,
        onDelta: ((String) -> Unit)?
    ): Result<LlmReply> {
        val effectiveWebSearch = webSearch && (useWebSearch ?: true)
        val messages = withContext(Dispatchers.IO) {
            buildList {
                if (systemPrompt != null) {
                    add(OrRequestMessage(role = "system", content = JsonPrimitive(systemPrompt)))
                }
                history.forEach { add(it.toRequestMessage()) }
            }
        }
        return if (onDelta != null) {
            chatStreaming(messages, effectiveWebSearch, onDelta)
        } else {
            chatBlocking(messages, effectiveWebSearch)
        }
    }

    private suspend fun chatBlocking(
        messages: List<OrRequestMessage>,
        effectiveWebSearch: Boolean
    ): Result<LlmReply> {
        val startTime = System.currentTimeMillis()

        return try {
            val httpResponse = client.post(API_URL) {
                applyHeaders()
                setBody(buildRequest(messages = messages, stream = false, effectiveWebSearch = effectiveWebSearch))
            }
            if (httpResponse.status.value != 200) {
                val errorBody = httpResponse.bodyAsText()
                logger.e(TAG, "OpenRouter error: ${httpResponse.status} - ${errorBody.take(500)}")
                return Result.failure(Exception(friendlyHttpError(httpResponse.status)))
            }
            val response: ChatResponse = httpResponse.body()

            val durationMs = System.currentTimeMillis() - startTime

            // Log usage
            response.usage?.let { usage ->
                UsageLogger.logLlmUsage(
                    model = response.model ?: model,
                    inputTokens = usage.promptTokens,
                    outputTokens = usage.completionTokens,
                    durationMs = durationMs
                )
            }

            val firstChoice = response.choices.firstOrNull()
            val reply = firstChoice?.message?.content
            if (reply == null) {
                logger.e(TAG, "OpenRouter returned no choices (id=${response.id}, model=${response.model})")
                Result.failure(Exception("No response received"))
            } else {
                val completion = when (firstChoice.finishReason?.lowercase()) {
                    "length" -> ReplyCompletion.LENGTH_LIMIT
                    "error" -> ReplyCompletion.PROVIDER_ERROR
                    else -> ReplyCompletion.COMPLETE
                }
                Result.success(LlmReply(text = reply, completion = completion))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(TAG, "OpenRouter request failed", e)
            Result.failure(Exception(friendlyTransportError(e)))
        }
    }

    private fun isRetryableStatus(code: Int): Boolean = code == 429 || code in 500..599

    private fun friendlyTransportError(e: Exception): String = when (e) {
        is io.ktor.client.plugins.HttpRequestTimeoutException,
        is java.net.SocketTimeoutException -> "Request timed out — please try again."
        is java.net.UnknownHostException,
        is java.net.ConnectException,
        is javax.net.ssl.SSLException,
        is java.io.IOException -> "Connection issue — please check your internet and try again."
        else -> e.message?.takeIf {
            it.isNotBlank() &&
                !it.contains("openrouter", ignoreCase = true) &&
                !it.contains("http", ignoreCase = true) &&
                !it.contains("exception", ignoreCase = true)
        } ?: "Something went wrong — please try again."
    }

    private suspend fun chatStreaming(
        messages: List<OrRequestMessage>,
        effectiveWebSearch: Boolean,
        onDelta: (String) -> Unit
    ): Result<LlmReply> {
        val maxAttempts = 2
        var lastError: Exception? = null

        for (attempt in 1..maxAttempts) {
            val startTime = System.currentTimeMillis()
            val startNanos = System.nanoTime()
            val fullText = StringBuilder()
            var usage: UsageInfo? = null
            var usedModel: String? = null
            var retryable = false
            var receivedDone = false
            var finishReason: String? = null
            var streamErrorMessage: String? = null
            var loggedTtft = false

            try {
                client.preparePost(API_URL) {
                    applyHeaders()
                    timeout {
                        requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
                    }
                    setBody(buildRequest(messages = messages, stream = true, effectiveWebSearch = effectiveWebSearch))
                }.execute { response ->
                    if (response.status.value != 200) {
                        val errorBody = response.bodyAsText()
                        logger.e(TAG, "OpenRouter stream error (attempt $attempt): ${response.status} - ${errorBody.take(500)}")
                        retryable = isRetryableStatus(response.status.value)
                        throw Exception(friendlyHttpError(response.status))
                    }

                    val channel = response.bodyAsChannel()
                    while (!channel.isClosedForRead) {
                        val line = channel.readUTF8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val payload = line.removePrefix("data:").trim()
                        if (payload == "[DONE]") {
                            receivedDone = true
                            break
                        }

                        val chunk = try {
                            json.decodeFromString<StreamChunk>(payload)
                        } catch (e: Exception) {
                            logger.w(TAG, "Unparseable stream chunk (chars=${payload.length})")
                            continue
                        }
                        if (chunk.error != null) {
                            streamErrorMessage = chunk.error.message ?: "Provider error"
                            logger.e(TAG, "OpenRouter SSE error chunk: $streamErrorMessage")
                            break
                        }
                        chunk.usage?.let { usage = it }
                        chunk.model?.let { usedModel = it }
                        val firstChoice = chunk.choices.firstOrNull()
                        firstChoice?.finishReason?.takeIf { it.isNotBlank() }?.let { finishReason = it }
                        firstChoice?.delta?.content?.let { delta ->
                            if (delta.isNotEmpty()) {
                                if (!loggedTtft) {
                                    loggedTtft = true
                                    val ttftMs = (System.nanoTime() - startNanos) / 1_000_000L
                                    logger.d(
                                        TAG,
                                        "OpenRouter stream TTFT=${ttftMs}ms (model=${usedModel ?: model}, webSearch=$effectiveWebSearch)"
                                    )
                                }
                                fullText.append(delta)
                                onDelta(delta)
                            }
                        }
                    }
                }

                usage?.let {
                    UsageLogger.logLlmUsage(
                        model = usedModel ?: model,
                        inputTokens = it.promptTokens,
                        outputTokens = it.completionTokens,
                        durationMs = System.currentTimeMillis() - startTime
                    )
                }

                if (fullText.isEmpty()) {
                    logger.e(TAG, "OpenRouter stream produced no content (attempt $attempt, error=$streamErrorMessage)")
                    lastError = Exception(
                        if (streamErrorMessage != null) "Connection issue — please try again."
                        else "No response received — please try again."
                    )
                    if (attempt < maxAttempts) {
                        delay(600)
                        continue
                    }
                    return Result.failure(lastError)
                }

                val normalizedFinish = finishReason?.lowercase()
                val completion = when {
                    streamErrorMessage != null || normalizedFinish == "error" -> ReplyCompletion.PROVIDER_ERROR
                    normalizedFinish == "length" -> ReplyCompletion.LENGTH_LIMIT
                    receivedDone || normalizedFinish == "stop" || normalizedFinish == "end_turn" || normalizedFinish == "tool_calls" ->
                        ReplyCompletion.COMPLETE
                    else -> {
                        logger.w(TAG, "OpenRouter stream closed without [DONE] or normal finish_reason (finishReason=$finishReason)")
                        ReplyCompletion.INTERRUPTED
                    }
                }

                return Result.success(LlmReply(text = fullText.toString(), completion = completion))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e(TAG, "OpenRouter streaming request failed (attempt $attempt)", e)
                // Surface partial text if we already streamed content to the user, marked INTERRUPTED
                if (fullText.isNotEmpty()) {
                    return Result.success(
                        LlmReply(
                            text = fullText.toString(),
                            completion = ReplyCompletion.INTERRUPTED
                        )
                    )
                }
                lastError = Exception(friendlyTransportError(e))
                val isNetworkBlip = retryable || e is java.io.IOException || e is io.ktor.client.plugins.HttpRequestTimeoutException
                if (isNetworkBlip && attempt < maxAttempts) {
                    logger.w(TAG, "Retrying OpenRouter stream after transient error...")
                    delay(650)
                    continue
                }
                return Result.failure(lastError)
            }
        }

        return Result.failure(lastError ?: Exception("Connection issue — please try again."))
    }

    private fun HttpRequestBuilder.applyHeaders() {
        contentType(ContentType.Application.Json)
        header("Authorization", "Bearer $apiKey")
        header("HTTP-Referer", "https://github.com/lorem111/strawberry-voice")
        header("X-Title", "Strawberry Voice Assistant")
    }

    private fun ChatTurn.toRequestMessage(): OrRequestMessage {
        val encoded = imagePaths.mapNotNull { imageEncoder.encode(it) }
        val content: JsonElement = if (encoded.isEmpty()) {
            JsonPrimitive(text)
        } else {
            buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", text)
                })
                encoded.forEach { image ->
                    add(buildJsonObject {
                        put("type", "image_url")
                        putJsonObject("image_url") {
                            put("url", "data:${image.mimeType};base64,${image.base64}")
                        }
                    })
                }
            }
        }
        return OrRequestMessage(role = role, content = content)
    }

    override fun close() {
        client.close()
    }
}
