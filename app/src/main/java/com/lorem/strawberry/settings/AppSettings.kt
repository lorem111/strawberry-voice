package com.lorem.strawberry.settings

// TTS Engine ids (stored in DataStore — do not change existing values)
object TtsEngineId {
    const val CARTESIA = "cartesia"  // Cartesia Sonic (streaming, low latency)
    const val LOCAL = "local"  // Android's built-in TTS
}

object LlmModelId {
    const val GUEST_FREE = "~z-ai/glm-latest:free"
    const val SIGNED_IN_DEFAULT = "google/gemini-3-flash-preview"

    fun isFreeModel(modelId: String): Boolean = modelId.endsWith(":free")
}

data class AppSettings(
    val openRouterApiKey: String = "",
    val googleCloudApiKey: String = "",
    // Presence gates whether Cartesia TTS is available; the actual short-lived
    // token is owned by CartesiaTokenProvider, not carried here.
    val sessionToken: String = "",
    val llmModel: String = LlmModelId.GUEST_FREE,
    val ttsEngine: String = TtsEngineId.CARTESIA,
    val cartesiaVoice: String = "db6b0ed5-d5d3-463d-ae85-518a07d3c2b4", // Skylar
    val speechRate: Float = 1.0f,              // TTS speaking speed (0.75x .. 1.5x)
    val voiceFollowUpLoop: Boolean = true,     // Keep listening briefly after voice replies
    val continuousListening: Boolean = false,  // Auto-restart listening after silence
    val carMode: Boolean = false,              // Use Bluetooth SCO for hands-free audio
    val carBluetoothPrompt: Boolean = false,   // Quiet notification when car BT connects (defaults ON with Car Mode)
    val carBluetoothDeviceName: String = "",   // Optional saved car BT device name
    val geminiSearch: Boolean = false,         // Use live web search grounding
    val webSearchUserOverridden: Boolean = false, // True once user manually toggles Live Web Search
    val bargeIn: Boolean = false,              // Talk over the assistant to interrupt it (experimental)
    val speakTypedReplies: Boolean = false     // Read replies aloud for typed prompts (opt-in)
)
