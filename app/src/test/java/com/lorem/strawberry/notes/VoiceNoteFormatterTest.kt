package com.lorem.strawberry.notes

import com.lorem.strawberry.chat.ChatDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceNoteFormatterTest {

    @Test
    fun `autoTitle uses first clean sentence and capitalizes`() {
        assertEquals(
            "Pick up oat milk and coffee beans",
            VoiceNoteFormatter.autoTitle("  pick up oat milk and coffee beans. Also call Alex tomorrow.")
        )
        assertEquals(
            "Ship v2.1 tonight!",
            VoiceNoteFormatter.autoTitle("ship v2.1 tonight! Remember to smoke test.")
        )
    }

    @Test
    fun `autoTitle truncates long single sentence cleanly at word boundary`() {
        val longText = "need to follow up with the design team about the new onboarding flow and widget layout next Tuesday"
        val title = VoiceNoteFormatter.autoTitle(longText)
        assertTrue("Expected title <= 48 chars, got ${title.length}: '$title'", title.length <= VoiceNoteFormatter.MAX_TITLE_LENGTH)
        assertTrue(title.startsWith("Need to follow up"))
        assertTrue(!title.endsWith(" "))
    }

    @Test
    fun `autoTitle falls back cleanly on blank input`() {
        assertEquals("Voice note", VoiceNoteFormatter.autoTitle("   \n\t  "))
        assertEquals("Voice note", VoiceNoteFormatter.autoTitle("..."))
    }

    @Test
    fun `formatDuration renders minutes and zero-padded seconds`() {
        assertEquals("0:00", VoiceNoteFormatter.formatDuration(0L))
        assertEquals("0:00", VoiceNoteFormatter.formatDuration(-500L))
        assertEquals("0:14", VoiceNoteFormatter.formatDuration(14_400L))
        assertEquals("1:05", VoiceNoteFormatter.formatDuration(65_000L))
        assertEquals("12:34", VoiceNoteFormatter.formatDuration((12 * 60 + 34) * 1000L))
    }

    @Test
    fun `appendSegment stitches multiple dictation pauses cleanly`() {
        assertEquals("First thought", VoiceNoteFormatter.appendSegment("", "First thought"))
        assertEquals(
            "First thought second thought",
            VoiceNoteFormatter.appendSegment("First thought ", "  second thought  ")
        )
        assertEquals("Only existing", VoiceNoteFormatter.appendSegment("Only existing", "   "))
    }

    @Test
    fun `buildAskStrawberryPrompt wraps verbatim transcript concisely`() {
        val prompt = VoiceNoteFormatter.buildAskStrawberryPrompt("  Call dentist and book flights  ")
        assertEquals(
            "Here's my voice note:\n\nCall dentist and book flights\n\nGive me quick thoughts or next steps.",
            prompt
        )
    }

    @Test
    fun `migration 2 to 3 has expected version span`() {
        assertEquals(2, ChatDatabase.MIGRATION_2_3.startVersion)
        assertEquals(3, ChatDatabase.MIGRATION_2_3.endVersion)
    }
}
