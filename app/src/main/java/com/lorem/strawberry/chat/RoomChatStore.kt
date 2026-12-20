package com.lorem.strawberry.chat

import com.lorem.strawberry.auth.SecureStorage
import com.lorem.strawberry.core.ChatStore
import com.lorem.strawberry.core.ChatSummary
import com.lorem.strawberry.core.StoredMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RoomChatStore @Inject constructor(
    private val dao: ChatDao,
    private val secureStorage: SecureStorage
) : ChatStore {

    private fun currentOwnerId(): String {
        if (!secureStorage.isSignedIn) return ChatEntity.OWNER_GUEST
        val email = secureStorage.userEmail?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: return ChatEntity.OWNER_GUEST
        return try {
            val digest = MessageDigest.getInstance("SHA-256").digest(email.toByteArray())
            "acct_" + digest.joinToString("") { "%02x".format(it) }.take(16)
        } catch (_: Exception) {
            "acct_${email.hashCode()}"
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override val chats: Flow<List<ChatSummary>> = secureStorage.changes
        .map { currentOwnerId() }
        .distinctUntilChanged()
        .flatMapLatest { ownerId ->
            dao.chatsForOwner(ownerId).map { entities ->
                entities.map { ChatSummary(id = it.id, title = it.title, updatedAt = it.updatedAt) }
            }
        }

    override fun messages(chatId: Long): Flow<List<StoredMessage>> =
        dao.messages(chatId).map { entities -> entities.map { it.toStored() } }

    override suspend fun createChat(title: String): Long {
        val now = System.currentTimeMillis()
        return dao.insertChat(
            ChatEntity(
                title = title,
                createdAt = now,
                updatedAt = now,
                ownerId = currentOwnerId()
            )
        )
    }

    override suspend fun appendMessage(chatId: Long, role: String, text: String, imagePaths: List<String>) {
        val now = System.currentTimeMillis()
        dao.insertMessage(
            ChatMessageEntity(
                chatId = chatId,
                role = role,
                content = text,
                imagePath = imagePaths.joinToString("\n").ifEmpty { null },
                createdAt = now
            )
        )
        dao.touchChat(chatId, now)
    }

    override suspend fun getHistory(chatId: Long): List<StoredMessage> =
        dao.messagesOnce(chatId).map { it.toStored() }

    override suspend fun deleteLastAssistantMessage(chatId: Long) {
        dao.deleteLastAssistantMessage(chatId)
    }

    override suspend fun deleteChat(chatId: Long) {
        dao.deleteChat(chatId)
    }

    override suspend fun adoptGuestChatsToCurrentOwner() {
        val owner = currentOwnerId()
        if (owner != ChatEntity.OWNER_GUEST) {
            dao.reassignOwner(fromOwnerId = ChatEntity.OWNER_GUEST, newOwnerId = owner)
        }
    }

    override suspend fun deleteAllChatsForCurrentOwner() {
        dao.deleteChatsForOwner(currentOwnerId())
    }

    private fun ChatMessageEntity.toStored() = StoredMessage(
        id = id,
        role = role,
        text = content,
        imagePaths = imagePath?.split("\n")?.filter { it.isNotBlank() } ?: emptyList()
    )
}
