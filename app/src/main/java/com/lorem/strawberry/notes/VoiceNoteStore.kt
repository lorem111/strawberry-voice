package com.lorem.strawberry.notes

import com.lorem.strawberry.auth.SecureStorage
import com.lorem.strawberry.chat.ChatEntity
import com.lorem.strawberry.chat.VoiceNoteDao
import com.lorem.strawberry.chat.VoiceNoteEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure, unit-testable formatting & prompt helpers for Voice Brain Dump notes.
 */
object VoiceNoteFormatter {
    const val MAX_TITLE_LENGTH = 48
    const val CLEANUP_SYSTEM_PROMPT =
        "Clean up this voice brain dump into crisp bullet points and clear action items. " +
            "Keep the user's exact meaning, no fluff."

    private val MULTI_WHITESPACE = Regex("\\s+")
    private val SENTENCE_END = Regex("[.!?](?:\\s|$)")

    /**
     * Derive a clean title from the first sentence or first 48 characters of [transcript].
     */
    fun autoTitle(transcript: String): String {
        val normalized = transcript
            .trim()
            .replace(MULTI_WHITESPACE, " ")
            .trim()
        if (normalized.isBlank()) return "Voice note"

        val firstSentence = SENTENCE_END.find(normalized)?.let { match ->
            normalized.substring(0, match.range.first + 1).trim()
        } ?: normalized

        val candidate = firstSentence
            .trimEnd('.', ',', ';', ':')
            .trim()
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }

        if (candidate.isBlank()) return "Voice note"
        if (candidate.length <= MAX_TITLE_LENGTH) return candidate

        val cut = candidate.take(MAX_TITLE_LENGTH)
        val lastSpace = cut.lastIndexOf(' ')
        return if (lastSpace >= 16) cut.substring(0, lastSpace).trimEnd() else cut.trimEnd()
    }

    /** Format milliseconds into `m:ss` (e.g. `0:14`, `2:05`). */
    fun formatDuration(durationMs: Long): String {
        val totalSeconds = (durationMs.coerceAtLeast(0L) / 1000L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }

    /** Format a relative timestamp for the notes list. */
    fun formatRelativeTime(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val diff = (nowMs - timestampMs).coerceAtLeast(0L)
        val minutes = diff / 60_000L
        val hours = diff / 3_600_000L
        val days = diff / 86_400_000L
        return when {
            minutes < 1L -> "Just now"
            minutes < 60L -> "${minutes}m ago"
            hours < 24L -> "${hours}h ago"
            days == 1L -> "Yesterday"
            days < 7L -> "${days}d ago"
            else -> SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(timestampMs))
        }
    }

    /** Stitch a newly recognized dictation segment onto an existing transcript cleanly. */
    fun appendSegment(existing: String, segment: String): String {
        val cleanExisting = existing.trim()
        val cleanSegment = segment.trim()
        return when {
            cleanSegment.isEmpty() -> cleanExisting
            cleanExisting.isEmpty() -> cleanSegment
            else -> "$cleanExisting $cleanSegment"
        }
    }

    /** Concise prompt when user taps "Ask Strawberry" from a saved voice note. */
    fun buildAskStrawberryPrompt(transcript: String): String {
        val clean = transcript.trim()
        return "Here's my voice note:\n\n$clean\n\nGive me quick thoughts or next steps."
    }
}

/**
 * Account-scoped local store for Voice Brain Dump notes, mirroring [com.lorem.strawberry.chat.RoomChatStore].
 */
@Singleton
class VoiceNoteStore @Inject constructor(
    private val dao: VoiceNoteDao,
    private val secureStorage: SecureStorage
) {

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
    val notes: Flow<List<VoiceNoteEntity>> = secureStorage.changes
        .map { currentOwnerId() }
        .distinctUntilChanged()
        .flatMapLatest { ownerId -> dao.notesForOwner(ownerId) }

    suspend fun getNote(noteId: Long): VoiceNoteEntity? = dao.getNote(noteId)

    suspend fun saveNote(
        transcript: String,
        durationMs: Long,
        title: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): VoiceNoteEntity {
        val cleanTranscript = transcript.trim()
        val resolvedTitle = title?.trim()?.takeIf { it.isNotEmpty() }
            ?: VoiceNoteFormatter.autoTitle(cleanTranscript)
        val entity = VoiceNoteEntity(
            ownerId = currentOwnerId(),
            title = resolvedTitle,
            transcript = cleanTranscript,
            aiSummary = null,
            durationMs = durationMs.coerceAtLeast(0L),
            createdAt = nowMs,
            updatedAt = nowMs
        )
        val id = dao.insertNote(entity)
        return entity.copy(id = id)
    }

    suspend fun updateNoteContent(
        noteId: Long,
        title: String,
        transcript: String,
        nowMs: Long = System.currentTimeMillis()
    ): VoiceNoteEntity? {
        val existing = dao.getNote(noteId) ?: return null
        val cleanTranscript = transcript.trim()
        val resolvedTitle = title.trim().ifBlank { VoiceNoteFormatter.autoTitle(cleanTranscript) }
        val updated = existing.copy(
            title = resolvedTitle,
            transcript = cleanTranscript,
            updatedAt = nowMs
        )
        dao.updateNote(updated)
        return updated
    }

    suspend fun updateAiSummary(
        noteId: Long,
        summary: String,
        nowMs: Long = System.currentTimeMillis()
    ): VoiceNoteEntity? {
        val existing = dao.getNote(noteId) ?: return null
        val updated = existing.copy(
            aiSummary = summary.trim(),
            updatedAt = nowMs
        )
        dao.updateNote(updated)
        return updated
    }

    suspend fun deleteNote(noteId: Long) {
        dao.deleteNote(noteId)
    }

    suspend fun adoptGuestNotesToCurrentOwner() {
        val owner = currentOwnerId()
        if (owner != ChatEntity.OWNER_GUEST) {
            dao.reassignOwner(fromOwnerId = ChatEntity.OWNER_GUEST, newOwnerId = owner)
        }
    }

    suspend fun deleteNotesForCurrentOwner() {
        dao.deleteNotesForOwner(currentOwnerId())
    }
}
