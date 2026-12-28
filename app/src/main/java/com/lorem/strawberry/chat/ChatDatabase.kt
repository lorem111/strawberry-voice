package com.lorem.strawberry.chat

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "chats",
    indices = [Index("ownerId")]
)
data class ChatEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val ownerId: String = OWNER_GUEST
) {
    companion object {
        const val OWNER_GUEST = "guest"
    }
}

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["chatId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("chatId")]
)
data class ChatMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val chatId: Long,
    val role: String,           // "user" or "assistant"
    val content: String,
    val imagePath: String? = null,
    val createdAt: Long
)

@Dao
interface ChatDao {
    @Query("SELECT * FROM chats WHERE ownerId = :ownerId ORDER BY updatedAt DESC")
    fun chatsForOwner(ownerId: String): Flow<List<ChatEntity>>

    @Insert
    suspend fun insertChat(chat: ChatEntity): Long

    @Query("UPDATE chats SET updatedAt = :updatedAt WHERE id = :chatId")
    suspend fun touchChat(chatId: Long, updatedAt: Long)

    @Query("UPDATE chats SET ownerId = :newOwnerId WHERE ownerId = :fromOwnerId")
    suspend fun reassignOwner(fromOwnerId: String, newOwnerId: String)

    @Query("SELECT imagePath FROM messages WHERE chatId = :chatId AND imagePath IS NOT NULL")
    suspend fun imagePathsForChat(chatId: Long): List<String>

    @Query(
        "SELECT m.imagePath FROM messages m " +
            "INNER JOIN chats c ON m.chatId = c.id " +
            "WHERE c.ownerId = :ownerId AND m.imagePath IS NOT NULL"
    )
    suspend fun imagePathsForOwner(ownerId: String): List<String>

    @Query("DELETE FROM chats WHERE id = :chatId")
    suspend fun deleteChat(chatId: Long)

    @Query("DELETE FROM chats WHERE ownerId = :ownerId")
    suspend fun deleteChatsForOwner(ownerId: String)

    @Query(
        "SELECT * FROM (SELECT * FROM messages WHERE chatId = :chatId ORDER BY id DESC LIMIT 100) " +
            "ORDER BY id ASC"
    )
    fun messages(chatId: Long): Flow<List<ChatMessageEntity>>

    @Query(
        "SELECT * FROM (SELECT * FROM messages WHERE chatId = :chatId ORDER BY id DESC LIMIT 100) " +
            "ORDER BY id ASC"
    )
    suspend fun messagesOnce(chatId: Long): List<ChatMessageEntity>

    @Insert
    suspend fun insertMessage(message: ChatMessageEntity): Long

    @Transaction
    suspend fun appendAndTouch(message: ChatMessageEntity, updatedAt: Long) {
        insertMessage(message)
        touchChat(message.chatId, updatedAt)
    }

    @Query(
        "DELETE FROM messages WHERE id = (" +
            "SELECT id FROM messages WHERE chatId = :chatId AND role = 'assistant' ORDER BY id DESC LIMIT 1" +
            ")"
    )
    suspend fun deleteLastAssistantMessage(chatId: Long)
}

@Entity(
    tableName = "voice_notes",
    indices = [Index("ownerId")]
)
data class VoiceNoteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ownerId: String = ChatEntity.OWNER_GUEST,
    val title: String,
    val transcript: String,
    val aiSummary: String? = null,
    val durationMs: Long = 0L,
    val createdAt: Long,
    val updatedAt: Long
)

@Dao
interface VoiceNoteDao {
    @Query("SELECT * FROM voice_notes WHERE ownerId = :ownerId ORDER BY updatedAt DESC")
    fun notesForOwner(ownerId: String): Flow<List<VoiceNoteEntity>>

    @Query("SELECT * FROM voice_notes WHERE id = :noteId LIMIT 1")
    suspend fun getNote(noteId: Long): VoiceNoteEntity?

    @Insert
    suspend fun insertNote(note: VoiceNoteEntity): Long

    @Update
    suspend fun updateNote(note: VoiceNoteEntity)

    @Query("DELETE FROM voice_notes WHERE id = :noteId")
    suspend fun deleteNote(noteId: Long)

    @Query("UPDATE voice_notes SET ownerId = :newOwnerId WHERE ownerId = :fromOwnerId")
    suspend fun reassignOwner(fromOwnerId: String, newOwnerId: String)

    @Query("DELETE FROM voice_notes WHERE ownerId = :ownerId")
    suspend fun deleteNotesForOwner(ownerId: String)
}

@Database(
    entities = [ChatEntity::class, ChatMessageEntity::class, VoiceNoteEntity::class],
    version = 3,
    exportSchema = false
)
abstract class ChatDatabase : RoomDatabase() {
    abstract fun chatDao(): ChatDao
    abstract fun voiceNoteDao(): VoiceNoteDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chats ADD COLUMN ownerId TEXT NOT NULL DEFAULT 'guest'")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_chats_ownerId ON chats(ownerId)")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `voice_notes` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`ownerId` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`transcript` TEXT NOT NULL, " +
                        "`aiSummary` TEXT, " +
                        "`durationMs` INTEGER NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_voice_notes_ownerId` ON `voice_notes` (`ownerId`)")
            }
        }
    }
}
