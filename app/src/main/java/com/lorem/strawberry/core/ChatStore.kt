package com.lorem.strawberry.core

import kotlinx.coroutines.flow.Flow

data class ChatSummary(
    val id: Long,
    val title: String,
    val updatedAt: Long
)

data class StoredMessage(
    val id: Long,
    val role: String,          // "user" or "assistant"
    val text: String,
    val imagePaths: List<String> = emptyList()
)

/**
 * Persistence for chat threads (account-scoped). Implemented by RoomChatStore; faked in tests.
 */
interface ChatStore {
    /** Chats for the currently active account (or guest), newest activity first. */
    val chats: Flow<List<ChatSummary>>

    fun messages(chatId: Long): Flow<List<StoredMessage>>

    suspend fun createChat(title: String): Long

    suspend fun appendMessage(chatId: Long, role: String, text: String, imagePaths: List<String> = emptyList())

    suspend fun getHistory(chatId: Long): List<StoredMessage>

    suspend fun deleteLastAssistantMessage(chatId: Long)

    suspend fun deleteChat(chatId: Long)

    /** Adopt guest threads into the newly signed-in account so first-run history is preserved. */
    suspend fun adoptGuestChatsToCurrentOwner() {}

    /** Purge all local threads belonging to the currently active owner (e.g. on Delete Account). */
    suspend fun deleteAllChatsForCurrentOwner() {}
}
