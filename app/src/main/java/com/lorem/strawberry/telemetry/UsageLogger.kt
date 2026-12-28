package com.lorem.strawberry.telemetry

import android.util.Log
import com.lorem.strawberry.BuildConfig
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val TAG = "UsageLogger"

@Serializable
data class UsageLogRequest(
    val email: String,
    val type: String,           // "llm" or "tts"
    val model: String,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val durationMs: Long = 0,
    val cost: Double = 0.0
)

/**
 * Fire-and-forget usage telemetry, process-wide singleton by design.
 */
object UsageLogger {
    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            })
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var userEmail: String? = null
    @Volatile
    private var sessionToken: String? = null

    fun setUserEmail(email: String?) {
        userEmail = email
    }

    /** Session token used to authenticate usage logs; the server derives the email from it. */
    fun setSessionToken(token: String?) {
        sessionToken = token
    }

    fun logLlmUsage(
        model: String,
        inputTokens: Int,
        outputTokens: Int,
        durationMs: Long,
        cost: Double = 0.0
    ) {
        val email = userEmail ?: return

        scope.launch {
            try {
                val request = UsageLogRequest(
                    email = email,
                    type = "llm",
                    model = model,
                    inputTokens = inputTokens,
                    outputTokens = outputTokens,
                    durationMs = durationMs,
                    cost = cost
                )

                val session = sessionToken ?: return@launch
                val response = client.post("${BuildConfig.AUTH_SERVER_URL}/api/log-usage") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Authorization, "Bearer $session")
                    setBody(request)
                }

                if (response.status.isSuccess()) {
                    Log.d(TAG, "Logged LLM usage: $model, ${inputTokens}in/${outputTokens}out tokens")
                } else {
                    Log.w(TAG, "LLM usage log rejected: HTTP ${response.status.value}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to log LLM usage: ${e.message}")
            }
        }
    }

    /**
     * Log TTS usage; for streaming engines like Cartesia, [durationMs] is first-chunk TTFB (ms).
     */
    fun logTtsUsage(
        engine: String,
        durationMs: Long,
        textLength: Int
    ) {
        val email = userEmail ?: return

        scope.launch {
            try {
                val request = UsageLogRequest(
                    email = email,
                    type = "tts",
                    model = engine,
                    inputTokens = textLength,
                    durationMs = durationMs
                )

                val session = sessionToken ?: return@launch
                val response = client.post("${BuildConfig.AUTH_SERVER_URL}/api/log-usage") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Authorization, "Bearer $session")
                    setBody(request)
                }

                if (response.status.isSuccess()) {
                    Log.d(TAG, "Logged TTS usage: $engine, ${textLength} chars")
                } else {
                    Log.w(TAG, "TTS usage log rejected: HTTP ${response.status.value}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to log TTS usage: ${e.message}")
            }
        }
    }
}
