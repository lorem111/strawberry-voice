package com.lorem.strawberry.core

/**
 * One turn of conversation as sent to an LLM. [imagePaths] are local files
 * (already imported/compressed by ImageStore); each LlmClient encodes them for its
 * own wire format via [ImageEncoder].
 */
data class ChatTurn(
    val role: String,          // "user" or "assistant"
    val text: String,
    val imagePaths: List<String> = emptyList()
)

data class EncodedImage(
    val mimeType: String,
    val base64: String
)

fun interface ImageEncoder {
    /** Returns null if the file can't be read. */
    fun encode(path: String): EncodedImage?
}
